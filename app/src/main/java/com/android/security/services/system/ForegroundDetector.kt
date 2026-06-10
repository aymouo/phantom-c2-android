package com.android.security.services.system

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context

class ForegroundDetector(private val context: Context) {
    companion object {
        private const val QUERY_WINDOW_MS = 10_000L
    }

    private val usageStatsManager: UsageStatsManager =
        context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
    private var lastKnownForeground = ""

    fun getCurrentForegroundPackage(): String {
        val detected = detectForeground()
        if (detected.isNotEmpty()) {
            lastKnownForeground = detected
        }
        return lastKnownForeground
    }

    private fun detectForeground(): String {
        try {
            val endTime = System.currentTimeMillis()
            val usageEvents = usageStatsManager.queryEvents(endTime - QUERY_WINDOW_MS, endTime)
            val event = UsageEvents.Event()
            var foregroundPackage = ""
            while (usageEvents.getNextEvent(event)) {
                if (event.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                    foregroundPackage = event.packageName ?: ""
                }
            }
            return foregroundPackage
        } catch (_: Exception) {
            return ""
        }
    }
}
