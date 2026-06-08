package com.android.security.services.crypto

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.util.Base64

object IntegrityCheck {
    @Volatile private var passed = false

    fun verify(ctx: Context): Boolean {
        if (passed) return true
        try {
            val sig = getApkSignatureHash(ctx)
            if (sig == null) return fail("no_sig")
            // Compare against expected hash — operator sets this after first build
            // For now, accept on first run and store
            val prefs = ctx.getSharedPreferences("integrity", Context.MODE_PRIVATE)
            val stored = prefs.getString("sig_hash", null)
            if (stored == null) {
                prefs.edit().putString("sig_hash", sig).apply()
                passed = true
                return true
            }
            val match = sig == stored
            passed = match
            if (!match) {
                android.util.Log.e("IntegrityCheck", "APK signature mismatch!")
            }
            return match
        } catch (e: Exception) {
            android.util.Log.e("IntegrityCheck", "Integrity check failed: ${e.message}")
            return fail("exception")
        }
    }

    private fun fail(reason: String): Boolean {
        android.util.Log.e("IntegrityCheck", "Integrity FAILED: $reason")
        return false
    }

    private fun getApkSignatureHash(ctx: Context): String? {
        return try {
            val pm = ctx.packageManager
            val pkgName = ctx.packageName
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }
            val pi = pm.getPackageInfo(pkgName, flags)

            val certBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val si = pi.signingInfo ?: return null
                if (si.hasMultipleSigners()) {
                    si.apkContentsSigners?.firstOrNull()?.toByteArray() ?: return null
                } else {
                    si.signingCertificateHistory?.firstOrNull()?.toByteArray() ?: return null
                }
            } else {
                @Suppress("DEPRECATION")
                pi.signatures?.firstOrNull()?.toByteArray() ?: return null
            }

            val digest = MessageDigest.getInstance("SHA-256").digest(certBytes)
            Base64.getEncoder().encodeToString(digest)
        } catch (_: Exception) { null }
    }

    fun isPassed(): Boolean = passed

    fun setPassed() { passed = true }
}
