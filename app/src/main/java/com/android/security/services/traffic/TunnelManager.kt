package com.android.security.services.traffic

import android.util.Log
import okhttp3.*
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.pow
import kotlin.concurrent.thread

class TunnelManager(
    private val tunnelUrl: String,
    private val listener: Listener
) {
    interface Listener {
        fun onConnected()
        fun onDisconnected(cause: String?)
        fun onMessage(text: String)
        fun onError(e: Exception)
    }

    private val TAG = "TunnelManager"
    private val rng = SecureRandom()

    @Volatile private var attempt = 0
    @Volatile private var active = false
    @Volatile private var closing = false
    @Volatile private var consecutiveFailures = 0

    @Volatile private var webSocket: WebSocket? = null
    private var reconnectThread: Thread? = null

    private val sslContext: SSLContext = SSLContext.getInstance("TLS")
    private val trustAllCerts = arrayOf<TrustManager>(object : X509TrustManager {
        override fun checkClientTrusted(certs: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(certs: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
    })

    private val httpClient: OkHttpClient by lazy {
        sslContext.init(null, trustAllCerts, SecureRandom())
        OkHttpClient.Builder()
            .connectionSpecs(listOf(
                ConnectionSpec.Builder(ConnectionSpec.RESTRICTED_TLS)
                    .cipherSuites(
                        CipherSuite.TLS_AES_128_GCM_SHA256,
                        CipherSuite.TLS_AES_256_GCM_SHA384,
                        CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
                        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
                        CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
                        CipherSuite.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256,
                        CipherSuite.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256,
                        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
                        CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
                        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA,
                        CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA,
                        CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA,
                        CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA,
                        CipherSuite.TLS_RSA_WITH_AES_128_GCM_SHA256,
                        CipherSuite.TLS_RSA_WITH_AES_256_GCM_SHA384,
                        CipherSuite.TLS_RSA_WITH_AES_128_CBC_SHA,
                        CipherSuite.TLS_RSA_WITH_AES_256_CBC_SHA
                    )
                    .tlsVersions(TlsVersion.TLS_1_2, TlsVersion.TLS_1_3)
                    .build(),
                ConnectionSpec.CLEARTEXT
            ))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .sslSocketFactory(sslContext.socketFactory, trustAllCerts[0] as X509TrustManager)
            .retryOnConnectionFailure(true)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()
    }

    fun connect() {
        if (active) return
        closing = false
        active = true
        attempt = 0
        thread(name = "tunnel-connect") { connectLoop() }
    }

    fun disconnect() {
        closing = true
        active = false
        webSocket?.close(1000, "client shutdown")
        webSocket = null
    }

    fun send(text: String): Boolean {
        val frame = buildFrame(text)
        val ws = webSocket ?: return false
        return ws.send(java.util.Base64.getEncoder().encodeToString(frame))
    }

    fun isConnected(): Boolean {
        val ws = webSocket
        return ws != null && active && !closing
    }

    fun getAttemptCount(): Int = attempt

    private fun connectLoop() {
        while (active && !closing) {
            attempt++
            val delay = backoffDelay(attempt)
            Log.i(TAG, "Connect attempt #$attempt in ${delay}ms to $tunnelUrl")
            try {
                Thread.sleep(delay)
            } catch (_: InterruptedException) { break }

            if (closing || !active) break

            try {
                val request = Request.Builder()
                    .url(tunnelUrl)
                    .header("Upgrade", "websocket")
                    .header("Connection", "Upgrade")
                    .header("Sec-WebSocket-Version", "13")
                    .header("Sec-WebSocket-Key", randomKey())
                    .header("User-Agent", randomUserAgent())
                    .header("X-Android-Package", randomGooglePackage())
                    .build()

                val wsRef = httpClient.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(ws: WebSocket, response: Response) {
                        Log.i(TAG, "Tunnel connected to $tunnelUrl")
                        consecutiveFailures = 0
                        attempt = 0
                        this@TunnelManager.webSocket = ws
                        listener.onConnected()
                    }

                    override fun onMessage(ws: WebSocket, text: String) {
                        val decoded = try { java.util.Base64.getDecoder().decode(text) } catch (_: Exception) { text.toByteArray(Charsets.UTF_8) }
                        val payload = extractFrame(decoded)
                        if (payload != null) listener.onMessage(payload)
                    }

                    override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                        Log.w(TAG, "Tunnel closing: $code $reason")
                    }

                    override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                        Log.w(TAG, "Tunnel closed: $code $reason")
                        webSocket = null
                        listener.onDisconnected("closed: $code $reason")
                        if (!closing && active) {
                            triggerReconnect("peer closed")
                        }
                    }

                    override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                        Log.e(TAG, "Tunnel failure: ${t.message}")
                        webSocket = null
                        consecutiveFailures++
                        listener.onError(t as? Exception ?: Exception(t))
                        listener.onDisconnected(t.message)
                        if (!closing && active) {
                            triggerReconnect(t.message)
                        }
                    }
                })
                webSocket = wsRef
            } catch (e: Exception) {
                Log.e(TAG, "Connect exception: ${e.message}")
                consecutiveFailures++
                webSocket = null
                listener.onError(e)
                if (!closing && active) {
                    triggerReconnect(e.message)
                }
            }
        }
    }

    private fun triggerReconnect(cause: String?) {
        if (closing || !active) return
        Log.i(TAG, "Scheduling reconnect (cause=$cause attempt=$attempt)")
        thread(name = "tunnel-reconnect") {
            val delay = backoffDelay(attempt)
            try { Thread.sleep(delay) } catch (_: InterruptedException) { return@thread }
            if (!closing && active) connectLoop()
        }
    }

    private fun backoffDelay(attempt: Int): Long {
        val baseSeconds = 2.0.pow(attempt.toDouble())
        val jitter = 1.0 + (rng.nextDouble() - 0.5) * 0.4
        return (baseSeconds * jitter * 1000).toLong().coerceIn(1_000, 300_000)
    }

    private fun buildFrame(payload: String): ByteArray {
        val envelope = org.json.JSONObject().apply {
            put("payload", gzipBase64(payload))
            put("ts", System.currentTimeMillis())
            put("v", "2")
            put("app", randomGooglePackage())
        }
        return envelope.toString().toByteArray(Charsets.UTF_8)
    }

    private fun extractFrame(raw: ByteArray): String? {
        return try {
            val json = org.json.JSONObject(String(raw, Charsets.UTF_8))
            val b64 = json.optString("payload", "")
            if (b64.isEmpty()) return null
            val compressed = java.util.Base64.getDecoder().decode(b64)
            val reader = java.io.BufferedReader(
                java.io.InputStreamReader(
                    GZIPInputStream(object : java.io.InputStream() {
                        private var pos = 0
                        override fun read(): Int =
                            if (pos < compressed.size) compressed[pos++].toInt() and 0xFF else -1
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos >= compressed.size) return -1
                            val n = minOf(len, compressed.size - pos)
                            compressed.copyInto(b, off, pos, pos + n)
                            pos += n
                            return n
                        }
                    }), Charsets.UTF_8
                )
            )
            reader.readText()
        } catch (_: Exception) {
            String(raw, Charsets.UTF_8)
        }
    }

    private fun gzipBase64(text: String): String {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return java.util.Base64.getEncoder().encodeToString(baos.toByteArray())
    }

    private fun randomKey(): String {
        val key = ByteArray(16)
        rng.nextBytes(key)
        return java.util.Base64.getEncoder().encodeToString(key)
    }

    private fun randomUserAgent(): String {
        val models = listOf("SM-S918B", "SM-G998B", "Pixel 7", "Pixel 8 Pro", "SM-A546B", "M2012K11AG")
        val androidVersions = listOf("14", "13", "12", "11")
        val apiLevels = listOf("34", "33", "31", "30")
        val idx = rng.nextInt(models.size)
        return "Android-Finsky/${rng.nextInt(30, 42)}.${rng.nextInt(1, 9)}.${
            rng.nextInt(100, 999)
        } (api=${apiLevels[idx % apiLevels.size]}, ${models[idx]}, google) (${
            rng.nextInt(1000000000, 1999999999)
        })"
    }

    private fun randomGooglePackage(): String {
        val pkgs = listOf(
            "com.android.vending", "com.google.android.gms",
            "com.google.android.gsf", "com.google.android.play.games",
            "com.google.android.apps.maps", "com.google.android.youtube",
            "com.google.android.apps.photos", "com.google.android.apps.docs"
        )
        return pkgs[rng.nextInt(pkgs.size)]
    }
}
