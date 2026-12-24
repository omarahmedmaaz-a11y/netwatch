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
import android.os.IBinder
import android.os.Process
import android.net.Uri
import android.provider.Settings
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class NetWatchService : Service() {

    companion object {
        const val CHANNEL_ID = "netwatch_bg_channel"
        const val NOTIF_ID = 1001
        const val ACTION_STATUS = "com.netwatch.agent.STATUS"
        const val EXTRA_STATUS = "status"
        const val ALERT_CHANNEL_ID = "netwatch_alerts"
        const val ALERT_NOTIF_ID = 1002
        const val NEAR_LIMIT_THRESHOLD_BYTES = 150L * 1024 * 1024 // 150 MB
        const val EXTRA_STATS = "stats"
        const val ACTION_STOP = "com.netwatch.agent.STOP"

        @Volatile
        var isRunning: Boolean = false
    }

    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var task: ScheduledFuture<*>? = null
    private var lastAppsQueryTs: Long = 0L
    private var cachedTopApps: JSONArray = JSONArray()

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMonitoring()
            return START_NOT_STICKY
        }

        if (!isRunning) {
            isRunning = true
            startForeground(NOTIF_ID, buildNotification("جاري الاتصال بالكمبيوتر..."))
            task = scheduler.scheduleAtFixedRate(
                { sendReport() },
                0L,
                10L,
                TimeUnit.SECONDS
            )
            broadcastStatus("متصل بالكمبيوتر ويعمل في الخلفية", "")
        }
        return START_STICKY
    }

    private fun stopMonitoring() {
        isRunning = false
        task?.cancel(true)
        task = null
        broadcastStatus("متوقف", "")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isRunning = false
        task?.cancel(true)
        scheduler.shutdownNow()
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

    private var lastTopAppLabel: String = ""
    private var lastTopAppPackage: String? = null

    private fun getTopWifiApps(startMs: Long, endMs: Long): JSONArray {
        val now = System.currentTimeMillis()
        if (now - lastAppsQueryTs < 30_000L && cachedTopApps.length() > 0) {
            return cachedTopApps
        }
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
                val special = uid == 0 ||
                    uid == NetworkStats.Bucket.UID_REMOVED ||
                    uid == NetworkStats.Bucket.UID_TETHERING
                if ((uid > 0 || special) && bytes > 0L) {
                    byUid[uid] = (byUid[uid] ?: 0L) + bytes
                }
            }
            stats.close()

            // أعلى 10 تطبيقات + بنود النظام والهوتسبوت والتطبيقات الممسوحة
            val specialUids = setOf(0, NetworkStats.Bucket.UID_REMOVED, NetworkStats.Bucket.UID_TETHERING)
            val (specials, apps) = byUid.entries.partition { it.key in specialUids }
            val sorted = (apps.sortedByDescending { it.value }.take(10) + specials)
                .sortedByDescending { it.value }
            var topRealAppSet = false
            for ((uid, bytes) in sorted) {
                val appLabel = when (uid) {
                    0 -> "نظام أندرويد"
                    NetworkStats.Bucket.UID_REMOVED -> "تطبيقات ممسوحة"
                    NetworkStats.Bucket.UID_TETHERING -> "الهوتسبوت"
                    else -> resolveAppName(pm, uid)
                }
                if (!topRealAppSet && uid !in specialUids) {
                    lastTopAppLabel = appLabel
                    lastTopAppPackage = pm.getPackagesForUid(uid)?.firstOrNull()
                    topRealAppSet = true
                }
                val obj = JSONObject()
                obj.put("app", appLabel)
                obj.put("bytes", bytes)
                result.put(obj)
            }
            cachedTopApps = result
            lastAppsQueryTs = now
        } catch (_: Exception) {
            // Keep cached list if query fails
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
        val prefs = getSharedPreferences("netwatch_prefs", Context.MODE_PRIVATE)
        val serverIp = prefs.getString("pc_ip", "192.168.100.124")
            ?.trim()
            .orEmpty()
            .ifEmpty { "192.168.100.124" }
        val port = prefs.getString("port", "5000")
            ?.trim()
            .orEmpty()
            .ifEmpty { "5000" }
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?: (Build.MODEL ?: "android")
        val savedName = prefs.getString("device_name", "")?.trim().orEmpty()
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
            bytesRx = if (rx >= 0L) rx else 0L
            bytesTx = if (tx >= 0L) tx else 0L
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
            // إجمالي امبارح، عشان يكمل اللي ماتبعتش قبل نص الليل
            if (mode == "daily") {
                val cal = Calendar.getInstance()
                cal.timeInMillis = startMs
                cal.add(Calendar.DATE, -1)
                getWifiDailyTotals(cal.timeInMillis, startMs)?.let { (rx, tx) ->
                    put("yesterday", java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time))
                    put("yesterday_rx", rx)
                    put("yesterday_tx", tx)
                }
            }
        }

        var conn: HttpURLConnection? = null
        try {
            val url = URL("http://$serverIp:$port/api/report")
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
                val respText = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                    it.readText()
                }
                val json = JSONObject(respText)
                val todayBytes = json.optLong("today_bytes", bytesRx + bytesTx)
                val monthBytes = json.optLong("month_bytes", 0L)
                val overLimit = json.optBoolean("over_limit", false)
                val dailyLimitGb = json.optDouble("daily_limit_gb", 0.0)

                val todayStr = formatBytes(todayBytes)
                val monthStr = formatBytes(monthBytes)
                val statsLine = "اليوم: $todayStr  |  الشهر: $monthStr"
                val statusLine = if (overLimit) {
                    "تخطّيت الحد اليومي!"
                } else {
                    "متصل بالكمبيوتر ويعمل في الخلفية"
                }
                val notifText = if (overLimit) {
                    "$statsLine (تخطّى الحد!)"
                } else {
                    statsLine
                }

                updateNotification(notifText)
                broadcastStatus(statusLine, statsLine)
                maybeSendNearLimitAlert(prefs, dailyLimitGb, todayBytes, overLimit)
            } else {
                updateNotification("خطأ من السيرفر ($code)")
                broadcastStatus("خطأ من السيرفر ($code)", "")
            }
        } catch (_: Exception) {
            updateNotification("غير متصل بالكمبيوتر — جاري إعادة المحاولة...")
            broadcastStatus("غير متصل بالسيرفر — جاري إعادة المحاولة", "")
        } finally {
            conn?.disconnect()
        }
    }

    private fun maybeSendNearLimitAlert(
        prefs: android.content.SharedPreferences,
        dailyLimitGb: Double,
        todayBytes: Long,
        overLimit: Boolean
    ) {
        if (dailyLimitGb <= 0.0 || overLimit) return
        val limitBytes = (dailyLimitGb * 1024 * 1024 * 1024).toLong()
        val remaining = limitBytes - todayBytes
        if (remaining <= 0 || remaining > NEAR_LIMIT_THRESHOLD_BYTES) return

        val today = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())
        val lastAlertDay = prefs.getString("near_limit_alert_day", "")
        if (lastAlertDay == today) return
        prefs.edit().putString("near_limit_alert_day", today).apply()

        val appPart = if (lastTopAppLabel.isNotBlank()) " أكتر استهلاك: $lastTopAppLabel." else ""
        val text = "باقيلك ${formatBytes(remaining)} بس من حدك اليومي.$appPart"

        val targetIntent = lastTopAppPackage?.let { pkg ->
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
        } ?: Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            1,
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setContentTitle("NetWatch — قربت تخلّص حدك اليومي")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(ALERT_NOTIF_ID, notif)
    }

    private fun broadcastStatus(status: String, stats: String) {
        val intent = Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS, status)
            putExtra(EXTRA_STATS, stats)
        }
        sendBroadcast(intent)
    }

    private fun formatBytes(bytes: Long): String {
        val b = bytes.toDouble()
        return when {
            b >= 1024.0 * 1024.0 * 1024.0 -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
            b >= 1024.0 * 1024.0 -> String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0))
            b >= 1024.0 -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            else -> "$bytes B"
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "NetWatch Background",
                NotificationManager.IMPORTANCE_LOW
            )
            val alertChannel = NotificationChannel(
                ALERT_CHANNEL_ID,
                "NetWatch — تنبيهات الحد اليومي",
                NotificationManager.IMPORTANCE_HIGH
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
            nm?.createNotificationChannel(alertChannel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("NetWatch")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(text))
    }
}
