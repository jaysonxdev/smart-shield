import 'dart:async';
import 'dart:io';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:permission_handler/permission_handler.dart';
import 'package:shared_preferences/shared_preferences.dart';
import '../models.dart';
import '../functions/virustotal.dart';

class AutoScanService {
  static final AutoScanService _instance = AutoScanService._();
  static AutoScanService get instance => _instance;
  AutoScanService._();

  static const _channel = MethodChannel('com.smartshield/permissions');
  static const _downloadEvtChannel = MethodChannel('com.smartshield/downloads');
  static const _prefKey = 'auto_scan_enabled';
  static const _rateLimitDelay = Duration(milliseconds: 15500);
  static const _pollInterval = Duration(seconds: 30);
  static const _permRetryDelay = Duration(milliseconds: 750);
  static const _maxScanAttempts = 3;
  static const _downloadPath = '/storage/emulated/0/Download';

  ScanController? _ctrl;
  VoidCallback? _onUpdate;
  bool _enabled = false;
  bool get enabled => _enabled;

  Timer? _pollTimer;
  int _lastCheckedAt = 0;
  final Set<String> _downloadKnownPaths = {};
  // Files queued by FileObserver events while a poll was already running.
  final List<File> _pendingFiles = [];
  bool _processing = false;

  Future<void> init(ScanController ctrl, VoidCallback onUpdate) async {
    _ctrl = ctrl;
    _onUpdate = onUpdate;
    final prefs = await SharedPreferences.getInstance();
    _enabled = prefs.getBool(_prefKey) ?? false;
    debugPrint('[AutoScan] init: enabled=$_enabled');
    if (_enabled) _startWatching();
  }

  Future<void> setEnabled(bool value) async {
    _enabled = value;
    final prefs = await SharedPreferences.getInstance();
    await prefs.setBool(_prefKey, value);
    if (value) {
      _startWatching();
    } else {
      _stopWatching();
    }
  }

  void _startWatching() {
    _pollTimer?.cancel();
    _downloadKnownPaths.clear();
    _pendingFiles.clear();
    _lastCheckedAt = DateTime.now().millisecondsSinceEpoch ~/ 1000;

    // Register for FileObserver events pushed from native.
    _downloadEvtChannel.setMethodCallHandler(_onNativeFileEvent);

    debugPrint('[AutoScan] Watcher starting. MediaStore watermark epoch=$_lastCheckedAt. Seeding Download folder...');
    _seedDownloadFolder().then((_) {
      debugPrint('[AutoScan] Seed complete: ${_downloadKnownPaths.length} existing file(s) excluded. Timer started.');
      _pollTimer = Timer.periodic(_pollInterval, (_) => _pollForNewFiles());
    });
  }

  void _stopWatching() {
    _pollTimer?.cancel();
    _pollTimer = null;
    _downloadEvtChannel.setMethodCallHandler(null);
  }

  // Handles MOVED_TO / CLOSE_WRITE events pushed by the native FileObserver.
  // Called immediately when Chrome renames .crdownload → final file.
  Future<dynamic> _onNativeFileEvent(MethodCall call) async {
    if (call.method != 'onDownloadComplete' || _ctrl == null) return null;
    final path = call.arguments as String? ?? '';
    if (path.isEmpty) return null;

    debugPrint('[AutoScan] FileObserver event: $path');
    // _downloadKnownPaths.add returns false if path was already present
    // (e.g. a duplicate CLOSE_WRITE after MOVED_TO for the same Chrome download).
    // Only queue when it's genuinely new.
    if (!_downloadKnownPaths.add(path)) {
      debugPrint('[AutoScan] FileObserver: duplicate event for $path — skipping.');
      return null;
    }
    _pendingFiles.add(File(path));

    // If a poll is already in progress the pending list will be drained
    // when it finishes. Otherwise kick off an immediate scan.
    if (!_processing) _pollForNewFiles();
    return null;
  }

