package com.netwatch.agent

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
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.os.Build
import android.os.IBinder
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
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification("جاري الاتصال بالكمبيوتر...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        isRunning = true
        startLoop()
        return START_STICKY
    }

    private fun fmtBytes(b: Long): String {
        if (b <= 0L) return "0 B"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            b >= gb -> String.format(Locale.US, "%.2f GB", b / gb)
            b >= mb -> String.format(Locale.US, "%.2f MB", b / mb)
            b >= kb -> String.format(Locale.US, "%.1f KB", b / kb)
            else -> "$b B"
        }
    }

    @Suppress("DEPRECATION")
    private fun queryTopAppsToday(): JSONArray {
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastAppsQueryTs < 30_000L && cachedTopApps.length() > 0) {
            return cachedTopApps
        }
        val arr = JSONArray()
        try {
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val startMs = cal.timeInMillis
            val nsm = getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
            val totalsByUid = HashMap<Int, Long>()

            fun accumulate(networkType: Int) {
                var stats: NetworkStats? = null
                try {
                    stats = nsm.querySummary(networkType, null, startMs, nowMs)
                    val bucket = NetworkStats.Bucket()
                    while (stats.hasNextBucket()) {
                        stats.getNextBucket(bucket)
                        val uid = bucket.uid
                        if (uid <= 1000) continue
                        val sum = bucket.rxBytes + bucket.txBytes
                        if (sum > 0L) {
                            totalsByUid[uid] = (totalsByUid[uid] ?: 0L) + sum
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { stats?.close() } catch (_: Exception) {}
                }
            }

            accumulate(ConnectivityManager.TYPE_WIFI)
            accumulate(ConnectivityManager.TYPE_MOBILE)

            val pm = packageManager
            val top = totalsByUid.entries
                .sortedByDescending { it.value }
                .take(5)

            for ((uid, bytes) in top) {
                val pkgs = pm.getPackagesForUid(uid)
                val label = if (!pkgs.isNullOrEmpty()) {
                    try {
                        val ai = pm.getApplicationInfo(pkgs[0], PackageManager.GET_META_DATA)
                        pm.getApplicationLabel(ai).toString()
                    } catch (_: Exception) {
                        pkgs[0].substringAfterLast('.')
                    }
                } else {
                    "تطبيق آخر"
                }
                arr.put(JSONObject().apply {
                    put("app", label)
                    put("bytes", bytes)
                })
            }
            cachedTopApps = arr
            lastAppsQueryTs = nowMs
        } catch (_: Exception) {
        }
        return arr
    }

    private fun startLoop() {
        task?.cancel(true)
        val prefs = getSharedPreferences("netwatch_prefs", Context.MODE_PRIVATE)
        val ip = prefs.getString("pc_ip", "192.168.100.124") ?: "192.168.100.124"
        val port = prefs.getString("port", "5000") ?: "5000"
        val name = prefs.getString("device_name", Build.MODEL ?: "موبايل أندرويد") ?: "موبايل أندرويد"
        val deviceId = prefs.getString("device_id", null)
            ?: "android-${java.util.UUID.randomUUID().toString().take(8)}".also {
                prefs.edit().putString("device_id", it).apply()
            }
        val endpoint = "http://$ip:$port/api/report"

        task = scheduler.scheduleAtFixedRate({
            val rx = TrafficStats.getTotalRxBytes().let { if (it == TrafficStats.UNSUPPORTED.toLong() || it < 0) 0L else it }
            val tx = TrafficStats.getTotalTxBytes().let { if (it == TrafficStats.UNSUPPORTED.toLong() || it < 0) 0L else it }
            val topApps = queryTopAppsToday()

            try {
                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5000
                    readTimeout = 5000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }

                val body = JSONObject().apply {
                    put("device_id", deviceId)
                    put("device_name", name)
                    put("device_type", "phone")
                    put("bytes_rx", rx)
                    put("bytes_tx", tx)
                    put("mode", "counter")
                    put("top_apps", topApps)
                }

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                val code = conn.responseCode
                val respText = if (code in 200..299) {
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                } else ""
                conn.disconnect()

                if (code in 200..299 && respText.isNotEmpty()) {
                    val json = JSONObject(respText)
                    val todayBytes = json.optLong("today_bytes", 0L)
                    val monthBytes = json.optLong("month_bytes", 0L)
                    val limitGb = json.optDouble("daily_limit_gb", 0.0)
                    val overLimit = json.optBoolean("over_limit", false)

                    val limitLabel = if (limitGb > 0) String.format(Locale.US, " / %.1f GB", limitGb) else ""
                    val statusText = if (overLimit) {
                        "تحذير: تخطّيت الحد اليومي ($limitGb GB)!"
                    } else {
                        "الحالة: متصل بالكمبيوتر ويعمل في الخلفية"
                    }
                    val statsText = "اليوم: ${fmtBytes(todayBytes)}$limitLabel\nالشهر: ${fmtBytes(monthBytes)}"
                    val notifText = if (overLimit) {
                        "تخطّيت الحد اليومي! • اليوم: ${fmtBytes(todayBytes)}"
                    } else {
                        "اليوم: ${fmtBytes(todayBytes)}$limitLabel • الشهر: ${fmtBytes(monthBytes)}"
                    }
                    updateNotification(notifText)
                    broadcastStatus(statusText, statsText)
                } else {
                    val statusText = "الحالة: رد غير متوقع ($code)"
                    updateNotification(statusText)
                    broadcastStatus(statusText, "تعذر قراءة الاستهلاك")
                }
            } catch (e: Exception) {
                val err = "الحالة: تعذر الاتصال (${e.javaClass.simpleName})"
                val hint = "تأكد إنك على نفس الواي فاي وإن NetWatch شغال على الكمبيوتر"
                updateNotification("في انتظار اتصال الكمبيوتر...")
                broadcastStatus(err, hint)
            }
        }, 0, 10, TimeUnit.SECONDS)
    }

    private fun broadcastStatus(status: String, stats: String) {
        val i = Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS, status)
            putExtra(EXTRA_STATS, stats)
        }
        sendBroadcast(i)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "NetWatch Background Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار استمرار مراقبة استهلاك الإنترنت"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, NetWatchService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("NetWatch يعمل في الخلفية")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(openIntent)
            .addAction(0, "إيقاف", stopIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        isRunning = false
        task?.cancel(true)
        scheduler.shutdownNow()
        broadcastStatus("الحالة: متوقف", "اليوم: --\nالشهر: --")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
