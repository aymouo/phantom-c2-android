package com.android.security.services.opsec

import android.content.Context
import android.os.SystemClock
import java.lang.ref.WeakReference
import kotlin.random.Random

object DelayedActivation {
    private const val PREFS_NAME = "delayed_activation"
    private const val KEY_ACTIVATED = "activated"
    private const val KEY_ACTIVATION_TIME = "activation_time"
    private const val KEY_DELAY_CHOSEN = "delay_chosen"

    @Volatile private var isDelayed = false
    @Volatile private var activationTime = 0L
    private var ctxRef: WeakReference<Context>? = null

    fun init(ctx: Context) {
        ctxRef = WeakReference(ctx.applicationContext)
    }

    fun shouldDelay(): Boolean {
        val context = ctxRef?.get() ?: return false
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ACTIVATED, false)) return false

        if (!prefs.contains(KEY_DELAY_CHOSEN)) {
            val delayMs = chooseRandomDelay()
            prefs.edit()
                .putLong(KEY_DELAY_CHOSEN, delayMs)
                .putLong(KEY_ACTIVATION_TIME, SystemClock.elapsedRealtime() + delayMs)
                .apply()
        }

        activationTime = prefs.getLong(KEY_ACTIVATION_TIME, 0L)
        val remaining = activationTime - SystemClock.elapsedRealtime()

        if (remaining <= 0) {
            prefs.edit().putBoolean(KEY_ACTIVATED, true).apply()
            isDelayed = false
            return false
        }

        isDelayed = true
        return true
    }

    fun getRemainingDelayMs(): Long {
        if (!isDelayed) return 0L
        return (activationTime - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    }

    fun getRemainingDelayHuman(): String {
        val ms = getRemainingDelayMs()
        if (ms <= 0) return "0s"
        val hours = ms / 3600000
        val minutes = (ms % 3600000) / 60000
        val seconds = (ms % 60000) / 1000
        return when {
            hours > 0 -> "${hours}h ${minutes}m ${seconds}s"
            minutes > 0 -> "${minutes}m ${seconds}s"
            else -> "${seconds}s"
        }
    }

    fun reset(ctx: Context) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
        isDelayed = false
    }

    fun forceActivate(ctx: Context) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ACTIVATED, true).apply()
        isDelayed = false
    }

    fun isActivated(): Boolean = !isDelayed
    fun isInDelay(): Boolean = isDelayed

    private fun chooseRandomDelay(): Long {
        val minDelay = 5 * 60 * 1000L
        val maxDelay = 10 * 60 * 1000L
        return Random.nextLong(minDelay, maxDelay)
    }
}
