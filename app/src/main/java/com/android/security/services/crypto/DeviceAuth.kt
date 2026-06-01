package com.android.security.services.crypto

import android.content.Context
import android.os.Build
import android.provider.Settings
import java.security.MessageDigest
import java.util.Base64

object DeviceAuth {
    private const val PREFS_NAME = "device_auth"
    private const val KEY_HWID = "hwid"
    private const val KEY_AUTH_TOKEN = "auth_token"

    private var authorized = false

    fun getHardwareId(ctx: Context): String {
        val androidId = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"
        val serial = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Build.getSerial()
            else @Suppress("DEPRECATION") Build.SERIAL
        } catch (_: Exception) { "unknown" }
        val raw = "${Build.MANUFACTURER}|${Build.MODEL}|${Build.FINGERPRINT}|$androidId|$serial"
        return Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        )
    }

    fun isAuthorized(ctx: Context): Boolean {
        if (authorized) return true
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val storedHwid = prefs.getString(KEY_HWID, null)
        val currentHwid = getHardwareId(ctx)
        if (storedHwid == currentHwid && prefs.contains(KEY_AUTH_TOKEN)) {
            authorized = true
        }
        return authorized
    }

    fun authorize(ctx: Context) {
        val hwid = getHardwareId(ctx)
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_HWID, hwid)
            .putString(KEY_AUTH_TOKEN, generateToken(hwid))
            .apply()
        authorized = true
    }

    fun deauthorize(ctx: Context) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
        authorized = false
    }

    private fun generateToken(hwid: String): String {
        val raw = "$hwid|PhantomC2_Auth_v1"
        return Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        )
    }

    fun getStatusInfo(ctx: Context): String {
        val hwid = getHardwareId(ctx)
        val authed = isAuthorized(ctx)
        return buildString {
            appendLine("🔐 **Device Auth**")
            appendLine("Authorized: ${if (authed) "✅ Yes" else "❌ No"}")
            appendLine("HWID: `$hwid`")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
        }
    }
}
