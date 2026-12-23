package com.netwatch.agent

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.concurrent.Executors

class NetWatchService : Service() {

    companion object {
        const val CHANNEL_ID = "netwatch_monitor_channel"
        const val NOTIFICATION_ID = 1001
        const val PREFS_NAME = "netwatch_prefs"
        const val KEY_SERVER_IP = "server_ip"
        const val KEY_DEVICE_NAME = "device_name"
        const val KEY_RUNNING = "is_running"
        const val KEY_TODAY_TEXT = "today_text"
        const val KEY_MONTH_TEXT = "month_text"
        const val KEY_STATUS_TEXT = "status_text"
        const val DEFAULT_IP = "192.168.100.124"
        const val INTERVAL_MS = 10_000L

        @Volatile
        var isRunning = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private val reportRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            executor.execute { sendReport() }
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_RUNNING, true).apply()

        startForeground(NOTIFICATION_ID, buildNotification("جاري الاتصال بالكمبيوتر..."))
        handler.removeCallbacks(reportRunnable)
        handler.post(reportRunnable)

        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacks(reportRunnable)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_RUNNING, false).apply()
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun startOfTodayMillis(): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun getWifiDailyTotals(startMs: Long, endMs: Long): Pair<Long, Long>? {
        return try {
            val nsm = getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager
                ?: return null
            val bucket = nsm.querySummaryForDevice(
                ConnectivityManager.TYPE_WIFI,
                null,
                startMs,
                endMs
            )
            val rx = bucket.rxBytes.coerceAtLeast(0L)
            val tx = bucket.txBytes.coerceAtLeast(0L)
            Pair(rx, tx)
        } catch (_: Exception) {
            null
        }
    }

    private fun getTopWifiApps(startMs: Long, endMs: Long): JSONArray {
        val result = JSONArray()
        try {
            val nsm = getSystemService(Context.NETWORK_STATS_SERVICE) as? NetworkStatsManager
                ?: return result
            val pm = packageManager
            val stats = nsm.querySummary(
                ConnectivityManager.TYPE_WIFI,
                null,
                startMs,
                endMs
            )
            val byUid = HashMap<Int, Long>()
            val bucket = NetworkStats.Bucket()
            while (stats.hasNextBucket()) {
                stats.getNextBucket(bucket)
                val uid = bucket.uid
                val bytes = bucket.rxBytes.coerceAtLeast(0L) + bucket.txBytes.coerceAtLeast(0L)
                if (uid > 0 && bytes > 0L) {
                    byUid[uid] = (byUid[uid] ?: 0L) + bytes
                }
            }
            stats.close()

            val sorted = byUid.entries.sortedByDescending { it.value }.take(5)
            for ((uid, bytes) in sorted) {
                val appLabel = resolveAppName(pm, uid)
                val obj = JSONObject()
                obj.put("app", appLabel)
                obj.put("bytes", bytes)
                result.put(obj)
            }
        } catch (_: Exception) {
            // Return empty array if permission revoked or query fails
        }
        return result
    }

    private fun resolveAppName(pm: PackageManager, uid: Int): String {
        return try {
            val packages = pm.getPackagesForUid(uid)
            if (!packages.isNullOrEmpty()) {
                val appInfo = pm.getApplicationInfo(packages[0], 0)
                pm.getApplicationLabel(appInfo).toString().ifBlank { packages[0] }
            } else {
                "System ($uid)"
            }
        } catch (_: Exception) {
            "System ($uid)"
        }
    }

    private fun sendReport() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val serverIp = prefs.getString(KEY_SERVER_IP, DEFAULT_IP)?.trim().orEmpty().ifEmpty { DEFAULT_IP }
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: Build.MODEL
        val savedName = prefs.getString(KEY_DEVICE_NAME, "")?.trim().orEmpty()
        val deviceName = savedName.ifEmpty { Build.MODEL ?: "Android" }

        val startMs = startOfTodayMillis()
        val nowMs = System.currentTimeMillis()
        val usageAllowed = hasUsageAccess()

        val wifiTotals = if (usageAllowed) getWifiDailyTotals(startMs, nowMs) else null
        val bytesRx: Long
        val bytesTx: Long
        val mode: String

        if (wifiTotals != null) {
            bytesRx = wifiTotals.first
            bytesTx = wifiTotals.second
            mode = "daily"
        } else {
            val rx = TrafficStats.getTotalRxBytes()
            val tx = TrafficStats.getTotalTxBytes()
            bytesRx = if (rx >= 0) rx else 0L
            bytesTx = if (tx >= 0) tx else 0L
            mode = "counter"
        }

        val topApps = if (usageAllowed) getTopWifiApps(startMs, nowMs) else JSONArray()

        val payload = JSONObject().apply {
            put("device_id", deviceId)
            put("device_name", deviceName)
            put("device_type", "phone")
            put("bytes_rx", bytesRx)
            put("bytes_tx", bytesTx)
            put("mode", mode)
            put("top_apps", topApps)
        }

        var conn: HttpURLConnection? = null
        try {
            val url = URL("http://$serverIp:5000/api/report")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 5000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(payload.toString())
                writer.flush()
            }

            val code = conn.responseCode
            if (code in 200..299) {
                val respText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(respText)
                val todayBytes = json.optLong("today_bytes", bytesRx + bytesTx)
                val monthBytes = json.optLong("month_bytes", 0L)
                val overLimit = json.optBoolean("over_limit", false)

                val todayStr = formatBytes(todayBytes)
                val monthStr = formatBytes(monthBytes)
                val statusStr = if (overLimit) "تخطّيت الحد اليومي!" else "متصل بالكمبيوتر ويعمل في الخلفية"

                prefs.edit()
                    .putString(KEY_TODAY_TEXT, todayStr)
                    .putString(KEY_MONTH_TEXT, monthStr)
                    .putString(KEY_STATUS_TEXT, statusStr)
                    .apply()

                updateNotification("اليوم: $todayStr \vert{} الشهر: $monthStr" + if (overLimit) " (تخطّى الحد!)" else "")
            } else {
                updateNotification("خطأ في الاتصال بالسيرفر ($code)")
            }
        } catch (_: Exception) {
            prefs.edit().putString(KEY_STATUS_TEXT, "غير متصل بالسيرفر — جاري إعادة المحاولة").apply()
            updateNotification("غير متصل بالكمبيوتر — جاري إعادة المحاولة...")
        } finally {
            conn?.disconnect()
        }
    }

    private fun formatBytes(bytes: Long): String {
        val b = bytes.toDouble()
        return when {
            b >= 1024.0 * 1024.0 * 1024.0 -> String.format("%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
            b >= 1024.0 * 1024.0 -> String.format("%.2f MB", b / (1024.0 * 1024.0))
            b >= 1024.0 -> String.format("%.1f KB", b / 1024.0)
            else -> "$bytes B"
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "NetWatch Monitor",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val builder = if (
