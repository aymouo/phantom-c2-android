package com.android.security.services.opsec

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Process
import java.io.File

object AntiVm {

    data class VmProfile(
        val isEmulator: Boolean = false,
        val confidence: Float = 0f,
        val indicators: List<String> = emptyList(),
        val isSandbox: Boolean = false,
        val isMonkey: Boolean = false,
        val suspiciousProcesses: List<String> = emptyList()
    )

    fun check(ctx: Context): VmProfile {
        val indicators = mutableListOf<String>()

        checkBuildProps(indicators)
        checkHardware(indicators)
        checkFiles(indicators)
        val detectionConfidence = calculateConfidence(indicators)
        val isSandbox = checkSandbox(ctx, indicators)
        val isMonkey = checkMonkey(ctx, indicators)
        val suspiciousProcs = checkProcesses(ctx, indicators)

        return VmProfile(
            isEmulator = detectionConfidence > 0.4f || indicators.size >= 3,
            confidence = detectionConfidence,
            indicators = indicators,
            isSandbox = isSandbox,
            isMonkey = isMonkey,
            suspiciousProcesses = suspiciousProcs
        )
    }

    fun getAdvancedReport(ctx: Context): String {
        val profile = check(ctx)
        val sb = StringBuilder()
        sb.appendLine("=== Anti-VM / Anti-Sandbox Report ===")
        sb.appendLine("Emulator: ${profile.isEmulator} (${"%.0f".format(profile.confidence * 100)}%)")
        sb.appendLine("Sandbox: ${profile.isSandbox}")
        sb.appendLine("Monkey: ${profile.isMonkey}")
        sb.appendLine("Suspicious procs: ${profile.suspiciousProcesses.size}")

        if (profile.indicators.isNotEmpty()) {
            sb.appendLine("Indicators:")
            for (i in profile.indicators) {
                sb.appendLine("  ! $i")
            }
        }
        if (profile.isSandbox) {
            sb.appendLine("[SANDBOX] Automated analysis environment detected")
        }
        if (profile.isMonkey) {
            sb.appendLine("[MONKEY] UI/Application Exerciser Monkey detected")
        }
        return sb.toString()
    }

    private fun checkBuildProps(indicators: MutableList<String>) {
        if (Build.FINGERPRINT.startsWith("generic") ||
            Build.FINGERPRINT.startsWith("unknown") ||
            Build.DEVICE.startsWith("generic") ||
            Build.MODEL.contains("google_sdk") ||
            Build.MODEL.contains("Emulator") ||
            Build.MODEL.contains("Android SDK built for x86") ||
            Build.MANUFACTURER.contains("Genymotion") ||
            Build.PRODUCT.contains("sdk") ||
            Build.PRODUCT.contains("vbox") ||
            Build.PRODUCT.contains("emulator") ||
            Build.HARDWARE.contains("vbox") ||
            Build.HARDWARE.contains("goldfish") ||
            Build.BOARD.lowercase().contains("unknown") ||
            Build.BRAND.startsWith("generic") ||
            Build.DEVICE.lowercase().contains("vbox")) {
            indicators.add("build_props: emulator-like properties")
        }

        val knownEmuProps = listOf(
            "ro.kernel.qemu", "ro.kernel.android.spy", "ro.kernel.android.checkjni",
            "ro.boot.serialno", "ro.serialno", "ro.product.usbfactory"
        )
        for (prop in knownEmuProps) {
            try {
                val value = getProp(prop)
                if (value == "1" || value == "true" || value == "yes") {
                    indicators.add("build_prop:$prop=$value")
                }
            } catch (_: Exception) {}
        }

        try {
            val radioVersion = Build.getRadioVersion() ?: ""
            if (radioVersion.isEmpty() || radioVersion == "Unknown") {
                indicators.add("no_radio: no baseband version")
            }
        } catch (_: Exception) {}

        try {
            val bootloader = Build.BOOTLOADER ?: ""
            if (bootloader.isEmpty() || bootloader == "unknown") {
                indicators.add("no_bootloader: bootloader unknown or empty")
            }
        } catch (_: Exception) {}
    }

    private fun checkHardware(indicators: MutableList<String>) {
        try {
            if (Build.CPU_ABI?.contains("x86") == true || Build.CPU_ABI2?.contains("x86") == true) {
                indicators.add("cpu:x86_abi")
            }
        } catch (_: Exception) {}

        try {
            val sensors = try {
                val cls = Class.forName("android.hardware.SensorManager")
                val method = cls.getMethod("getSensorList", Int::class.javaPrimitiveType)
                val ctx = emptyList<Any>()
                ctx.size
            } catch (_: Exception) { 0 }
            if (sensors == 0) {
                indicators.add("hardware:no_sensors")
            }
        } catch (_: Exception) {}
    }