  Future<void> _seedDownloadFolder() async {
    final dir = Directory(_downloadPath);
    if (!await dir.exists()) {
      debugPrint('[AutoScan] $_downloadPath not found — skipping seed.');
      return;
    }
    await for (final ent in dir.list(recursive: false, followLinks: false)) {
      if (ent is File) _downloadKnownPaths.add(ent.path);
    }
  }

  Future<void> _pollForNewFiles() async {
    if (_processing || _ctrl == null) {
      debugPrint('[AutoScan] Poll skipped: processing=$_processing');
      return;
    }
    _processing = true;

    try {
      final allNewFiles = <File>[];

      // Drain any files queued by FileObserver events that arrived while a
      // previous poll was running.
      if (_pendingFiles.isNotEmpty) {
        debugPrint('[AutoScan] Draining ${_pendingFiles.length} pending FileObserver file(s).');
        allNewFiles.addAll(_pendingFiles);
        _pendingFiles.clear();
      }

      // ── MediaStore pass ──────────────────────────────────────────────────
      final queryFrom = _lastCheckedAt;
      debugPrint('[AutoScan] MediaStore query since epoch=$queryFrom...');
      try {
        final raw = await _channel.invokeMethod('getRecentlyAddedFiles', queryFrom);
        _lastCheckedAt = DateTime.now().millisecondsSinceEpoch ~/ 1000;

        final mediaStoreEntries = (raw as List)
            .map((e) => Map<String, dynamic>.from(e as Map))
            .where((e) => (e['path'] as String? ?? '').isNotEmpty)
            .toList();

        debugPrint('[AutoScan] MediaStore returned ${mediaStoreEntries.length} file(s).');
        for (final entry in mediaStoreEntries) {
          final path = entry['path'] as String;
          debugPrint('[AutoScan]   MediaStore: $path  mime=${entry['mimeType'] ?? '?'}');
          if (_downloadKnownPaths.add(path)) {
            allNewFiles.add(File(path));
          } else {
            debugPrint('[AutoScan]   MediaStore: already queued — skipping duplicate: $path');
          }
        }
      } catch (e, st) {
        debugPrint('[AutoScan] MediaStore error: $e\n$st');
      }

      // ── Filesystem pass: Download folder only ────────────────────────────
      // FileObserver is the primary detection path for this folder; this
      // pass is a belt-and-suspenders fallback for files the observer missed.
      final downloadDir = Directory(_downloadPath);
      if (await downloadDir.exists()) {
        final allEntries = <String>[];
        await for (final ent in downloadDir.list(recursive: false, followLinks: false)) {
          allEntries.add('${ent.runtimeType}  ${ent.path}');
          if (ent is File && _downloadKnownPaths.add(ent.path)) {
            debugPrint('[AutoScan]   Download (fs fallback): ${ent.path}');
            allNewFiles.add(ent);
          }
        }
        debugPrint('[AutoScan] Download folder visible entries (${allEntries.length}):');
        for (final e in allEntries) {
          debugPrint('[AutoScan]   $e');
        }
      }

      if (allNewFiles.isEmpty) {
        debugPrint('[AutoScan] Poll complete: no new files.');
        return;
      }

      debugPrint('[AutoScan] ${allNewFiles.length} new file(s) — scanning...');

      for (int i = 0; i < allNewFiles.length; i++) {
        final file = allNewFiles[i];
        await _showScanNotification(file.path, 'scanning');
        try {
          final result = await _scanWithRetry(file);
          if (result != null && _ctrl != null) {
            debugPrint('[AutoScan] ALERT — ${file.path}: ${result.subtitle}');
            await _showScanNotification(file.path, 'flagged', detail: result.subtitle);
            _ctrl!.alerts.insert(0, result);
            _onUpdate?.call();
          } else {
            debugPrint('[AutoScan] Clean/unknown (no VT hit): ${file.path}');
            await _showScanNotification(file.path, 'safe');
          }
        } catch (e, st) {
          debugPrint('[AutoScan] Scan error for ${file.path}: $e\n$st');
          await _showScanNotification(file.path, 'dismiss');
        }
        if (i < allNewFiles.length - 1) await Future.delayed(_rateLimitDelay);
      }
    } finally {
      _processing = false;
      // Drain any FileObserver events that arrived while we were scanning.
      if (_pendingFiles.isNotEmpty && _ctrl != null) _pollForNewFiles();
    }
  }

