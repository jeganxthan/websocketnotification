package com.notifymirror.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

/**
 * Application class — creates the low-priority notification channel used by
 * the foreground service so it stays alive with a persistent status bar entry.
 */
class NotifyMirrorApp : Application() {

    companion object {
        const val CHANNEL_ID = "notifymirror_ws"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Notification sync",
            NotificationManager.IMPORTANCE_LOW   // no sound, just a status icon
        ).apply {
            description = "Keeps the WebSocket connection to your laptop alive"
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }
}
