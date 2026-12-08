// lib/functions/virustotal.dart
import 'dart:convert';
import 'dart:io';
import 'package:crypto/crypto.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter_dotenv/flutter_dotenv.dart';
import 'package:http/http.dart' as http;
import '../../../models.dart';

/// Reads [file] and checks it against VirusTotal.
/// Returns a ScanItem if suspicious, null if clean or unknown.
Future<ScanItem?> checkFileWithVirusTotal(File file) async {
  try {
    final bytes = await file.readAsBytes();
    return await _hashAndCheck(bytes, file.path.split('/').last, file.path);
  } catch (e, st) {
    debugPrint('[VirusTotal] Error scanning file: $e\n$st');
    return null;
  }
}

/// Accepts pre-read [bytes] — used when Dart's File API is blocked by EACCES
/// and the bytes were fetched via the native Kotlin readFileBytes channel call.
Future<ScanItem?> checkBytesWithVirusTotal(
  Uint8List bytes,
  String name,
  String path,
) async {
  try {
    return await _hashAndCheck(bytes, name, path);
  } catch (e, st) {
    debugPrint('[VirusTotal] Error scanning bytes for $name: $e\n$st');
    return null;
  }
}

Future<ScanItem?> _hashAndCheck(
  List<int> bytes,
  String name,
  String path,
) async {
  final hash = sha256.convert(bytes).toString();

  final response = await http.get(
    Uri.parse('https://www.virustotal.com/api/v3/files/$hash'),
    headers: {'x-apikey': dotenv.env['VIRUSTOTAL_API_KEY'] ?? ''},
  );

  if (response.statusCode == 404) {
    debugPrint('[VirusTotal] $name: not in database (404).');
    return null;
  }
  if (response.statusCode != 200) {
    debugPrint('[VirusTotal] $name: unexpected status ${response.statusCode}.');
    return null;
  }

  final data = jsonDecode(response.body);
  final stats = data['data']['attributes']['last_analysis_stats'];

  final int malicious = stats['malicious'] ?? 0;
  final int suspicious = stats['suspicious'] ?? 0;
  final int total =
      (stats['harmless'] ?? 0) +
      (stats['undetected'] ?? 0) +
      malicious +
      suspicious;

  if (malicious == 0 && suspicious == 0) return null;

  final Risk risk = malicious >= 3
      ? Risk.high
      : (malicious >= 1 || suspicious >= 2)
          ? Risk.medium
          : Risk.low;

  return ScanItem(
    id: hash,
    title: name,
    subtitle: '$malicious/$total engines flagged this file',
    risk: risk,
    time: DateTime.now(),
    path: path,
  );
}
