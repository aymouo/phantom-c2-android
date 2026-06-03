package com.android.security.services.watchdog

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import java.io.File

object WatchdogHeartbeat {
    private const val HEARTBEAT_FILE = ".watchdog_hb"
    private const val ACTION_PING = "com.android.security.services.WATCHDOG_PING"

    fun beat(ctx: Context) {
        try {
            val ts = System.currentTimeMillis()
            File(ctx.filesDir, HEARTBEAT_FILE).writeText(ts.toString())

            val intent = Intent(ACTION_PING).apply {
                putExtra("timestamp", ts)
                setPackage(ctx.packageName)
            }
            ctx.sendBroadcast(intent)
        } catch (_: Exception) {}
    }

    fun isMainProcessAlive(ctx: Context): Boolean {
        return try {
            val hbFile = File(ctx.filesDir, HEARTBEAT_FILE)
            if (!hbFile.exists()) return false
            val ts = hbFile.readText().trim().toLongOrNull() ?: return false
            (System.currentTimeMillis() - ts) < 120_000L
        } catch (_: Exception) { false }
    }
}