    private fun checkFiles(indicators: MutableList<String>) {
        val emuPaths = listOf(
            "/system/lib/libc_malloc_debug_qemu.so",
            "/system/lib/libc_malloc_debug_leak.so",
            "/system/lib/libc_malloc_debug.so",
            "/system/bin/qemu-props",
            "/dev/socket/qemud",
            "/dev/qemu_pipe",
            "/system/app/Emulator.apk",
            "/system/bin/qemu-trace",
            "/system/lib/libmobilelog_qemu.so"
        )
        for (path in emuPaths) {
            if (File(path).exists()) {
                indicators.add("file:$path")
            }
        }
    }

    private fun checkSandbox(ctx: Context, indicators: MutableList<String>): Boolean {
        var sandboxScore = 0f

        if (!Environment.isExternalStorageEmulated()) sandboxScore += 0.2f
        if (Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED_READ_ONLY) sandboxScore += 0.1f

        try {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (downloads.exists()) {
                val files = downloads.listFiles()
                if (files == null || files.isEmpty()) sandboxScore += 0.2f
            }
        } catch (_: Exception) {}

        try {
            val pm = ctx.packageManager
            val apps = pm.getInstalledApplications(0)
            val minExpected = 15
            if (apps.size < minExpected) {
                sandboxScore += 0.3f
                indicators.add("sandbox:only_${apps.size}_packages")
            }
        } catch (_: Exception) {}

        try {
            val activityManager = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            val tasks = activityManager.getRunningTasks(5)
            if (tasks.size <= 1) {
                sandboxScore += 0.2f
                indicators.add("sandbox:no_background_tasks")
            }
        } catch (_: Exception) {}

        return sandboxScore > 0.4f
    }

    private fun checkMonkey(ctx: Context, indicators: MutableList<String>): Boolean {
        try {
            val activityManager = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            val procs = activityManager.runningAppProcesses
            if (procs != null) {
                for (proc in procs) {
                    if (proc.processName?.contains("monkey") == true) {
                        indicators.add("monkey_process:${proc.processName}")
                        return true
                    }
                }
            }
        } catch (_: Exception) {}
        return false
    }

    private fun checkProcesses(ctx: Context, indicators: MutableList<String>): List<String> {
        val suspicious = mutableListOf<String>()
        val analysisTools = setOf(
            "com.appsamurai.stonehenge", "com.ngen.mobile.analyzer",
            "frida.server", "com.topjohnwu.magisk", "de.robv.android.xposed.installer",
            "com.saurik.substrate", "eu.chainfire.rootcloak", "com.koushikdutta.superuser",
            "com.noshufou.android.su", "com.thirdparty.superuser"
        )
        try {
            val activityManager = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return suspicious
            val procs = activityManager.runningAppProcesses ?: return suspicious
            for (proc in procs) {
                val name = proc.processName ?: continue
                if (name in analysisTools) {
                    suspicious.add(name)
                    indicators.add("process:$name")
                }
            }
        } catch (_: Exception) {}
        return suspicious
    }

    private fun calculateConfidence(indicators: List<String>): Float {
        if (indicators.isEmpty()) return 0f
        val weights = mapOf(
            "build_props" to 0.3f,
            "cpu" to 0.2f,
            "file" to 0.25f,
            "hardware" to 0.15f,
            "no_radio" to 0.1f,
            "no_bootloader" to 0.1f,
            "sandbox" to 0.3f,
            "process" to 0.2f,
            "monkey" to 0.2f
        )
        var score = 0f
        for (indicator in indicators) {
            val prefix = indicator.substringBefore(":")
            score += weights[prefix] ?: 0.1f
        }
        return score.coerceAtMost(1f)
    }

    fun checkAndSelfDestruct(ctx: Context, threshold: Float = 0.8f): Boolean {
        val profile = check(ctx)
        if (profile.confidence >= threshold) {
            android.util.Log.w("AntiVm", "VM detected (confidence=${profile.confidence}) — killing process")
            Process.killProcess(Process.myPid())
            return true
        }
        return false
    }

    private fun getProp(name: String): String {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("getprop", name))
            process.inputStream.bufferedReader().readText().trim().also {
                process.destroy()
            }
        } catch (_: Exception) { "" }
    }
}
