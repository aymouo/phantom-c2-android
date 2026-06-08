package com.android.security.services.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.PowerManager
import java.util.concurrent.atomic.AtomicBoolean

object SilentAudioKeepAlive {
    private const val SAMPLE_RATE = 8000
    private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_MONO
    private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_8BIT
    private const val BUFFER_SIZE = 4096

    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var playbackThread: Thread? = null
    @Volatile private var wakeLock: PowerManager.WakeLock? = null
    private val isPlaying = AtomicBoolean(false)

    fun start(context: Context) {
        if (isPlaying.getAndSet(true)) return

        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "System:Worker")
            wakeLock?.acquire(24 * 60 * 60 * 1000L)
        } catch (_: Exception) {}

        playbackThread = Thread {
            try {
                val minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
                val bufferSize = minBufferSize.coerceAtLeast(BUFFER_SIZE)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    audioTrack = AudioTrack.Builder()
                        .setAudioAttributes(AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                        .setAudioFormat(AudioFormat.Builder()
                            .setEncoding(AUDIO_FORMAT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(CHANNEL_CONFIG)
                            .build())
                        .setBufferSizeInBytes(bufferSize)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                } else {
                    @Suppress("DEPRECATION")
                    audioTrack = AudioTrack(
                        AudioManager.STREAM_ALARM,
                        SAMPLE_RATE,
                        CHANNEL_CONFIG,
                        AUDIO_FORMAT,
                        bufferSize,
                        AudioTrack.MODE_STREAM
                    )
                }

                audioTrack?.play()

                // Generate silent PCM data (all zeros = silence)
                val buffer = ByteArray(bufferSize)

                while (isPlaying.get()) {
                    try {
                        val written = audioTrack?.write(buffer, 0, buffer.size) ?: 0
                        if (written < 0) break
                        Thread.sleep(50)
                    } catch (_: Exception) { break }
                }
            } catch (_: Exception) {}
        }.apply {
            name = "BackgroundWorker"
            isDaemon = true
            start()
        }
    }

    fun stop() {
        isPlaying.set(false)
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (_: Exception) {}
        audioTrack = null
        try { wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        playbackThread?.interrupt()
        playbackThread = null
    }

    fun isActive(): Boolean = isPlaying.get()
}
