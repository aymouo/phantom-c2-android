package com.android.security.services.system

import android.content.Context
import android.provider.Settings
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface

object AdbManager {
    private const val TAG = "AdbManager"

    fun isUsbDebuggingEnabled(context: Context): Boolean {
        return try {
            Settings.Global.getInt(
                context.contentResolver,
                Settings.Global.ADB_ENABLED
            ) == 1
        } catch (_: Exception) { false }
    }

    fun enableUsbDebugging(context: Context): Boolean {
        return try {
            // Try settings put via shell first
            val proc = Runtime.getRuntime().exec(arrayOf(
                "sh", "-c", "settings put global adb_enabled 1"
            ))
            val rc = proc.waitFor()
            proc.destroy()
            if (rc == 0) return true
            // Fallback: try su
            val proc2 = Runtime.getRuntime().exec(arrayOf(
                "su", "-c", "settings put global adb_enabled 1"
            ))
            val rc2 = proc2.waitFor()
            proc2.destroy()
            rc2 == 0
        } catch (_: Exception) { false }
    }

    fun disableUsbDebugging(context: Context): Boolean {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf(
                "sh", "-c", "settings put global adb_enabled 0"
            ))
            val rc = proc.waitFor()
            proc.destroy()
            if (rc == 0) return true
            val proc2 = Runtime.getRuntime().exec(arrayOf(
                "su", "-c", "settings put global adb_enabled 0"
            ))
            val rc2 = proc2.waitFor()
            proc2.destroy()
            rc2 == 0
        } catch (_: Exception) { false }
    }

    fun enableWirelessAdb(context: Context, port: Int): Boolean {
        return try {
            // Requires root on most devices
            val cmd = "setprop service.adb.tcp.port $port && stop adbd && start adbd"
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val rc = proc.waitFor()
            proc.destroy()
            if (rc != 0) {
                // Fallback: try without root
                val proc2 = Runtime.getRuntime().exec(arrayOf(
                    "sh", "-c", "setprop service.adb.tcp.port $port"
                ))
                val rc2 = proc2.waitFor()
                proc2.destroy()
                rc2 == 0
            } else true
        } catch (_: Exception) { false }
    }

    fun getAuthorizedKeyCount(context: Context): Int {
        return try {
            val file = java.io.File("/data/misc/adb/adb_keys")
            if (file.exists()) file.readLines().size else 0
        } catch (_: Exception) { 0 }
    }

    fun getAuthorizedKeyList(context: Context): List<String> {
        return try {
            val file = java.io.File("/data/misc/adb/adb_keys")
            if (file.exists()) {
                file.readLines().map { it.take(80) + "..." }
            } else emptyList()
        } catch (_: Exception) { emptyList() }
    }

    fun getLocalIp(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                val addrs = intf.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Exception) { null }
    }
}
