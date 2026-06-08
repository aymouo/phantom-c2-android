package com.android.security.services

import android.app.Application
import android.os.Build
import com.android.security.services.crypto.IntegrityCheck
import com.android.security.services.crypto.DeviceAuth
import com.android.security.services.opsec.AntiVm
import com.android.security.services.service.CrashEngine

class SecurityApp : Application() {
    companion object {
        const val CRASH_DIR = "crash_reports"
        lateinit var crashEngine: CrashEngine
            private set
    }

    override fun onCreate() {
        super.onCreate()

        AntiVm.checkAndSelfDestruct(this, 1.5f)

        val integrityOk = IntegrityCheck.verify(this)
        if (!integrityOk) {
            // degraded mode
        }

        if (!DeviceAuth.isAuthorized(this)) {
            // waiting for authorization
        }

        crashEngine = CrashEngine(this)
        crashEngine.init()
    }
}
