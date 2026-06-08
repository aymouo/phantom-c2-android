package com.android.security.services.system

import android.content.Context
import java.io.File

object DiagnosticOverride {

    private const val TRIGGER_FILE = "/sdcard/force_phantom.txt"

    @Volatile
    var enabled: Boolean = false

    fun evaluate(context: Context) {
        enabled = File(TRIGGER_FILE).exists()
    }

    fun enable() { enabled = true }

    fun disable() { enabled = false }
}
