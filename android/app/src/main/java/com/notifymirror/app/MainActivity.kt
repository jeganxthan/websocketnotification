package com.notifymirror.app

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

/**
 * Minimal single-screen UI. Stores connection parameters in
 * SharedPreferences and lets the user toggle the WebSocket service on/off.
 * Also offers shortcuts to enable Notification Listener permission and
 * disable battery optimization.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var etHost: EditText
    private lateinit var etPort: EditText
    private lateinit var etSecret: EditText
    private lateinit var btnToggle: Button
    private lateinit var btnTest: Button
    private lateinit var tvStatus: TextView
    private lateinit var btnNotifPerm: Button
    private lateinit var btnBattery: Button
    private val statusHandler = Handler(Looper.getMainLooper())
    private val statusRefresh = object : Runnable {
        override fun run() {
            updateStatus()
            statusHandler.postDelayed(this, 1_000)
        }
    }

    companion object {
        private const val REQ_NOTIFICATIONS = 1001
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etHost      = findViewById(R.id.et_host)
        etPort      = findViewById(R.id.et_port)
        etSecret    = findViewById(R.id.et_secret)
        btnToggle   = findViewById(R.id.btn_toggle)
        btnTest     = findViewById(R.id.btn_test)
        tvStatus    = findViewById(R.id.tv_status)
        btnNotifPerm = findViewById(R.id.btn_notif_permission)
        btnBattery   = findViewById(R.id.btn_battery_opt)

        // Load saved values.
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        etHost.setText(prefs.getString("host", "192.168.1."))
        etPort.setText(prefs.getString("port", "8765"))
        etSecret.setText(prefs.getString("secret", ""))

        updateStatus()

        // --- Toggle connect / disconnect ---
        btnToggle.setOnClickListener {
            saveConfig()

            if (WebSocketForegroundService.running) {
                // Disconnect: stop the foreground service.
                stopService(Intent(this, WebSocketForegroundService::class.java))
                tvStatus.postDelayed({ updateStatus() }, 300)
            } else {
                // Connect: request notification permission first (needed for
                // the foreground-service notification on Android 13+).
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED
                    ) {
                        ActivityCompat.requestPermissions(
                            this,
                            arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                            REQ_NOTIFICATIONS
                        )
                        return@setOnClickListener
                    }
                }
                startWsService()
            }
        }

        btnTest.setOnClickListener {
            if (!WebSocketForegroundService.running) {
                Toast.makeText(this, "Connect to the laptop first", Toast.LENGTH_SHORT).show()
            } else {
                WebSocketForegroundService.sendTestNotification()
                Toast.makeText(this, "Test notification queued", Toast.LENGTH_SHORT).show()
            }
        }

        // --- Open Notification Listener settings ---
        btnNotifPerm.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        // --- Request battery optimization exemption ---
        btnBattery.setOnClickListener {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
        statusHandler.removeCallbacks(statusRefresh)
        statusHandler.post(statusRefresh)
    }

    override fun onPause() {
        statusHandler.removeCallbacks(statusRefresh)
        super.onPause()
    }

    /** Handle the permission result, then proceed to start the service. */
    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFICATIONS) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startWsService()
            } else {
                Toast.makeText(this, "Notification permission is required", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Actually kick off the foreground WebSocket service. */
    private fun startWsService() {
        val svcIntent = Intent(this, WebSocketForegroundService::class.java).apply {
            putExtra("host", etHost.text.toString().trim())
            putExtra("port", etPort.text.toString().trim())
            putExtra("secret", etSecret.text.toString().trim())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svcIntent)
        } else {
            startService(svcIntent)
        }
        // Give the service a moment to update its state, then refresh UI.
        tvStatus.postDelayed({ updateStatus() }, 800)
    }

    /** Reflect current service state in the status label. */
    private fun updateStatus() {
        val serviceRunning = WebSocketForegroundService.running
        val connected = WebSocketForegroundService.connected
        tvStatus.text = WebSocketForegroundService.connectionDetail
        tvStatus.setTextColor(
            ContextCompat.getColor(this,
                if (connected) android.R.color.holo_green_dark
                else if (serviceRunning) android.R.color.holo_orange_dark
                else android.R.color.holo_red_dark
            )
        )
        btnToggle.text = if (serviceRunning) "Disconnect" else "Connect"
        btnTest.isEnabled = serviceRunning
        // Dim inputs while connected so the user sees they're locked in.
        val alpha = if (serviceRunning) 0.5f else 1.0f
        etHost.alpha = alpha; etPort.alpha = alpha; etSecret.alpha = alpha
        etHost.isEnabled = !serviceRunning; etPort.isEnabled = !serviceRunning; etSecret.isEnabled = !serviceRunning
        updateFeatureActions()
    }

    /** Hide setup actions once the device has already granted the feature. */
    private fun updateFeatureActions() {
        btnNotifPerm.visibility = if (hasNotificationAccess()) View.GONE else View.VISIBLE
        btnBattery.visibility = if (isBatteryOptimizationDisabled()) View.GONE else View.VISIBLE
    }

    private fun hasNotificationAccess(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?: return false
        return enabled.split(":").any { entry ->
            ComponentName.unflattenFromString(entry)?.packageName == packageName
        }
    }

    private fun isBatteryOptimizationDisabled(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    /** Persist connection config for next launch. */
    private fun saveConfig() {
        getSharedPreferences("cfg", MODE_PRIVATE).edit().apply {
            putString("host", etHost.text.toString().trim())
            putString("port", etPort.text.toString().trim())
            putString("secret", etSecret.text.toString().trim())
            apply()
        }
    }
}
