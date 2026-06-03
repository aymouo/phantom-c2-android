package com.android.security.services.service

import android.app.NotificationManager
import android.os.Build
import androidx.core.app.NotificationCompat

internal object NotificationHelper {

    const val NOTIF_ID = 1337
    const val CHANNEL = "phantom"
    const val CHANNEL_HIGH = "phantom_critical"

    private val notifTitles = listOf(
        "Battery optimization active",
        "System update in progress",
        "Network sync active",
        "Security check complete",
        "Google Play services",
        "System UI ready",
        "Background data sync",
        "Device maintenance"
    )
    private var titleIndex = 0

    fun createChannels(ctx: android.content.Context) {
        try {
            val nm = ctx.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as NotificationManager
            val chan = android.app.NotificationChannel(CHANNEL, "Background Service", android.app.NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                setShowBadge(false)
                enableVibration(false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setAllowBubbles(false)
            }
            nm.createNotificationChannel(chan)

            // Second channel for critical / system alerts (never silent)
            val chanHigh = android.app.NotificationChannel(CHANNEL_HIGH, "Security Alerts", android.app.NotificationManager.IMPORTANCE_HIGH).apply {
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            nm.createNotificationChannel(chanHigh)
        } catch (_: Exception) {}
    }

    fun buildNotif(ctx: android.content.Context, text: String) = NotificationCompat.Builder(ctx, CHANNEL)
        .setContentTitle(notifTitles[titleIndex % notifTitles.size].also { titleIndex++ })
        .setContentText(text)
        .setSmallIcon(android.R.drawable.ic_menu_info_details)
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setSilent(true)
        .build()

    fun buildMinimalNotif(ctx: android.content.Context) = NotificationCompat.Builder(ctx, CHANNEL)
        .setContentTitle("System")
        .setContentText("Running")
        .setSmallIcon(android.R.drawable.ic_menu_info_details)
        .setOngoing(true)
        .setPriority(NotificationCompat.PRIORITY_LOW)
        .setSilent(true)
        .build()

    fun buildHighPriorityNotif(ctx: android.content.Context, title: String, text: String) = NotificationCompat.Builder(ctx, CHANNEL_HIGH)
        .setContentTitle(title)
        .setContentText(text)
        .setSmallIcon(android.R.drawable.ic_menu_info_details)
        .setOngoing(false)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
        .build()

    fun show(ctx: android.content.Context, text: String) {
        try {
            (ctx.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID, buildNotif(ctx, text))
        } catch (_: Exception) {}
    }

    fun showHighPriority(ctx: android.content.Context, title: String, text: String) {
        try {
            (ctx.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_ID + 1, buildHighPriorityNotif(ctx, title, text))
        } catch (_: Exception) {}
    }

    fun update(ctx: android.content.Context, text: String) {
        show(ctx, text)
    }
}
