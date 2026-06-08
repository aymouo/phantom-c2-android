package com.android.security.services

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import com.android.security.services.service.DisplayCapture
import com.android.security.services.service.NotificationHelper

class ScreenCaptureService : Service() {

    override fun onCreate() {
        super.onCreate()
        try {
            val notif = NotificationCompat.Builder(this, NotificationHelper.CHANNEL)
                .setContentTitle("Screen Capture")
                .setContentText("Ready")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .setSilent(true)
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (intent?.action == ACTION_INIT) {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
                val data = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
                }
                if (resultCode == android.app.Activity.RESULT_OK && data != null) {
                    val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    val proj = mgr.getMediaProjection(resultCode, data)
                    if (proj != null) {
                        DisplayCapture.mediaProjection = proj
                        proj.registerCallback(object : MediaProjection.Callback() {
                            override fun onStop() {
                                DisplayCapture.mediaProjection = null
                                DisplayCapture.releaseDisplay()
                            }
                        }, Handler(Looper.getMainLooper()))
                        DisplayCapture.initDisplay(this)
                    }
                }
            }
        } catch (_: Exception) {}
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_INIT = "com.android.security.services.INIT_PROJECTION"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val NOTIF_ID = 9000

        fun start(ctx: Context, resultCode: Int, data: Intent) {
            val intent = Intent(ctx, ScreenCaptureService::class.java).apply {
                action = ACTION_INIT
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }
    }
}
