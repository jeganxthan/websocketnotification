package com.notifymirror.app

import android.app.Notification
import android.content.Intent
import android.os.IBinder
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import org.json.JSONObject

/**
 * Listens to every notification posted on the device.
 * When a new notification appears (and it didn't come from us), it packages
 * the title / text / package name into a JSON string and hands it off to
 * [WebSocketForegroundService.sendNotification] for delivery over the wire.
 *
 * To extend for call/SMS-specific formatting later, inspect [sbn.notification.category]
 * or match on [sbn.packageName] for known dialer/SMS apps and build a richer
 * JSON payload before sending.
 */
class NotificationForwarderService : NotificationListenerService() {

    companion object {
        private const val TAG = "NotifForwarder"
        private const val OUR_PKG = "com.notifymirror.app"
    }

    // ---- lifecycle callbacks ------------------------------------------------

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.d(TAG, "NotificationListener connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.d(TAG, "NotificationListener disconnected")
    }

    // ---- per-notification callback ------------------------------------------

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        // Skip our own foreground-service notification to avoid echo loops.
        if (sbn.packageName == OUR_PKG) return

        // Ignore grouped / summary notifications (they carry no real content).
        if (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val extras = sbn.notification?.extras ?: return
        val title  = extras.getCharSequence("android.title")?.toString() ?: ""
        val text   = extras.getCharSequence("android.text")?.toString() ?: ""
        val pkg    = sbn.packageName

        // Don't forward empty notifications.
        if (title.isBlank() && text.isBlank()) return

        // Build minimal JSON payload — keep it tiny to save radio time.
        val json = JSONObject().apply {
            put("title", title)
            put("text", text)
            put("app", pkg)   // lets the Go server attribute the source
        }.toString()

        Log.d(TAG, "Forwarding: [$pkg] $title — $text")
        WebSocketForegroundService.sendNotification(json)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        // Not forwarding dismissals — the Go server only cares about arrivals.
    }

    // Unused but required by the abstract class.
    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)
}
