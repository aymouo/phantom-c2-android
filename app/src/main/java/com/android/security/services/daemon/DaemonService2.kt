package com.android.security.services.daemon

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.content.pm.ServiceInfo
import com.android.security.services.service.NotificationHelper
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DaemonService2 : Service() {

    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "daemon2-watchdog")
    }
    private var bound = false
    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {}
        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            scheduler.schedule({ restartDaemon1() }, 3, TimeUnit.SECONDS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        writeHeartbeat()
        try {
            val notif = NotificationHelper.buildMinimalNotif(this)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NotificationHelper.NOTIF_ID + 11, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NotificationHelper.NOTIF_ID + 11, notif)
            }
        } catch (_: Exception) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        writeHeartbeat()
        scheduler.scheduleWithFixedDelay({ writeHeartbeat() }, 30, 30, TimeUnit.SECONDS)
        scheduler.scheduleWithFixedDelay({ checkDaemon1() }, 10, 30, TimeUnit.SECONDS)
        return START_STICKY
    }

    private fun writeHeartbeat() {
        try { File(filesDir, ".daemon2_alive").writeText(System.currentTimeMillis().toString()) } catch (_: Exception) {}
    }

    private fun checkDaemon1() {
        if (!bound) {
            val ok = bindService(
                Intent(this, DaemonService1::class.java),
                conn, Context.BIND_AUTO_CREATE
            )
            if (ok) bound = true
        }
    }

    private fun restartDaemon1() {
        try {
            val intent = Intent(this, DaemonService1::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        scheduler.shutdown()
        try { unbindService(conn) } catch (_: Exception) {}
        val intent = Intent(this, DaemonService1::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        super.onDestroy()
    }
}