  // Retries on EACCES (errno 13), then falls back to native Kotlin file read
  // if Dart's File API keeps failing despite MANAGE_EXTERNAL_STORAGE being granted.
  Future<ScanItem?> _scanWithRetry(File file) async {
    final permGranted = await Permission.manageExternalStorage.isGranted;
    debugPrint('[AutoScan] manageExternalStorage.isGranted=$permGranted for ${file.path}');

    int? prevSize;
    bool exhaustedWithEacces = false;

    for (int attempt = 1; attempt <= _maxScanAttempts; attempt++) {
      try {
        final st = await file.stat();
        final sizeNote = prevSize == null
            ? 'first check'
            : st.size > prevSize
                ? 'STILL GROWING (was ${prevSize}B — file not yet complete)'
                : 'size stable';
        debugPrint(
          '[AutoScan] stat attempt $attempt/$_maxScanAttempts: '
          'size=${st.size}B  mode=${st.modeString()}  type=${st.type}  $sizeNote',
        );
        prevSize = st.size;
      } catch (statErr) {
        debugPrint('[AutoScan] stat failed attempt $attempt: $statErr');
      }

      try {
        debugPrint('[AutoScan] Read attempt $attempt/$_maxScanAttempts: ${file.path}');
        return await checkFileWithVirusTotal(file);
      } on FileSystemException catch (e) {
        final errno = e.osError?.errorCode;
        debugPrint('[AutoScan] FileSystemException attempt $attempt/$_maxScanAttempts: errno=$errno  msg=${e.message}  osMsg=${e.osError?.message}');
        if (errno == 13) {
          if (attempt < _maxScanAttempts) {
            debugPrint('[AutoScan] EACCES — waiting ${_permRetryDelay.inMilliseconds}ms before retry');
            await Future.delayed(_permRetryDelay);
          } else {
            exhaustedWithEacces = true;
          }
        } else {
          rethrow;
        }
      }
    }

    if (exhaustedWithEacces) {
      debugPrint(
        '[AutoScan] Dart File API exhausted $_maxScanAttempts attempts with EACCES '
        '(manageExternalStorage.isGranted=$permGranted) — falling back to native read',
      );
      return _scanViaNativeRead(file);
    }
    return null;
  }

  Future<void> _showScanNotification(
    String path,
    String state, {
    String detail = '',
  }) async {
    try {
      await _channel.invokeMethod('showScanNotification', {
        'path': path,
        'state': state,
        'detail': detail,
      });
    } catch (e) {
      debugPrint('[AutoScan] showScanNotification error: $e');
    }
  }

  // Reads file bytes through a Kotlin FileInputStream, which runs in the Android
  // process and can access files that Dart's VM-level File API cannot.
  Future<ScanItem?> _scanViaNativeRead(File file) async {
    try {
      debugPrint('[AutoScan] Native read: ${file.path}');
      final raw = await _channel.invokeMethod<Uint8List>('readFileBytes', file.path);
      if (raw == null || raw.isEmpty) {
        debugPrint('[AutoScan] Native read returned empty for ${file.path}');
        return null;
      }
      debugPrint('[AutoScan] Native read succeeded: ${raw.length} bytes');
      return checkBytesWithVirusTotal(raw, file.path.split('/').last, file.path);
    } catch (e, st) {
      debugPrint('[AutoScan] Native read failed for ${file.path}: $e\n$st');
      return null;
    }
  }

  void dispose() {
    _stopWatching();
    _ctrl = null;
    _onUpdate = null;
  }
}
