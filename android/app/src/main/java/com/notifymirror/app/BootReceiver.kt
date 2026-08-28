package com.notifymirror.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Starts the WebSocket foreground service on device boot so the user doesn't
 * have to re-open the app after every restart. The service only actually
 * connects if valid config exists in SharedPreferences.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val host   = prefs.getString("host", "") ?: ""
        val port   = prefs.getString("port", "8765") ?: "8765"
        val secret = prefs.getString("secret", "") ?: ""

        if (host.isBlank() || secret.isBlank()) {
            Log.d("BootReceiver", "No config saved — skipping auto-start")
            return
        }

        Log.d("BootReceiver", "Auto-starting WebSocket service")
        val svcIntent = Intent(ctx, WebSocketForegroundService::class.java).apply {
            putExtra("host", host)
            putExtra("port", port)
            putExtra("secret", secret)
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            ctx.startForegroundService(svcIntent)
        } else {
            ctx.startService(svcIntent)
        }
    }
}
