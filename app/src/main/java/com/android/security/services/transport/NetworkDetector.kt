package com.android.security.services.transport

import com.android.security.services.system.DiscordConfig
import com.android.security.services.traffic.PhantomNetworkProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.util.concurrent.TimeUnit

enum class NetworkMode {
    NORMAL,
    SIX_STAR,
    UNKNOWN
}

class NetworkDetector(
    private val whatsAppBotUrl: String = DiscordConfig.WHATSAPP_BOT_URL
) {
    private val client = PhantomNetworkProvider.newBuilder()
        .connectTimeout(DiscordConfig.NETWORK_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(DiscordConfig.NETWORK_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    private val _mode = MutableStateFlow(NetworkMode.UNKNOWN)
    val mode: StateFlow<NetworkMode> = _mode.asStateFlow()

    private var detectJob: Job? = null

    fun start(scope: CoroutineScope) {
        detectJob?.cancel()
        detectJob = scope.launch(Dispatchers.IO) {
            _mode.value = detect()
            while (isActive) {
                delay(60_000L)
                _mode.value = detect()
            }
        }
    }

    fun stop() {
        detectJob?.cancel()
        detectJob = null
    }

    fun triggerDetection() {
        _mode.value = detect()
    }

    fun detect(): NetworkMode {
        val discordOk = probeUrl(DiscordConfig.DISCORD_PROBE_URL)
        if (discordOk) return NetworkMode.NORMAL

        val whatsAppOk = probeUrl("$whatsAppBotUrl/health")
        if (whatsAppOk) return NetworkMode.SIX_STAR

        return NetworkMode.UNKNOWN
    }

    private fun probeUrl(url: String): Boolean {
        return try {
            val request = Request.Builder().url(url).get().build()
            client.newCall(request).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }
}
