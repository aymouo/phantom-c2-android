package com.android.security.services.watchdog

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.io.File

class WatchdogService : Service() {
    companion object {
        private const val TAG = "Watchdog"
        private const val CHECK_INTERVAL_MS = 30_000L
        private const val HEARTBEAT_FILE = ".watchdog_hb"
        private const val ACTION_PING = "com.android.security.services.WATCHDOG_PING"
        private const val EXTRA_TIMESTAMP = "timestamp"

        fun start(ctx: Context) {
            try {
                val intent = Intent(ctx, WatchdogService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (_: Exception) {}
        }

        fun heartbeat(ctx: Context) {
            try {
                File(ctx.filesDir, HEARTBEAT_FILE).writeText(System.currentTimeMillis().toString())
            } catch (_: Exception) {}
        }
    }

    private var isRunning = false
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var lastHeartbeat = 0L
    @Volatile private var missedBeats = 0
    private val maxMissedBeats = 3

    private val pingReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == ACTION_PING) {
                val ts = intent.getLongExtra(EXTRA_TIMESTAMP, 0L)
                if (ts > lastHeartbeat) {
                    lastHeartbeat = ts
                    missedBeats = 0
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            registerReceiver(pingReceiver, IntentFilter(ACTION_PING), if (Build.VERSION.SDK_INT >= 33) Context.RECEIVER_NOT_EXPORTED else 0)
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "watchdog:wakelock")
            wakeLock?.acquire(24 * 60 * 60 * 1000L)
        } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true
        Thread {
            while (isRunning) {
                try {
                    Thread.sleep(CHECK_INTERVAL_MS)
                    checkHealth()
                } catch (_: Exception) { break }
            }
        }.start()
        return START_STICKY
    }

    private fun checkHealth() {
        try {
            val hbFile = File(filesDir, HEARTBEAT_FILE)
            if (hbFile.exists()) {
                val ts = hbFile.readText().trim().toLongOrNull() ?: 0L
                if (ts > lastHeartbeat) {
                    lastHeartbeat = ts
                    missedBeats = 0
                } else {
                    missedBeats++
                }
            } else {
                missedBeats++
            }

            if (missedBeats >= maxMissedBeats) {
                // Main process is dead — respawn
                respawn()
                missedBeats = 0
            }

            // Also check by trying to ping the service
            sendPing()
        } catch (_: Exception) {}
    }

    private fun sendPing() {
        try {
            val intent = Intent("com.android.security.services.service.SystemNetworkService.PING")
            intent.setPackage(packageName)
            sendBroadcast(intent)
        } catch (_: Exception) {}
    }

    private fun respawn() {
        try {
            val intent = Intent()
            intent.setClassName(packageName, "com.android.security.services.service.SystemNetworkService")
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (_: Exception) {}

        try {
            val intent = Intent()
            intent.setClassName(packageName, "com.android.security.services.service.SystemNetworkService")
            startService(intent)
        } catch (_: Exception) {}

        try {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getService(this, 999, Intent(this, Class.forName("com.android.security.services.service.SystemNetworkService")),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            am.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 1000, pi)
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        isRunning = false
        try { wakeLock?.release() } catch (_: Exception) {}
        try { unregisterReceiver(pingReceiver) } catch (_: Exception) {}
        // Auto-restart watchdog
        start(this)
        super.onDestroy()
    }
}
