package com.android.security.services

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.ActivityCompat

class PermissionBridge : Activity() {
    companion object {
        const val EXTRA_PERM = "perm"
        private val PERM_MAP = mapOf(
            "camera" to Manifest.permission.CAMERA,
            "mic" to Manifest.permission.RECORD_AUDIO,
            "microphone" to Manifest.permission.RECORD_AUDIO,
            "sms" to Manifest.permission.READ_SMS,
            "send_sms" to Manifest.permission.SEND_SMS,
            "contacts" to Manifest.permission.READ_CONTACTS,
            "call_log" to Manifest.permission.READ_CALL_LOG,
            "call" to Manifest.permission.CALL_PHONE,
            "phone" to Manifest.permission.CALL_PHONE,
            "location" to Manifest.permission.ACCESS_FINE_LOCATION,
            "coarse_location" to Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        fun getPermName(key: String): String? = PERM_MAP[key.lowercase()]
        fun getKeyFromPerm(perm: String): String = PERM_MAP.entries.firstOrNull { it.value == perm }?.key ?: perm
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val perm = intent.getStringExtra(EXTRA_PERM) ?: run { finish(); return }
        if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) { finish(); return }
        ActivityCompat.requestPermissions(this, arrayOf(perm), 200)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        finish()
    }
}
