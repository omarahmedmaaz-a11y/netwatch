package com.netwatch.agent

import android.content.Context
import android.content.Intent
import android.net.TrafficStats
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var task: ScheduledFuture<*>? = null

    private lateinit var etPcIp: EditText
    private lateinit var etPort: EditText
    private lateinit var etDeviceName: EditText
    private lateinit var btnToggle: Button
    private lateinit var btnOpenDashboard: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvStats: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etPcIp = findViewById(R.id.etPcIp)
        etPort = findViewById(R.id.etPort)
        etDeviceName = findViewById(R.id.etDeviceName)
        btnToggle = findViewById(R.id.btnToggle)
        btnOpenDashboard = findViewById(R.id.btnOpenDashboard)
        tvStatus = findViewById(R.id.tvStatus)
        tvStats = findViewById(R.id.tvStats)

        val prefs = getSharedPreferences("netwatch_prefs", Context.MODE_PRIVATE)
        etPcIp.setText(prefs.getString("pc_ip", "192.168.100.124"))
        etPort.setText(prefs.getString("port", "5000"))
        etDeviceName.setText(prefs.getString("device_name", Build.MODEL ?: "موبايل أندرويد"))

        btnOpenDashboard.setOnClickListener {
            val ip = etPcIp.text.toString().trim()
            val port = etPort.text.toString().trim().ifEmpty { "5000" }
            if (ip.isNotEmpty()) {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("http://$ip:$port"))
                startActivity(intent)
            }
        }

        btnToggle.setOnClickListener {
            if (task != null) {
                stopMonitoring()
            } else {
                startMonitoring()
            }
        }
    }

    private fun startMonitoring() {
        val ip = etPcIp.text.toString().trim()
        val port = etPort.text.toString().trim().ifEmpty { "5000" }
        val name = etDeviceName.text.toString().trim().ifEmpty { Build.MODEL ?: "موبايل أندرويد" }

        if (ip.isEmpty()) {
            tvStatus.text = "الحالة: اكتب رقم IP الكمبيوتر الأول"
            return
        }

        getSharedPreferences("netwatch_prefs", Context.MODE_PRIVATE).edit()
            .putString("pc_ip", ip)
            .putString("port", port)
            .putString("device_name", name)
            .apply()

        val safeModel = (Build.MODEL ?: "phone").lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-")
        val deviceId = "android-$safeModel"
        val endpoint = "http://$ip:$port/api/report"

        btnToggle.text = "إيقاف المراقبة"
        tvStatus.text = "الحالة: جاري الاتصال بالكمبيوتر..."

        task = scheduler.scheduleAtFixedRate({
            val rx = TrafficStats.getTotalRxBytes().let { if (it == TrafficStats.UNSUPPORTED.toLong() || it < 0) 0L else it }
            val tx = TrafficStats.getTotalTxBytes().let { if (it == TrafficStats.UNSUPPORTED.toLong() || it < 0) 0L else it }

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
                }

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(body.toString())
                }

                val code = conn.responseCode
                conn.disconnect()

                val rxMb = rx / (1024.0 * 1024.0)
                val txMb = tx / (1024.0 * 1024.0)

                runOnUiThread {
                    if (code in 200..299) {
                        tvStatus.text = "الحالة: متصل بالكمبيوتر ويرسل البيانات"
                    } else {
                        tvStatus.text = "الحالة: رد غير متوقع من السيرفر ($code)"
                    }
                    tvStats.text = String.format(
                        Locale.US,
                        "عداد التحميل: %.2f MB  |  عداد الرفع: %.2f MB",
                        rxMb, txMb
                    )
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tvStatus.text = "الحالة: تعذر الاتصال (${e.javaClass.simpleName})"
                    tvStats.text = "تأكد إن الموبايل والكمبيوتر على نفس الواي فاي وإن NetWatch شغال"
                }
            }
        }, 0, 5, TimeUnit.SECONDS)
    }

    private fun stopMonitoring() {
        task?.cancel(true)
        task = null
        btnToggle.text = "تشغيل المراقبة"
        tvStatus.text = "الحالة: متوقف"
    }

    override fun onDestroy() {
        stopMonitoring()
        scheduler.shutdownNow()
        super.onDestroy()
    }
}
