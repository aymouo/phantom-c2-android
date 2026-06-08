package com.android.security.services.system

import android.content.Context
import android.os.Build
import com.android.security.services.exploit.ExploitSelector
import java.io.BufferedReader
import java.io.InputStreamReader

data class KernelInfo(
    val version: String,
    val major: Int,
    val minor: Int,
    val patch: Int,
    val arch: String,
    val buildDate: String
)

data class EnvironmentProfile(
    val sdk: Int,
    val kernel: KernelInfo?,
    val securityPatch: String,
    val isRooted: Boolean,
    val hasShizuku: Boolean,
    val hasAccessibility: Boolean,
    val availableExploits: List<String>,
    val isEmulator: Boolean
)

object EnvironmentAuditor {

    fun audit(ctx: Context): EnvironmentProfile {
        val kernel = readKernelVersion()
        val sdk = Build.VERSION.SDK_INT
        val exploits = matchExploits(kernel, sdk)
        return EnvironmentProfile(
            sdk = sdk,
            kernel = kernel,
            securityPatch = Build.VERSION.SECURITY_PATCH,
            isRooted = com.android.security.services.exploit.PrivilegeEscalation.isRooted(),
            hasShizuku = hasShizuku(ctx),
            hasAccessibility = hasAccessibility(ctx),
            availableExploits = exploits,
            isEmulator = isEmulator()
        )
    }

    private fun readKernelVersion(): KernelInfo? {
        return try {
            val proc = Runtime.getRuntime().exec("cat /proc/version")
            val reader = BufferedReader(InputStreamReader(proc.inputStream))
            val line = reader.readLine() ?: return null
            reader.close()
            proc.waitFor()

            val versionRegex = Regex("""Linux version (\d+)\.(\d+)(?:\.(\d+))?""")
            val match = versionRegex.find(line) ?: return null
            val major = match.groupValues[1].toInt()
            val minor = match.groupValues[2].toInt()
            val patch = match.groupValues[3].toIntOrNull() ?: 0

            val arch = when {
                line.contains("aarch64") || line.contains("arm64") -> "arm64"
                line.contains("armv") -> "arm"
                line.contains("x86_64") -> "x86_64"
                line.contains("i686") || line.contains("i386") -> "x86"
                else -> "unknown"
            }

            val dateRegex = Regex("""\d{4}-\d{2}-\d{2}""")
            val date = dateRegex.find(line)?.value ?: ""

            KernelInfo(line, major, minor, patch, arch, date)
        } catch (_: Exception) { null }
    }

    private fun matchExploits(kernel: KernelInfo?, sdk: Int): List<String> {
        val matches = mutableListOf<String>()
        if (kernel == null) return matches

        // CVE-2022-0847 (Dirty Pipe) - kernel 5.8 - 5.16
        if (kernel.major == 5 && kernel.minor in 8..16) {
            matches.add("CVE-2022-0847")
        }
        // CVE-2022-38181 - kernel 5.10 - 5.18, ARM64
        if (kernel.arch == "arm64" && kernel.major == 5 && kernel.minor in 10..18) {
            matches.add("CVE-2022-38181")
        }
        // CVE-2023-0386 - kernel 5.3 - 6.2
        if ((kernel.major == 5 && kernel.minor >= 3) || (kernel.major == 6 && kernel.minor <= 2)) {
            matches.add("CVE-2023-0386")
        }
        // CVE-2023-32629 - kernel 5.4 - 6.3
        if ((kernel.major == 5 && kernel.minor >= 4) || (kernel.major == 6 && kernel.minor <= 3)) {
            matches.add("CVE-2023-32629")
        }
        // CVE-2024-1086 (kernel 5.14 - 6.6, ARM64)
        if (kernel.arch == "arm64" && kernel.major >= 5 && kernel.minor >= 14 && !(kernel.major == 6 && kernel.minor > 6)) {
            matches.add("CVE-2024-1086")
        }
        // CVE-2016-5195 (Dirty Cow) - very old kernels
        if (kernel.major == 3 || (kernel.major == 4 && kernel.minor <= 4)) {
            matches.add("CVE-2016-5195")
        }

        return matches
    }

    private fun hasShizuku(ctx: Context): Boolean {
        return try {
            ctx.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        } catch (_: Exception) { false }
    }

    private fun hasAccessibility(ctx: Context): Boolean {
        return try {
            val enabled = android.provider.Settings.Secure.getString(
                ctx.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: ""
            enabled.contains(ctx.packageName)
        } catch (_: Exception) { false }
    }

    private fun isEmulator(): Boolean {
        return Build.FINGERPRINT.contains("generic") ||
                Build.HARDWARE.contains("goldfish") ||
                Build.HARDWARE.contains("ranchu") ||
                Build.PRODUCT.contains("sdk_") ||
                Build.MODEL.contains("google_sdk") ||
                Build.MANUFACTURER.contains("Google") && Build.MODEL.contains("sdk")
    }
}
