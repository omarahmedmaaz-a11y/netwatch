package com.netwatch.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var etPcIp: EditText
    private lateinit var etPort: EditText
    private lateinit var etDeviceName: EditText
    private lateinit var btnToggle: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvStats: TextView

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val st = intent?.getStringExtra(NetWatchService.EXTRA_STATUS)
            val stats = intent?.getStringExtra(NetWatchService.EXTRA_STATS)
            if (st != null) tvStatus.text = st
            if (stats != null) tvStats.text = stats
            updateButtonText()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etPcIp = findViewById(R.id.etPcIp)
        etPort = findViewById(R.id.etPort)
        etDeviceName = findViewById(R.id.etDeviceName)
        btnToggle = findViewById(R.id.btnToggle)
        tvStatus = findViewById(R.id.tvStatus)
        tvStats = findViewById(R.id.tvStats)

        val prefs = getSharedPreferences("netwatch_prefs", Context.MODE_PRIVATE)
        if (!prefs.contains("device_id")) {
            prefs.edit().putString("device_id", "android-${UUID.randomUUID().toString().take(8)}").apply()
        }
        etPcIp.setText(prefs.getString("pc_ip", "192.168.100.124"))
        etPort.setText(prefs.getString("port", "5000"))
        etDeviceName.setText(prefs.getString("device_name", Build.MODEL ?: "موبايل أندرويد"))

        btnToggle.setOnClickListener {
            if (NetWatchService.isRunning) {
                stopService(Intent(this, NetWatchService::class.java))
                tvStatus.text = "الحالة: متوقف"
                btnToggle.text = "تشغيل المراقبة"
            } else {
                startMonitoringService()
            }
        }

        requestBatteryExemption()

        // Auto-start monitoring immediately when the app opens
        if (!NetWatchService.isRunning) {
            startMonitoringService()
        } else {
            updateButtonText()
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startMonitoringService() {
        val ip = etPcIp.text.toString().trim()
        val port = etPort.text.toString().trim().ifEmpty { "5000" }
        val name = etDeviceName.text.toString().trim().ifEmpty { Build.MODEL ?: "موبايل أندرويد" }

        if (ip.isEmpty()) {
            tvStatus.text = "الحالة: اكتب رقم IP الكمبيوتر الأول"
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        getSharedPreferences("netwatch_prefs", Context.MODE_PRIVATE).edit()
            .putString("pc_ip", ip)
            .putString("port", port)
            .putString("device_name", name)
            .apply()

        ContextCompat.startForegroundService(this, Intent(this, NetWatchService::class.java))
        btnToggle.text = "إيقاف المراقبة"
        tvStatus.text = "الحالة: جاري التشغيل في الخلفية..."
    }

    private fun updateButtonText() {
        btnToggle.text = if (NetWatchService.isRunning) "إيقاف المراقبة" else "تشغيل المراقبة"
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            statusReceiver,
            IntentFilter(NetWatchService.ACTION_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        updateButtonText()
    }

    override fun onStop() {
        unregisterReceiver(statusReceiver)
        super.onStop()
    }
}
