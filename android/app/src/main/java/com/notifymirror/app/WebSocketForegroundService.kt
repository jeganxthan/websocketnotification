package com.notifymirror.app

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground service that maintains a single WebSocket connection to the
 * Go notification-mirror server.
 *
 * Key behaviours:
 *  - Authenticates with the shared secret as the very first frame.
 *  - Reconnects with exponential back-off on failure (1 s -> 2 s -> 4 s -> ... -> 30 s cap).
 *  - Instantly reconnects when a network-change callback fires.
 *  - Exposes a static [sendNotification] method so the [NotificationForwarderService]
 *    can hand off JSON payloads without holding a reference to this service.
 */
class WebSocketForegroundService : Service() {

    companion object {
        private const val TAG = "WSForegroundSvc"
        private const val NOTIF_ID = 1

        /** Static reference so the NotificationListener can push data without binding. */
        private val instance = AtomicReference<WebSocketForegroundService?>(null)
        fun sendNotification(json: String) {
            instance.get()?.enqueue(json)
        }

        /** True only after the server has acknowledged the shared secret. */
        @Volatile
        var running = false
            private set

        @Volatile
        var connected = false
            private set

        /** Human-readable connection diagnostic for the settings screen. */
        @Volatile
        var connectionDetail = "Disconnected"
            private set

        fun sendTestNotification() {
            val json = JSONObject().apply {
                put("title", "NotifyMirror test")
                put("text", "Test sent from your phone at " +
                    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date()))
                put("app", "com.notifymirror.app")
            }.toString()
            instance.get()?.enqueue(json)
        }
    }

    // --- OkHttp client (shared, low resource usage) ---
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null
    private var host: String = ""
    private var port: String = "8765"
    private var secret: String = ""
    @Volatile private var authenticated = false
    private val pendingMessages = ArrayDeque<String>()
    private val maxPendingMessages = 100
    private val queueLock = Any()

    // Back-off state — resets on successful connect.
    private var backoffMs = 1000L
    private val maxBackoffMs = 30_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var reconnectScheduled = false
    private val reconnectRunnable = Runnable {
        reconnectScheduled = false
        connectNow()
    }

    // --- NetworkCallback: triggers reconnect on network availability ---
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    // -------------------------------------------------------------------------
    // Service lifecycle
    // -------------------------------------------------------------------------

    override fun onCreate() {
        super.onCreate()
        instance.set(this)
        running = false
        registerNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A START_STICKY restart supplies a null intent, so reload the saved
        // configuration instead of attempting to reconnect with empty fields.
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        host = intent?.getStringExtra("host") ?: prefs.getString("host", host).orEmpty()
        port = intent?.getStringExtra("port") ?: prefs.getString("port", port).orEmpty()
        secret = intent?.getStringExtra("secret") ?: prefs.getString("secret", secret).orEmpty()

        // Promote to foreground immediately (required within ~5 s on modern Android).
        try {
            startForeground(NOTIF_ID, buildNotification())
        } catch (e: Exception) {
            // On Android 14+ if the foreground service type is restricted,
            // the notification may fail.  Log and try to continue without
            // foreground — the WS connection still works.
            Log.e(TAG, "startForeground failed: ${e.message}")
        }

        running = true
        connectionDetail = "Connecting to $host:$port…"
        requestReconnect(immediate = true)
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        authenticated = false
        connected = false
        connectionDetail = "Disconnected"
        ws?.close(1000, "service stopped")
        ws = null
        unregisterNetworkCallback()
        instance.set(null)
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
        Log.d(TAG, "Service destroyed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // -------------------------------------------------------------------------
    // Network callback registration
    // -------------------------------------------------------------------------

    private fun registerNetworkCallback() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // Android reports availability for more than one network
                // (Wi-Fi, mobile data, VPN). Do not disrupt a good socket.
                if (running && !connected) {
                    Log.d(TAG, "Network available — retrying disconnected socket")
                    requestReconnect(immediate = true)
                }
            }
        }

        try {
            cm.registerNetworkCallback(request, networkCallback!!)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        if (networkCallback != null) {
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                cm.unregisterNetworkCallback(networkCallback!!)
            } catch (_: Exception) {}
            networkCallback = null
        }
    }

    // -------------------------------------------------------------------------
    // WebSocket helpers
    // -------------------------------------------------------------------------

    /** Build the OkHttp request pointing at the Go server. */
    private fun buildRequest(): Request {
        val url = "ws://$host:$port/ws"
        Log.d(TAG, "Connecting to $url")
        return Request.Builder().url(url).build()
    }

    /** Queue one reconnect at a time; prevents callback/retry reconnect storms. */
    private fun requestReconnect(immediate: Boolean = false) {
        if (!running || reconnectScheduled) return
        reconnectScheduled = true
        mainHandler.postDelayed(reconnectRunnable, if (immediate) 0L else backoffMs)
    }

    /** Open a fresh socket. This runs only on the main thread. */
    private fun connectNow() {
        if (!running) return
        if (host.isBlank() || port.isBlank() || secret.isBlank()) {
            connectionDetail = "Missing server IP, port, or secret"
            return
        }
        // Clear the reference before cancellation so callbacks from the old
        // socket are recognised as stale and cannot schedule another retry.
        val oldSocket = ws
        ws = null
        oldSocket?.cancel()
        authenticated = false
        connected = false
        connectionDetail = "Connecting to $host:$port…"

        try {
            ws = client.newWebSocket(buildRequest(), object : WebSocketListener() {

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (webSocket !== ws) return
                    Log.d(TAG, "WebSocket open — sending auth token")
                    connectionDetail = "Connected to server; verifying secret…"
                    if (!webSocket.send(secret)) {
                        connectionDetail = "Could not send authentication token"
                        return
                    }
                    mainHandler.postDelayed({
                        if (webSocket === ws && !authenticated) {
                            connected = false
                            connectionDetail = "Server did not confirm the secret. Restart the laptop server."
                            Log.w(TAG, connectionDetail)
                            webSocket.cancel()
                        }
                    }, 12_000)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (webSocket !== ws) return
                    val event = try {
                        JSONObject(text).optString("event")
                    } catch (_: Exception) {
                        ""
                    }
                    if (event == "authenticated") {
                        authenticated = true
                        connected = true
                        connectionDetail = "Connected and authenticated"
                        backoffMs = 1000L
                        Log.i(TAG, "WebSocket authenticated")
                        flushPending(webSocket)
                    } else {
                        Log.d(TAG, "Server message: $text")
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (webSocket !== ws) return
                    authenticated = false
                    connected = false
                    connectionDetail = "Connection closed ($code): $reason"
                    Log.d(TAG, "WebSocket closed ($code): $reason")
                    scheduleReconnect()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (webSocket !== ws) return
                    authenticated = false
                    connected = false
                    connectionDetail = "Connection failed: ${t.message ?: "unknown error"}"
                    Log.e(TAG, connectionDetail)
                    scheduleReconnect()
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "connect() exception: ${e.message}")
            scheduleReconnect()
        }
    }

    /** Exponential back-off reconnect — called on failure/close. */
    private fun scheduleReconnect() {
        if (!running) return
        if (!connectionDetail.startsWith("Connection failed") &&
            !connectionDetail.startsWith("Connection closed") &&
            !connectionDetail.startsWith("Server did not")) {
            connectionDetail = "Retrying in ${backoffMs / 1000}s…"
        }
        Log.d(TAG, "Reconnecting in ${backoffMs}ms")
        requestReconnect()
        backoffMs = (backoffMs * 2).coerceAtMost(maxBackoffMs)
    }

    /** Keep events while authentication/reconnection is in progress. */
    private fun enqueue(json: String) {
        synchronized(queueLock) {
            if (pendingMessages.size == maxPendingMessages) {
                pendingMessages.removeFirst()
                Log.w(TAG, "Notification queue full; dropped oldest event")
            }
            pendingMessages.addLast(json)
        }
        val socket = ws
        if (authenticated && socket != null) flushPending(socket)
    }

    /** Deliver queued notifications only after the server accepts the token. */
    private fun flushPending(socket: WebSocket) {
        if (!authenticated || socket !== ws) return
        synchronized(queueLock) {
            while (pendingMessages.isNotEmpty() && authenticated && socket === ws) {
                val message = pendingMessages.first()
                if (!socket.send(message)) {
                    Log.w(TAG, "WebSocket rejected notification; retaining it for reconnect")
                    return
                }
                pendingMessages.removeFirst()
            }
        }
    }

    /** Build the persistent low-priority foreground notification. */
    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, NotifyMirrorApp.CHANNEL_ID)
            .setContentTitle("NotifyMirror")
            .setContentText("Notification sync active")
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}
