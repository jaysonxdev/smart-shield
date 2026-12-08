package com.example.smartshield

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.app.usage.UsageStatsManager
import android.bluetooth.BluetoothDevice
import android.net.ConnectivityManager
import androidx.annotation.RequiresApi
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.FileObserver
import android.provider.MediaStore
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

class MainActivity : FlutterActivity() {
    private val permChannel = "com.smartshield/permissions"
    private val btChannelName = "com.smartshield/bluetooth"
    private var btMethodChannel: MethodChannel? = null

    // Native → Flutter channel for FileObserver download events.
    private var downloadEvtChannel: MethodChannel? = null
    // Watches /storage/emulated/0/Download via inotify for MOVED_TO / CLOSE_WRITE.
    private var downloadFileObserver: FileObserver? = null

    companion object {
        private const val BT_NOTIF_CHANNEL_ID = "bt_connections"
        private const val SCAN_PROGRESS_CHANNEL_ID = "auto_scan_progress"
        private const val SCAN_ALERT_CHANNEL_ID = "auto_scan_alerts"
        private const val DOWNLOAD_FOLDER = "/storage/emulated/0/Download"
    }

    // Receives ACTION_ACL_CONNECTED whenever any Bluetooth device connects.
    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return

            val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }

            // BLUETOOTH_CONNECT is required to read the device name on API 31+.
            // Fall back to "Unknown device" when the permission is absent.
            val deviceName: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                    PackageManager.PERMISSION_GRANTED
                ) {
                    device?.name ?: "Unknown device"
                } else {
                    "Unknown device"
                }
            } else {
                device?.name ?: "Unknown device"
            }

            showBluetoothNotification(deviceName)

            // Forward to Flutter so the app can react while foregrounded.
            runOnUiThread { btMethodChannel?.invokeMethod("bluetoothDeviceConnected", deviceName) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        createNotificationChannel()
        registerBluetoothReceiver()
    }

    override fun onDestroy() {
        super.onDestroy()
        downloadFileObserver?.stopWatching()
        downloadFileObserver = null
        try {
            unregisterReceiver(bluetoothReceiver)
        } catch (_: IllegalArgumentException) {
            // Receiver was never registered (edge-case defensive cleanup).
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(
                BT_NOTIF_CHANNEL_ID,
                "Bluetooth Connections",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = "Alerts when a Bluetooth device connects to your phone" })
            nm.createNotificationChannel(NotificationChannel(
                SCAN_PROGRESS_CHANNEL_ID,
                "Auto-scan progress",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Scanning progress for automatically checked downloads" })
            nm.createNotificationChannel(NotificationChannel(
                SCAN_ALERT_CHANNEL_ID,
                "Auto-scan alerts",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply { description = "Alerts for files flagged by VirusTotal during auto-scan" })
        }
    }

    private fun registerBluetoothReceiver() {
        val filter = IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bluetoothReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(bluetoothReceiver, filter)
        }
    }

    private fun showBluetoothNotification(deviceName: String) {
        val notification = NotificationCompat.Builder(this, BT_NOTIF_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_shield)
            .setContentTitle("Bluetooth device connected")
            .setContentText("$deviceName — make sure you recognize this device.")
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$deviceName — make sure you recognize this device.")
            )
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .build()

        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(System.currentTimeMillis().toInt(), notification)
    }

    private fun showScanNotification(path: String, state: String, detail: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notifId = path.hashCode()
        val filename = java.io.File(path).name

        if (state == "dismiss") {
            nm.cancel(notifId)
            return
        }

        val notif = when (state) {
            "scanning" -> NotificationCompat.Builder(this, SCAN_PROGRESS_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_shield)
                .setContentTitle("Scanning $filename…")
                .setContentText("Checking against VirusTotal")
                .setProgress(0, 0, true)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()

            "safe" -> NotificationCompat.Builder(this, SCAN_PROGRESS_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_shield)
                .setContentTitle("$filename is safe")
                .setContentText("No threats detected")
                .setOngoing(false)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()

            "flagged" -> {
                val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                val pendingIntent = launchIntent?.let {
                    android.app.PendingIntent.getActivity(
                        this, notifId, it,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
                    )
                }
                val body = detail.ifEmpty { "VirusTotal detected a potential threat" }
                NotificationCompat.Builder(this, SCAN_ALERT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_shield)
                    .setContentTitle("$filename flagged — tap to review")
                    .setContentText(body)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setContentIntent(pendingIntent)
                    .build()
            }

            else -> return
        }

        nm.notify(notifId, notif)
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, permChannel)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getAppPermissions" -> {
                        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                        Thread {
                            try {
                                val data = getAppPermissions()
                                mainHandler.post { result.success(data) }
                            } catch (e: Exception) {
                                mainHandler.post { result.error("ERROR", e.message, null) }
                            }
                        }.start()
                    }
                    "getHiddenApps" -> result.success(getHiddenApps())
                    "getDeviceAdminApps" -> result.success(getDeviceAdminApps())
                    "getAccessibilityApps" -> result.success(getAccessibilityApps())
                    "getBatteryAnomalies" -> {
                        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                        Thread {
                            try {
                                val data = getBatteryAnomalies()
                                mainHandler.post { result.success(data) }
                            } catch (e: Exception) {
                                mainHandler.post { result.error("ERROR", e.message, null) }
                            }
                        }.start()
                    }
                    "openUsageAccessSettings" -> {
                        startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        result.success(null)
                    }
                    "readFileBytes" -> {
                        val path = call.arguments as? String
                        if (path == null) {
                            result.error("INVALID_ARG", "path must be a String", null)
                        } else {
                            val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                            Thread {
                                try {
                                    val bytes = java.io.FileInputStream(path).use { it.readBytes() }
                                    android.util.Log.d("SmartShield", "[AutoScan] readFileBytes: read ${bytes.size} bytes from $path")
                                    mainHandler.post { result.success(bytes) }
                                } catch (e: Exception) {
                                    android.util.Log.e("SmartShield", "[AutoScan] readFileBytes failed for $path: ${e.message}", e)
                                    mainHandler.post { result.error("READ_ERROR", e.message, null) }
                                }
                            }.start()
                        }
                    }
                    "showScanNotification" -> {
                        @Suppress("UNCHECKED_CAST")
                        val args = call.arguments as? Map<String, Any>
                        if (args == null) {
                            result.error("INVALID_ARG", "expected Map arguments", null)
                        } else {
                            val path   = args["path"]   as? String ?: ""
                            val state  = args["state"]  as? String ?: ""
                            val detail = args["detail"] as? String ?: ""
                            if (path.isNotEmpty() && state.isNotEmpty()) {
                                showScanNotification(path, state, detail)
                            }
                            result.success(null)
                        }
                    }
                    "getRecentlyAddedFiles" -> {
                        val sinceSeconds = (call.arguments as? Number)?.toLong() ?: 0L
                        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                        Thread {
                            try {
                                val data = queryRecentlyAddedFiles(sinceSeconds)
                                mainHandler.post { result.success(data) }
                            } catch (e: Exception) {
                                mainHandler.post { result.error("ERROR", e.message, null) }
                            }
                        }.start()
                    }
                    "getNetworkAnomalies" -> {
                        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
                        Thread {
                            try {
                                val data = getNetworkAnomalies()
                                mainHandler.post { result.success(data) }
                            } catch (e: Exception) {
                                mainHandler.post { result.error("ERROR", e.message, null) }
                            }
                        }.start()
                    }
                    else -> result.notImplemented()
                }
            }

        // Separate channel used for native → Flutter Bluetooth events.
        btMethodChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, btChannelName)

        // Channel for pushing FileObserver download-complete events to Flutter.
        downloadEvtChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "com.smartshield/downloads")
        startDownloadObserver()
    }

    private fun startDownloadObserver() {
        downloadFileObserver?.stopWatching()
        val mask = FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE
        downloadFileObserver = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : FileObserver(java.io.File(DOWNLOAD_FOLDER), mask) {
                override fun onEvent(event: Int, path: String?) =
                    handleDownloadFileEvent(path)
            }
        } else {
            @Suppress("DEPRECATION")
            object : FileObserver(DOWNLOAD_FOLDER, mask) {
                override fun onEvent(event: Int, path: String?) =
                    handleDownloadFileEvent(path)
            }
        }
        downloadFileObserver?.startWatching()
        android.util.Log.d("SmartShield", "[AutoScan] FileObserver watching $DOWNLOAD_FOLDER")
    }

    // Called from a background inotify thread — must post to main before touching channel.
    private fun handleDownloadFileEvent(filename: String?) {
        if (filename == null) return
        // Skip hidden files and in-progress download temporaries.
        if (filename.startsWith(".") ||
            filename.endsWith(".crdownload") ||
            filename.endsWith(".tmp") ||
            filename.endsWith(".part")
        ) return
        val fullPath = "$DOWNLOAD_FOLDER/$filename"
        android.util.Log.d("SmartShield", "[AutoScan] FileObserver: $fullPath")
        runOnUiThread {
            downloadEvtChannel?.invokeMethod("onDownloadComplete", fullPath)
        }
    }

    private fun checkUsageStatsPermission(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(),
            packageName,
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun getBatteryAnomalies(): Map<String, Any> {
        if (!checkUsageStatsPermission()) {
            return mapOf("permissionGranted" to false, "apps" to emptyList<Any>())
        }

        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        val windowStart = now - 24L * 60 * 60 * 1000

        val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, windowStart, now)
            ?: return mapOf("permissionGranted" to true, "apps" to emptyList<Any>())

        // Aggregate by package — INTERVAL_BEST can return multiple records per app.
        val fgMs = mutableMapOf<String, Long>()
        val svcMs = mutableMapOf<String, Long>()
        for (stat in stats) {
            fgMs[stat.packageName] = (fgMs[stat.packageName] ?: 0L) + stat.totalTimeInForeground
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                svcMs[stat.packageName] =
                    (svcMs[stat.packageName] ?: 0L) + stat.totalTimeForegroundServiceUsed
            }
        }

        val pm = packageManager
        val anomalies = mutableListOf<Map<String, Any>>()

        for ((pkgName, totalFgMs) in fgMs) {
            if (pkgName == packageName) continue
            val fgMinutes = (totalFgMs / 60_000L).toInt()
            if (fgMinutes < 10) continue  // Skip trivially short use.

            try {
                val appInfo = pm.getApplicationInfo(pkgName, 0)
                val isSystem =
                    (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                if (isSystem) continue

                val appName = pm.getApplicationLabel(appInfo).toString()
                val reasons = mutableListOf<String>()
                var severity = "low"

                if (fgMinutes >= 180) {
                    val h = fgMinutes / 60
                    val m = fgMinutes % 60
                    reasons.add("${h}h ${m}m active in the last 24h")
                    severity = if (fgMinutes >= 360) "high" else "medium"
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val bgMinutes = ((svcMs[pkgName] ?: 0L) / 60_000L).toInt()
                    if (bgMinutes >= 30) {
                        reasons.add("${bgMinutes}m background service running")
                        if (severity == "low") severity = "medium"
                    }
                }

                if (reasons.isNotEmpty()) {
                    anomalies.add(
                        mapOf(
                            "appName" to appName,
                            "packageName" to pkgName,
                            "reasons" to reasons,
                            "foregroundMinutes" to fgMinutes,
                            "severity" to severity,
                        ),
                    )
                }
            } catch (_: Exception) {
                continue
            }
        }

        anomalies.sortByDescending { (it["foregroundMinutes"] as? Int) ?: 0 }
        return mapOf("permissionGranted" to true, "apps" to anomalies)
    }

    private fun getNetworkAnomalies(): Map<String, Any> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return mapOf("permissionGranted" to true, "apps" to emptyList<Any>())
        }
        if (!checkUsageStatsPermission()) {
            return mapOf("permissionGranted" to false, "apps" to emptyList<Any>())
        }
        return collectNetworkAnomalies()
    }

    @Suppress("DEPRECATION")
    @RequiresApi(Build.VERSION_CODES.M)
    private fun collectNetworkAnomalies(): Map<String, Any> {
        val nsm = getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
        val now = System.currentTimeMillis()
        val windowStart = now - 24L * 60 * 60 * 1000

        val wifiByUid = mutableMapOf<Int, Long>()
        val mobileByUid = mutableMapOf<Int, Long>()

        // WiFi: null subscriberId is valid on all API levels for Wi-Fi.
        try {
            val stats = nsm.querySummary(ConnectivityManager.TYPE_WIFI, null, windowStart, now)
            val bucket = NetworkStats.Bucket()
            while (stats.hasNextBucket()) {
                stats.getNextBucket(bucket)
                if (bucket.uid < android.os.Process.FIRST_APPLICATION_UID) continue
                wifiByUid[bucket.uid] = (wifiByUid[bucket.uid] ?: 0L) + bucket.rxBytes + bucket.txBytes
            }
            stats.close()
        } catch (_: Exception) {}

        // Mobile: null subscriberId works on API 29+; on API 23-28 this may throw — absorbed by catch.
        try {
            val stats = nsm.querySummary(ConnectivityManager.TYPE_MOBILE, null, windowStart, now)
            val bucket = NetworkStats.Bucket()
            while (stats.hasNextBucket()) {
                stats.getNextBucket(bucket)
                if (bucket.uid < android.os.Process.FIRST_APPLICATION_UID) continue
                mobileByUid[bucket.uid] = (mobileByUid[bucket.uid] ?: 0L) + bucket.rxBytes + bucket.txBytes
            }
            stats.close()
        } catch (_: Exception) {}

        val pm = packageManager
        val anomalies = mutableListOf<Map<String, Any>>()

        for (uid in (wifiByUid.keys + mobileByUid.keys).toSet()) {
            val wifiBytes = wifiByUid[uid] ?: 0L
            val mobileBytes = mobileByUid[uid] ?: 0L
            val totalBytes = wifiBytes + mobileBytes
            val totalMb = totalBytes / (1024 * 1024)
            val mobileMb = mobileBytes / (1024 * 1024)

            val packages = pm.getPackagesForUid(uid) ?: continue

            for (pkgName in packages) {
                if (pkgName == packageName) continue
                try {
                    val appInfo = pm.getApplicationInfo(pkgName, 0)
                    if ((appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) continue

                    val appName = pm.getApplicationLabel(appInfo).toString()
                    val reasons = mutableListOf<String>()
                    var severity = "low"

                    when {
                        totalMb >= 2048 -> {
                            reasons.add("${formatDataSize(totalBytes)} transferred in last 24h")
                            severity = "high"
                        }
                        totalMb >= 500 -> {
                            reasons.add("${formatDataSize(totalBytes)} transferred in last 24h")
                            severity = "medium"
                        }
                    }

                    when {
                        mobileMb >= 500 -> {
                            reasons.add("${formatDataSize(mobileBytes)} on mobile data")
                            severity = "high"
                        }
                        mobileMb >= 100 -> {
                            reasons.add("${formatDataSize(mobileBytes)} on mobile data")
                            if (severity == "low") severity = "medium"
                        }
                    }

                    if (reasons.isNotEmpty()) {
                        anomalies.add(
                            mapOf(
                                "appName" to appName,
                                "packageName" to pkgName,
                                "reasons" to reasons,
                                "totalMb" to totalMb.toInt(),
                                "severity" to severity,
                            ),
                        )
                    }
                    break  // One entry per UID — use first non-system package found.
                } catch (_: Exception) {
                    continue
                }
            }
        }

        anomalies.sortByDescending { (it["totalMb"] as? Int) ?: 0 }
        return mapOf("permissionGranted" to true, "apps" to anomalies)
    }

    private fun formatDataSize(bytes: Long): String {
        return if (bytes >= 1024L * 1024 * 1024) {
            "${"%.1f".format(bytes.toDouble() / (1024L * 1024 * 1024))}GB"
        } else {
            "${bytes / (1024 * 1024)}MB"
        }
    }

    // _DATA and DATE_ADDED are deprecated under scoped storage but remain readable
    // for apps holding READ_EXTERNAL_STORAGE, which this app declares.
    @Suppress("DEPRECATION")
    private fun queryRecentlyAddedFiles(sinceEpochSeconds: Long): List<Map<String, Any>> {
        val results = mutableListOf<Map<String, Any>>()
        val seen = mutableSetOf<String>()
        val tag = "SmartShield"

        // Dump the raw unfiltered MediaStore.Files index first so we can confirm
        // whether PDFs appear at all before any of our own filters run.
        dumpMediaStoreFiles(sinceEpochSeconds)

        // MediaStore.Files is the primary source — confirmed working on this device.
        // MediaStore.Downloads returns 0 results on MIUI regardless of what's on disk,
        // so it is queried second as a fallback for non-MIUI devices only.
        collectFromUri(MediaStore.Files.getContentUri("external"), sinceEpochSeconds, results, seen)
        android.util.Log.d(tag, "[AutoScan] Files URI: ${results.size} file(s) queued")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val before = results.size
            collectFromUri(MediaStore.Downloads.EXTERNAL_CONTENT_URI, sinceEpochSeconds, results, seen)
            android.util.Log.d(tag, "[AutoScan] Downloads URI added ${results.size - before} additional file(s)")
        }

        return results
    }

    // Dumps every row MediaStore.Files knows about since sinceEpochSeconds with NO extra
    // filters — used to confirm whether PDFs are indexed at all on this device.
    @Suppress("DEPRECATION")
    private fun dumpMediaStoreFiles(sinceEpochSeconds: Long) {
        val tag = "SmartShield"
        val uri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.DATE_ADDED,
        )
        val selection = "${MediaStore.Files.FileColumns.DATE_ADDED} > ?"
        val selectionArgs = arrayOf(sinceEpochSeconds.toString())
        val sortOrder = "${MediaStore.Files.FileColumns.DATE_ADDED} ASC"

        try {
            contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
                android.util.Log.d(tag, "[AutoScan] === MediaStore.Files raw dump: ${cursor.count} row(s) since epoch=$sinceEpochSeconds ===")
                val nameCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                val dataCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                val dateCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATE_ADDED)
                while (cursor.moveToNext()) {
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else "?"
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else "?"
                    val size = if (sizeCol >= 0) cursor.getLong(sizeCol) else -1L
                    val path = if (dataCol >= 0) cursor.getString(dataCol) else "?"
                    val date = if (dateCol >= 0) cursor.getLong(dateCol) else -1L
                    android.util.Log.d(tag, "[AutoScan]   name=$name  mime=$mime  size=${size}B  date=$date  path=$path")
                }
                android.util.Log.d(tag, "[AutoScan] === end dump ===")
            } ?: android.util.Log.w(tag, "[AutoScan] dumpMediaStoreFiles: query returned null cursor")
        } catch (e: Exception) {
            android.util.Log.e(tag, "[AutoScan] dumpMediaStoreFiles EXCEPTION: ${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun collectFromUri(
        uri: android.net.Uri,
        sinceEpochSeconds: Long,
        into: MutableList<Map<String, Any>>,
        seen: MutableSet<String>,
    ) {
        val tag = "SmartShield"
        val projection = arrayOf(
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.MIME_TYPE,
        )
        val selection =
            "${MediaStore.Files.FileColumns.DATE_ADDED} > ? AND ${MediaStore.Files.FileColumns.SIZE} > 0"
        val selectionArgs = arrayOf(sinceEpochSeconds.toString())
        val sortOrder = "${MediaStore.Files.FileColumns.DATE_ADDED} ASC"

        android.util.Log.d(tag, "[AutoScan] collectFromUri: uri=$uri since=$sinceEpochSeconds")
        android.util.Log.d(tag, "[AutoScan]   selection: $selection args=${selectionArgs.toList()}")

        try {
            val cursor = contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)
            if (cursor == null) {
                android.util.Log.w(tag, "[AutoScan]   query returned null cursor for $uri")
                return
            }
            cursor.use {
                val dataCol = it.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                val nameCol = it.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                val sizeCol = it.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                val mimeCol = it.getColumnIndex(MediaStore.Files.FileColumns.MIME_TYPE)
                android.util.Log.d(tag, "[AutoScan]   cursor.count=${it.count} cols: data=$dataCol name=$nameCol size=$sizeCol mime=$mimeCol")

                while (it.moveToNext()) {
                    val name = if (nameCol >= 0) it.getString(nameCol) else null
                    val mime = if (mimeCol >= 0) it.getString(mimeCol) else null
                    val size = if (sizeCol >= 0) it.getLong(sizeCol) else 0L
                    val path = if (dataCol >= 0) it.getString(dataCol) else null

                    android.util.Log.d(tag, "[AutoScan]   row: name=$name  mime=$mime  size=$size  path=${path ?: "NULL"}")

                    if (path == null || path.isEmpty() || !seen.add(path)) continue
                    into.add(
                        mapOf(
                            "path" to path,
                            "name" to (name ?: path.substringAfterLast('/')),
                            "size" to size,
                            "mimeType" to (mime ?: ""),
                        ),
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.e(tag, "[AutoScan]   EXCEPTION querying $uri: ${e.javaClass.simpleName}: ${e.message}", e)
        }
    }

    private fun wasUsedRecently(appOps: AppOpsManager, packageName: String, op: String): Boolean {
        return try {
            val uid = packageManager.getPackageInfo(packageName, 0).applicationInfo
            if (uid == null) return false
            val mode = appOps.checkOpNoThrow(op, uid.uid, packageName)
            mode == AppOpsManager.MODE_ALLOWED
        } catch (e: Exception) {
            false
        }
    }

    private fun getAppPermissions(): List<Map<String, Any>> {
        val pm = packageManager
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)

        return apps.mapNotNull { appInfo ->
            try {
                val appName = pm.getApplicationLabel(appInfo).toString()
                val packageName = appInfo.packageName

                val perms: List<String> = try {
                    pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
                        .requestedPermissions?.toList() ?: emptyList()
                } catch (e: Exception) { emptyList() }

                if (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
                    && perms.isEmpty()) {
                    return@mapNotNull null
                }

                if (perms.isEmpty()) return@mapNotNull null

                val friendlyPerms: List<String> = perms.map {
                    it.removePrefix("android.permission.")
                        .replace("_", " ")
                        .lowercase()
                        .replaceFirstChar { c -> c.uppercase() }
                }

                mapOf(
                    "appName" to appName,
                    "packageName" to packageName,
                    "permissions" to friendlyPerms,
                    "isSystemApp" to ((appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0),
                    "usedCameraRecently" to wasUsedRecently(appOps, packageName, AppOpsManager.OPSTR_CAMERA),
                    "usedMicRecently" to wasUsedRecently(appOps, packageName, AppOpsManager.OPSTR_RECORD_AUDIO),
                    "usedLocationRecently" to wasUsedRecently(appOps, packageName, AppOpsManager.OPSTR_FINE_LOCATION),
                )
            } catch (e: Exception) { null }
        }
    }

    private fun getHiddenApps(): List<Map<String, Any>> {
        val pm = packageManager
        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)

        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launcherApps = pm.queryIntentActivities(launcherIntent, 0)
            .map { it.activityInfo.packageName }
            .toSet()

        return apps.mapNotNull { appInfo ->
            try {
                if (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0)
                    return@mapNotNull null

                val packageName = appInfo.packageName
                val appName = pm.getApplicationLabel(appInfo).toString()

                if (packageName == this.packageName) return@mapNotNull null
                if (packageName in launcherApps) return@mapNotNull null

                val perms = try {
                    pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
                        .requestedPermissions?.toList() ?: emptyList()
                } catch (e: Exception) { emptyList() }

                val sensitivePerms = listOf(
                    "android.permission.CAMERA",
                    "android.permission.RECORD_AUDIO",
                    "android.permission.ACCESS_FINE_LOCATION",
                    "android.permission.READ_CONTACTS",
                    "android.permission.READ_SMS",
                    "android.permission.READ_CALL_LOG",
                    "android.permission.PROCESS_OUTGOING_CALLS",
                )

                val foundSensitive = perms.filter { it in sensitivePerms }
                if (foundSensitive.isEmpty()) return@mapNotNull null

                mapOf(
                    "appName" to appName,
                    "packageName" to packageName,
                    "sensitivePermissions" to foundSensitive.map {
                        it.removePrefix("android.permission.")
                            .replace("_", " ")
                            .lowercase()
                            .replaceFirstChar { c -> c.uppercase() }
                    },
                )
            } catch (e: Exception) { null }
        }
    }

    private fun getDeviceAdminApps(): List<Map<String, Any>> {
        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admins = dpm.activeAdmins ?: return emptyList()

        return admins.mapNotNull { admin ->
            try {
                val appInfo = packageManager.getApplicationInfo(admin.packageName, 0)
                val appName = packageManager.getApplicationLabel(appInfo).toString()
                mapOf(
                    "appName" to appName,
                    "packageName" to admin.packageName,
                )
            } catch (e: Exception) { null }
        }
    }

    private fun getAccessibilityApps(): List<Map<String, Any>> {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val services = am.getEnabledAccessibilityServiceList(
            android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        )

        return services.mapNotNull { service ->
            try {
                val packageName = service.resolveInfo.serviceInfo.packageName
                val appInfo = packageManager.getApplicationInfo(packageName, 0)
                val appName = packageManager.getApplicationLabel(appInfo).toString()

                if (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0)
                    return@mapNotNull null

                mapOf(
                    "appName" to appName,
                    "packageName" to packageName,
                    "serviceName" to service.resolveInfo.serviceInfo.name,
                )
            } catch (e: Exception) { null }
        }
    }
}
