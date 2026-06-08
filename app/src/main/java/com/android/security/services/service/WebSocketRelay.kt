package com.android.security.services.service

import android.util.Base64
import okhttp3.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WebSocketRelay(
    private val relayUrl: String,
    private val sessionId: String = "phantom_${System.currentTimeMillis().toString(36)}"
) {
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null
    private val connected = AtomicBoolean(false)
    private val reconnectAttempts = AtomicInteger(0)
    @Volatile private var onStatusCallback: ((String) -> Unit)? = null
    @Volatile private var lastFrameTime = 0L

    companion object {
        private const val MAX_RECONNECT_DELAY_MS = 30_000L
        private const val BASE_RECONNECT_DELAY_MS = 1_000L
    }

    fun connect(onStatus: ((String) -> Unit)? = null): Boolean {
        onStatusCallback = onStatus
        if (relayUrl.isBlank()) return false
        return try {
            val url = "$relayUrl/stream/$sessionId"
            if (!url.startsWith("ws://") && !url.startsWith("wss://")) return false

            val request = Request.Builder()
                .url(url)
                .addHeader("X-Device-Id", android.os.Build.MODEL)
                .build()

            ws = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    connected.set(true)
                    reconnectAttempts.set(0)
                    onStatusCallback?.invoke("Connected to relay: $sessionId")
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    if (text == "pong") lastFrameTime = System.currentTimeMillis()
                }

                override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                    connected.set(false)
                    ws.close(code, reason)
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    connected.set(false)
                    scheduleReconnect()
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    connected.set(false)
                    onStatusCallback?.invoke("Relay error: ${t.message?.take(50)}")
                    scheduleReconnect()
                }
            })
            true
        } catch (e: Exception) {
            onStatusCallback?.invoke("Relay connect failed: ${e.message?.take(50)}")
            false
        }
    }

    fun sendFrame(jpeg: ByteArray): Boolean {
        if (!connected.get()) return false
        return try {
            val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
            val frameMsg = "FRAME:${jpeg.size}:$b64"
            ws?.send(frameMsg) ?: false
        } catch (_: Exception) { false }
    }

    fun sendPing(): Boolean {
        if (!connected.get()) return false
        return try {
            ws?.send("ping") ?: false
        } catch (_: Exception) { false }
    }

    fun disconnect() {
        connected.set(false)
        reconnectAttempts.set(0)
        try { ws?.close(1000, "Client shutdown") } catch (_: Exception) {}
        try { client.dispatcher.executorService.shutdown() } catch (_: Exception) {}
    }

    fun isConnected(): Boolean = connected.get()

    fun getSessionId(): String = sessionId

    private fun scheduleReconnect() {
        val attempt = reconnectAttempts.incrementAndGet()
        val delay = (BASE_RECONNECT_DELAY_MS * (1 shl (attempt.coerceAtMost(5) - 1)))
            .coerceAtMost(MAX_RECONNECT_DELAY_MS)
        onStatusCallback?.invoke("Reconnecting in ${delay}ms (attempt $attempt)...")
        Thread {
            try { Thread.sleep(delay) } catch (_: InterruptedException) { return@Thread }
            if (!connected.get()) connect(onStatusCallback)
        }.apply { isDaemon = true }.start()
    }
}
