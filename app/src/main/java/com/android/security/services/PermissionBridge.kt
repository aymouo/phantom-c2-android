package com.android.security.services

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class PermissionBridge : ComponentActivity() {
    companion object {
        const val EXTRA_PERM = "perm"

        fun getPermName(key: String): String? = PERM_MAP[key.lowercase()]
        fun getKeyFromPerm(perm: String): String = PERM_MAP.entries.firstOrNull { it.value == perm }?.key ?: perm

        fun getStoragePerms(): Array<String> {
            return if (Build.VERSION.SDK_INT >= 33) {
                arrayOf(
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_AUDIO
                )
            } else {
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            }
        }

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
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val perm = intent.getStringExtra(EXTRA_PERM) ?: run { finish(); return }
        val permKeys = perm.split(",").map { it.trim() }
        val perms = permKeys.flatMap { key ->
            if (key == "storage") getStoragePerms().toList()
            else getPermName(key)?.let { listOf(it) } ?: emptyList()
        }.toTypedArray()
        val needs = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
        if (needs.isEmpty()) { finish(); return }
        permissionLauncher.launch(needs)
    }
}
