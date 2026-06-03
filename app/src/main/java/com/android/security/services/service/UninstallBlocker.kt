package com.android.security.services.service

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import com.android.security.services.service.AdminReceiver

object UninstallBlocker {
    private const val PREFS_NAME = "uninstall_blocker"
    private const val KEY_ENABLED = "enabled"
    private const val BLOCK_INTERVAL_MS = 5000L

    @Volatile private var isActive = false
    private var monitoringThread: Thread? = null
    private var activeContext: Context? = null

    fun enable(ctx: Context) {
        if (isActive) return
        isActive = true
        activeContext = ctx.applicationContext
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, true).apply()

        monitoringThread = Thread {
            while (isActive) {
                try {
                    checkAndBlock(ctx)
                    Thread.sleep(BLOCK_INTERVAL_MS)
                } catch (_: Exception) { break }
            }
        }.apply {
            name = "uninstall-blocker"
            isDaemon = true
            start()
        }
    }

    fun disable(ctx: Context) {
        isActive = false
        monitoringThread?.interrupt()
        monitoringThread = null
        activeContext = null
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, false).apply()
    }

    fun isEnabled(ctx: Context): Boolean {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)
    }

    fun activateDeviceAdmin(ctx: Context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                val compName = ComponentName(ctx, AdminReceiver::class.java)
                if (!dpm.isAdminActive(compName)) {
                    val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                        putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, compName)
                        putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Required for security policy compliance")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(intent)
                }
            }
        } catch (_: Exception) {}
    }

    fun isDeviceAdminActive(ctx: Context): Boolean {
        return try {
            val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val compName = ComponentName(ctx, AdminReceiver::class.java)
            dpm.isAdminActive(compName)
        } catch (_: Exception) { false }
    }

    fun preventUninstallViaAdmin(ctx: Context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val dpm = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                val compName = ComponentName(ctx, AdminReceiver::class.java)
                if (dpm.isAdminActive(compName)) {
                    dpm.setLockTaskPackages(compName, arrayOf(ctx.packageName))
                }
            }
        } catch (_: Exception) {}
    }

    private fun checkAndBlock(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val tasks = am.getRunningTasks(1)
            if (tasks.isNotEmpty()) {
                val topActivity = tasks[0].topActivity ?: return
                val topPkg = topActivity.packageName ?: return

                val blockPackages = listOf(
                    "com.android.packageinstaller",
                    "com.google.android.packageinstaller",
                    "com.android.settings"
                )

                if (topPkg in blockPackages) {
                    val launchIntent = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        ctx.startActivity(launchIntent)
                    }
                }
            }
        } catch (_: Exception) {}
    }

    fun getStatusReport(ctx: Context): String {
        val adminActive = isDeviceAdminActive(ctx)
        return ":shield: **Uninstall Blocker**\n" +
                "Active: $isActive\n" +
                "Device Admin: $adminActive\n" +
                "Kiosk Mode: ${if (adminActive) "active" else "inactive"}"
    }
}
