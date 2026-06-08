# PHANTOM C2 — Android Implant Architecture Map

> **Package:** `com.android.security.services`  
> **Disguise:** "Security Services" (VPN-style)  
> **C2 Protocol:** Discord REST polling + optional WebSocket  
> **Min/Target SDK:** 26 / 35  
> **Build:** Kotlin 2.1.0, AGP 8.7.3, R8 obfuscated  
> **Total Kotlin sources:** 125 files across 21 packages

---

## 1. Entry Points

| File | Role |
|---|---|
| `SecurityApp.kt` | `Application` — crash handler → writes `crash_reports/` |
| `MainActivity.kt` | Launcher `Activity` — requests 12 permissions (2 groups) → starts `SystemNetworkService` → finishes |
| `PermissionBridge.kt` | Translucent `Activity` — Maps 11 human-readable keys → `Manifest.permission.*` system dialog |
| `ScreenCaptureActivity.kt` | Translucent `Activity` — Launches `createScreenCaptureIntent()` → feeds `DisplayCapture.setProjection()` |
| `ScreenCaptureService.kt` | Foreground `Service` — MediaProjection capture session lifecycle |

---

## 2. Core C2 Service + Controllers

### `SystemNetworkService.kt` (Legacy Monolith — Still Active)

- **Lifecycle:** `onCreate` → foreground wake lock → creates `NetworkManager`, `DiscordGatewayClient`, 4 controllers, screen-request receiver
- **`handleGatewayCommand(action, payload)`** dispatches to controllers
- Contains **duplicated legacy methods**: `takePhoto`, `getLocation`, `getContacts`, `getSms`, `getCallLog`, `recordAudio`, `getClipboard`, `findPackageByName`

### Controller Layer (`service/controllers/`) — Modular Dispatch

#### `ShellController.kt` — Shell & File Operations

| Command | Method | Detail |
|---|---|---|
| `shell` | `handleShell()` | `sh -c` with 15s timeout |
| `cd` / `pwd` | `handleCd/Pwd()` | Working dir tracker |
| `dir`/`ls` | `handleDir()` | `ls -la` with file/dir counts |
| `tree` | `handleTree()` | `find -L`, strips base path |
| `find` | `handleFind()` | `find -L /sdcard -name` |
| `cat`/`read` | `handleCat()` | Max 500KB / shows 2000 chars |
| `stat` | `handleStat()` | Type, size, modified, permissions |
| `disk` | `handleDisk()` | `df -h` or Java `totalSpace` |
| `recent` | `handleRecent()` | Modified files (1–50) |
| `ext` | `handleExt()` | Files by extension |
| `download` | `handleDownload()` | Max 25MB, resolves relative paths via `resolveFilePath()` |
| `upload` | `handleUpload()` | Max 25MB |
| `delete`/`rm` | `handleDelete()` | Java API + shell fallback |
| `move`/`mv` | `handleMove()` | Shell `mv` |
| `copy`/`cp` | `handleCopy()` | Shell `cp` |
| `mkdir` | `handleMkdir()` | `mkdirs()` + shell fallback |

#### `MediaController.kt` — Capture & Stream

| Command | Method | Detail |
|---|---|---|
| `screenshot` | `handleScreenshot()` | Via `DisplayCapture.capture()` chain |
| `camera`/`photo` | `handleCamera()` | Camera2 API + legacy fallback |
| `stream`/`screen_stream` | `handleStream()` | GIF batch stream (1–30 FPS, 8 frames/batch, max 5 failures) |
| `mic`/`record` | `handleRecord()` | AAC @ 44100Hz, 3–60s |

#### `DeviceController.kt` — Device Controls

| Command | Method | Detail |
|---|---|---|
| `admin` | `handleAdmin()` | Device admin enable/disable/lock/wipe |
| `overlay` | `handleOverlay()` | Toggle black overlay via `AccessibilityHelper` |
| `keylog` | `handleKeylog()` | Sub: `on`/`off`/`clear`/`summary`/`keystrokes`/`raw` |
| `click` | `handleClick()` | Accessibility click (x,y) |
| `input` | `handleInput()` | Accessibility `ACTION_SET_TEXT` |
| `open` | `handleOpen()` | Launch app by name (25 shortcut map) |
| `screen`/`dump` | `handleScreen()` | UI tree dump |
| `gesture` | `handleGesture()` | Swipe via `InputHelper` |
| `torch`/`flashlight` | `handleTorch()` | Camera flash toggle |
| `vibrate` | `handleVibrate()` | 100–10000ms |
| `pin` | `handlePin()` | Show captured lock screen PIN |

#### `InfoController.kt` — Intelligence Gathering (24 commands)

| Group | Commands |
|---|---|
| **Device** | `sysinfo`, `uptime`, `debug`, `ip`, `battery`, `processes`, `antidetect`, `sysprop` |
| **Network** | `wifi`, `wifipass`, `netstat`, `services` |
| **Data** | `contacts` (30), `sms` (15), `call_log` (20), `clipboard` (500 chars), `notifications` (20) |
| **Apps** | `installed`, `apps`, `tokens` |
| **System** | `location` (GPS + IP fallback), `storage`, `help` |

#### Additional Controllers (not in map.md v1)

| File | Commands / Purpose |
|---|---|
| `SmsInterceptor.kt` | SMS interception and forwarding |
| `OverlayPhishController.kt` | Phishing overlay injection |
| `PremiumSmsController.kt` | Premium SMS fraud |
| `DnsSpoofController.kt` | DNS spoofing via local resolver |
| `ExploitController.kt` | Exploit dispatch (PrivilegeEscalation, PayloadLoader) |

---

## 3. Service Layer (`service/`) — Core Engine Files

| File | Purpose |
|---|---|
| `SystemNetworkService.kt` | Foreground C2 service — Discord polling, controller dispatch |
| `DisplayCapture.kt` | 8-step screen capture chain (Accessibility → MediaProjection → `screencap` → root) |
| `ScreenStreamer.kt` | VirtualDisplay + ImageReader screen stream |
| `InputHelper.kt` | Real keylogger engine — character diff, lock screen PIN harvest |
| `NetworkManager.kt` | `ConnectivityManager.NetworkCallback` — `register()/unregister()` |
| `NotifService.kt` | `NotificationListenerService` — captures `CapturedNotif(pkg, title, text, time)` |
| `NotificationHelper.kt` | Rotating disguise notification (ID 1337) |
| `ShellExec.kt` | Reflective `Runtime.exec()` bypass |
| `AiAutonomousAgent.kt` | AI self-healing agent |
| `HealingEngine.kt` | Engine health monitoring + auto-restart |
| `CrashEngine.kt` | Crash report collection |
| `UninstallBlocker.kt` | Prevents APK uninstall via DeviceAdmin + accessibility |
| `ReverseShell.kt` | Reverse shell over TCP |
| `PhishingOverlay.kt` | Full-screen phishing overlay injection |
| `SilentAudioKeepAlive.kt` | Silent audio playback to prevent doze |
| `GestureEngine.kt` | Gesture automation engine |
| `WebSocketRelay.kt` | WebSocket relay for real-time comms |

---

## 4. Accessibility / Keylogger

### `AccessibilityHelper.kt` — Main Accessibility Service

- **Flags:** `FLAG_REQUEST_FILTER_KEY_EVENTS`, `FLAG_RETRIEVE_INTERACTIVE_WINDOWS`, `TYPE_ALL_MASK`
- **Singleton:** `instance: AccessibilityHelper?` (static ref)
- **State:** `capturedText`, `isRunning`, `appSessions: Map<String, AppSession>`, `currentForegroundApp: String?`
- **`onServiceConnected()`** → configures service info, inits `InputHelper`, starts file debug
- **`onAccessibilityEvent()`** → tracks app switches → delegates to `InputHelper`
- **`onKeyEvent()`** → delegates raw key capture to `InputHelper`
- **`toggleBlackOverlay()`** → full-screen semi-transparent overlay
- **Data:** `AppLogEntry(timestamp, text, eventType)`, `AppSession(pkg, appName, firstSeen, lastSeen, entries)`

### `InputHelper.kt` — Real Keylogger Engine

- **Static buffer:** `keylogBuffer: MutableList<KeylogEntry>` (thread-safe via `synchronized`)
- **`onAccessibilityEvent(event)`** — Character diff engine:
  - Uses `addedCount`/`removedCount` from `TYPE_VIEW_TEXT_CHANGED`
  - Falls back to set-diff when both are zero
  - Tracks `beforeText` vs `afterText` → per-character keystrokes
  - `TYPE_VIEW_CLICKED` → registers taps
  - Lock screen: `harvestLockScreen()` detects PIN digits, pattern dots, password chars from UI nodes
- **`onKeyEvent(event): Boolean`** — Captures raw key down/up with action mapping
- **`autoClickGrant(node, depth)`** — Walks UI tree for grant/allow/install buttons
- **`autoInstall()`** — Automates APK installation flow
- **`clickByText()`, `clickById()`, `inputText()`, `click(x,y)`, `swipe()`** — Accessibility gesture helpers
- **`dumpScreen()`** — Full UI tree dump
- **Data:** `KeylogEntry(timestamp, packageName, key, action, beforeText, afterText)`

### `KeylogAccessibilityService.kt` — Lightweight keylogger-only fallback
### `CoreAccessibilityService.kt` — Minimal fallback service

---

## 5. Device Admin

### `AdminReceiver.kt` — DevicePolicyController

- **Policies:** `limit-password`, `watch-login`, `reset-password`, `force-lock`, `wipe-data`, `expire-password`, `encrypted-storage`, `disable-camera`, `disable-keyguard-features`
- **Methods:** `lockScreen()`, `wipeDevice()` (DATA_WIPE + WIPE_EXTERNAL_STORAGE), `disableCamera()`

---

## 6. Boot & Persistence

| File | Package | Mechanism |
|---|---|---|
| `BootReceiver.kt` | `core/` | `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `AOS_REVIVE` → starts `SystemNetworkService` |
| `BootService.kt` | `core/` | Foreground service (ID 7777) → inits `CoreService` + all engines |
| `CoreService.kt` | `core/` | Core orchestration service |
| `AppInitializer.kt` | `system/` | Legacy: `BootReceiver` + `PackageReplacedReceiver` inner classes |
| `PersistenceEngine.kt` | `persistence/` | 12 mechanisms: SYSTEM_PRIV_APP, MAGISK_MODULE, RECOVERY_HOOK, INIT_SCRIPT, SELINUX_POLICY, JOB_SCHEDULER, ALARM_BOOT, ACCESSIBILITY, DEVICE_ADMIN, PROPERTY_TRIGGER, DUAL_APK |
| `SystemJobService.kt` | `persistence/` | `JobService` — reschedules itself |
| `DaemonService1.kt` | `daemon/` | Background daemon 1 — persistence watchdog |
| `DaemonService2.kt` | `daemon/` | Background daemon 2 — failover |

---

## 7. Transport Layer (`transport/`)

| File | Role |
|---|---|
| `C2Output.kt` | `C2Output` interface — contract for sending data back to C2 |
| `C2Crypto.kt` | Transport-layer crypto helpers |
| `TcpTransport.kt` | Raw TCP socket C2 transport implementing `C2Output` |
| `FcmTransport.kt` | Firebase Cloud Messaging transport |
| `WhatsAppClient.kt` | WhatsApp protocol client transport |
| `NativeWhatsAppTransport.kt` | Native (JNI) WhatsApp transport |
| `BlockchainTransport.kt` | BSC smart contract event transport |
| `NetworkDetector.kt` | Network availability detector |
| `TrafficMimic.kt` | Traffic pattern mimicry for evasion |

### `DiscordGatewayClient.kt` — Primary C2 Bridge (`system/`)

- **Architecture:** REST polling to bot HTTP server (NOT direct Discord WS)
- **Flow:** `pollMessages()` GET → parse commands → `onCommand(action, payload)` → process → `processQueuedMessage()` POST to webhook
- **Message queue:** `Channel<QueuedMessage>` (1000 cap) with 5 retries
- **Heartbeat:** random 5–10 min interval → sends `:heartbeat:` embed with IP, uptime, model
- **State persistence:** `channelId`, `guildId`, `sessionId`, `seq` in `SharedPreferences`
- **Offline queue:** stores commands in prefs → replays on reconnect
- **Large output chunking:** respects code block boundaries, URL safety
- **Exponential backoff retry** (lines 387, 753)

### `DiscordConfig.kt` — Token Obfuscation

- XOR-encrypted 70-byte token + 16-byte key → `BOT_TOKEN` (lazy decoded)
- `GATEWAY_URL`, `INTENTS = 33281`, `CHANNEL_PREFIX = "device-"`, `GUILD_ID`

### `GatewayWebSocket.kt` — Direct Discord WS (unused, REST active)

- Full v10 protocol: identify, resume, heartbeat, reconnection, fatal close codes
- Interface: `Callbacks(onStatus, onDispatch, onConnected, onDisconnected, ...)`

### `DiscordPollingService.kt` — Alternate Gateway polling service
### `DiscordExfiltrator.kt` — Discord-based file exfiltration
### `DiscordEmbed.kt` — Discord embed message builder
### `GatewayClient.kt` — Gateway stub (`gateway/`)

---

## 8. Traffic Layer (`traffic/`)

### `TrafficEngine.kt` — Multi-Transport Layer

- 6 transports (priority order): `DOMAIN_FRONTING(10)` → `IPFS_RELAY(8)` → `BLOCKCHAIN(6)` → `DIRECT_HTTPS(4)` → `WEBSOCKET(2)` → `DNS_TUNNEL(1)`
- **Domain fronting:** CDN (CloudFront), JA3 fingerprint spoofing
- **IPFS:** Pub/sub relay
- **Blockchain:** BSC smart contract events
- Data: `Message(channelId, content, transportUsed, timestamp)`

### `TunnelManager.kt` — VPN tunnel orchestration
### `PhantomNetworkProvider.kt` — Network provider abstraction

---

## 9. Security / Stealth

### `StealthLayer.kt` (`system/`) — Detection & Evasion

| Check | Method |
|---|---|
| Sandbox | Build props, /proc/self/status, known models |
| Debugger | TracerPid from /proc/self/status |
| Emulator | ro.kernel.qemu, Build.RADIO, tty devices |
| Root | SU binary paths (8 locations), test-keys, build tags |
| Frida | /proc/self/maps scanning, pipe detection |
| Analysis | Play Protect, USB debugging, mock location |

### `StealthEngine.kt` (`stealth/`) — Advanced stealth controller
### `MonitorEngine.kt` (`opsec/`) — OpSec State Machine

- **States:** `NORMAL` → `STEALTH` → `PARANOID` → `DORMANT` → `DEAD`
- **Transitions:** Based on `dangerScore` (0.0–1.0+) from `EnvironmentProfile`
- **DORMANT** = no heartbeat, no actions. **DEAD** = `killProcesses()`
- Scale: `DORMANT` uses ~0 heartbeat, `NORMAL` uses 5–10min

### `AppMorphEngine.kt` — Identity Cycling (`morph/`)

- 15 identities (System Update, WiFi Service, Battery Stats, Device Care, etc.)
- Cycles every 5 minutes: recreates notification channel, updates notification, changes process name

### OpSec Support Files (`opsec/`)

| File | Role |
|---|---|
| `AntiVm.kt` | VM detection checks |
| `AdaptiveProfiler.kt` | Environment profiling for adaptive behavior |
| `DelayedActivation.kt` | Delayed activation timer to avoid sandbox analysis |

### `EnvironmentAuditor.kt` — Runtime environment assessment (`system/`)
### `DiagnosticOverride.kt` — Override diagnostic signals (`system/`)

---

## 10. Crypto Package (`crypto/`)

| File | Role |
|---|---|
| `CryptoEngine.kt` | AES-256-GCM with device-derived PBKDF2 key (10000 iterations) |
| `CryptoLayer.kt` | (in `system/`) Crypto wrapper utilities |
| `DeviceAuth.kt` | Device authentication for C2 handshake |
| `IntegrityCheck.kt` | APK integrity verification |
| `StringObfuscator.kt` | Runtime string deobfuscation |
| `OpsCrypto.kt` | Operational cryptography (one-time pads, XOR) |

---

## 11. Intel Grabber

### `GrabberModule.kt` (`system/`) — Orchestrator

- Targets: `all`, `browser`, `messenger`, `tokens`, `wallets`, `files`, `clipboard`, `banks`, `whatsapp`, `chrome`, `docs`
- Deep mode → ZIP archive in cache dir

### `GrabberOrchestrator.kt` (`grabber/`) — Queue-based orchestrator
### `GrabberScheduler.kt` (`grabber/`) — Scheduled grab cycles
### `GrabberQueue.kt` (`grabber/`) — Grab task queue

### Scanner Files

| File | Package | Target |
|---|---|---|
| `AppDataScanner.kt` | `system/` | App internal + external data dirs |
| `ChromeGrabber.kt` | `system/` | Chrome history, passwords (SQLite), cookies |
| `ClipboardScanner.kt` | `system/` | Clipboard content → CLIPBOARD_KEYWORDS match |
| `MiscScanner.kt` | `system/` | Content providers (100 rows/TSV), logcat (500 lines), backups |
| `StorageScanner.kt` | `system/` | External storage: sensitive files + documents |
| `TokenHunter.kt` | `system/` | SharedPreferences XML + SQLite across 55 apps → 26 token patterns |
| `WhatsAppGrabber.kt` | `system/` | msgstore.db → per-contact chat files → media scan |

### Constants (`GrabberUtils.kt`)

- `HIGH_VALUE_APPS`: 38 entries (Discord, Telegram, WhatsApp, Signal, Coinbase, MetaMask, etc.)
- `BROWSERS`: 11 entries (Chrome, Brave, Edge, Firefox, etc.)
- `BANKS_MOROCCO`: 10 entries
- `SENSITIVE_PATTERNS`: ~30 regex patterns
- `HIGH_VALUE_EXTS`: ~55 file extensions
- `MAX_ZIP = 50MB`, `MAX_FILE = 5MB`, `MAX_FILES = 100`

### Result Classes (`GrabberResult.kt`)

- `GrabReport` — per-target counters
- `GrabResult` — `file: File?`, `size`, `files`, `highValue`, `error`, `report`, `summary()`

---

## 12. Crypto Miner

### `RealMiner.kt` (`system/`) — XMRig with Stealth

- **Binary:** XOR-encrypted in `data.bin` + AES-encrypted chunks in `model_data_*.bin` → decrypted with `MinerConfig.MINER_AES_KEY`
- **Process stealth:** 13 decoy names, periodic PID renaming, nohup wrapper, secure delete
- **Battery-aware:** Pauses at 15%, resumes at 35%, minimum 25% to start
- **Adaptive polling:** 30–90s, rename every 3–10min

### `MinerConfig.kt` — Miner configuration constants (`system/`)
### `MiningPoolManager.kt` — Pool Failover (`system/`)

- 2 default pools (supportxmr.com, minexmr.com)
- Auto-failover with latency testing

### `MiningMonitor.kt` — Stats Dashboard (`system/`)

- Regex-parses XMRig output for hashrate/shares
- Thermal zone temps, battery, CPU usage from /proc/stat
- `formatDashboard()` with hashrate bar

---

## 13. Exploit Engine (`exploit/`)

| File | Role |
|---|---|
| `ExploitEngine.kt` | Exploit orchestration engine |
| `ExploitSelector.kt` | Selects best exploit based on device profile |
| `PayloadLoader.kt` | Payload deployment (DEX loading, native lib injection) |
| `PrivilegeEscalation.kt` | Root escalation (DirtyPipe, CVE-2022-25636, etc.) |
| `AutoEscalation.kt` | Automated privilege escalation attempts |

---

## 14. Screen Capture

### `DisplayCapture.kt` — Capture Chain (`service/`)

1. Accessibility screenshot (Android 14+)
2. MediaProjection VirtualDisplay + ImageReader
3. `screencap -p` → sdcard
4. `screencap -p` → cache
5. `screencap -p` pipe
6. `su -c screencap -p` (root)
7. `screencap -p` → /data/local/tmp/
8. Failure callback

- **Stream:** MP4 chunked recording via MediaRecorder (H.264), 3s chunks, VirtualDisplay released/recreated per chunk

### `ScreenStreamer.kt` — VirtualDisplay screen stream (`service/`)
### `LiveStreamEncoder.kt` — H.264 Stream (`system/`)

- MediaCodec encoder, 480×360 @ 30fps, 1Mbps
- HTTP POST to bot server

*[REMOVED] Previously AnimatedGifEncoder — replaced by MP4 chunked recording via MediaRecorder*

---

## 15. Worm Module (`worm/`)

| File | Role |
|---|---|
| `WormEngine.kt` | Core worm engine — state machine (BIRTH→DORMANT→ACTIVE→DEAD), USB propagation, status reporting |
| `WormPropagationManager.kt` | Coordinates Bluetooth + SMS + WiFi propagation vectors with scheduled cycles |
| `SmsPropagator.kt` | Contact harvesting + SMS/MMS propagation with random message templates |
| `BluetoothPropagator.kt` | Bluetooth device discovery, OBEX APK push, bonded device targeting |
| `WifiPropagator.kt` | LAN peer scanning, HTTP payload server, local subnet infection |
| `AgentBrain.kt` | AI agent for self-healing worm behavior |
| `C2Handshake.kt` | Worm C2 handshake protocol |
| `AntiCompetition.kt` | Detects and removes competing malware |
| `DGA.kt` | Domain generation algorithm for C2 resilience |
| `XorCipher.kt` | Simple XOR cipher for worm payload obfuscation |

---

## 16. Plugins

### Old (`plugins/`)

| File | Role |
|---|---|
| `PluginInterface.kt` | Contract: `id`, `name`, `version`, `commands`, `onEnable/Disable`, `handleCommand` |
| `MinerPlugin.kt` | Wraps `RealMiner`, exposes `!miner {start,stop,status,config}` |
| `PluginManager.kt` | Singleton — loads from config, dispatches commands |

### New (`plugin/`)

| File | Role |
|---|---|
| `Plugin.kt` | Data class: `name`, `version`, `dexBytes`, `hash`, `enabled` |
| `PluginLoader.kt` | Singleton — DEX loading, plugin morphing, integrity check |
| `PayloadExtractor.kt` | Extracts payloads from encrypted assets |

---

## 17. Update & Config

### `UpdateManager.kt`

- Status: `NONE → CHECKING → DOWNLOADING → DOWNLOADED → INSTALLING → INSTALLED → FAILED`
- Install methods: root `pm install` → accessibility auto-click → SAF intent

### `ConfigManager.kt`

- Remote feature toggles: 27 commands, 6 settings, 4 features
- `isCommandEnabled(cmd)`, `getSetting(key, default)`

---

## 18. Watchdog & Monitoring

| File | Package | Role |
|---|---|---|
| `WatchdogService.kt` | `watchdog/` | Watchdog monitor service |
| `WatchdogHeartbeat.kt` | `watchdog/` | Heartbeat-based health check |
| `CrashEngine.kt` | `service/` | Crash report collection + analysis |
| `HealingEngine.kt` | `service/` | Self-healing engine — restarts dead components |
| `AiAutonomousAgent.kt` | `service/` | AI decision-making for autonomous operations |

---

## 19. Utilities

| File | Package | Role |
|---|---|---|
| `ShellExec.kt` | `service/` | Reflective `Runtime.exec()` bypass |
| `NotificationHelper.kt` | `service/` | Rotating disguise notification (ID 1337) |
| `NotifService.kt` | `service/` | `NotificationListenerService` — captures notifications |
| `NetworkManager.kt` | `service/` | `ConnectivityManager.NetworkCallback` |
| `C2Helper.kt` | `system/` | C2 command parsing helpers |
| `CommandLibrary.kt` | `system/` | Command definitions and metadata |
| `CommandIdMapper.kt` | `system/` | Maps command IDs to handlers |
| `AdvancedFeatures.kt` | `system/` | WiFi passwords, network scan, sysinfo |

---

## 20. Assets

| File | Purpose |
|---|---|
| `data.bin` | XOR-encrypted XMRig binary |
| `libxmrig.so.gz` | GZipped XMRig shared lib (fallback) |
| `model_data_[0-3].bin` | AES-encrypted XMRig chunks |
| `.gitkeep` | Placeholder for empty asset tracking |

### JNI Native Libraries (`jniLibs/`)

| Directory | Contents |
|---|---|
| `jniLibs/arm64-v8a/` | `.gitkeep` only — no prebuilt .so files present |

### Build Tooling (`.tools/`)

| File | Purpose |
|---|---|
| `apktool_2.9.3.jar` | APK decompilation/recompilation |
| `baksmali-2.5.2.jar` | DEX → smali disassembler |
| `smali-2.5.2.jar` | Smali → DEX assembler |
| `inject.keystore` | Signing keystore for injected APKs |

---

## 21. AndroidManifest — Registered Components

| Component | Type | Permission/Intent |
|---|---|---|
| `MainActivity` | Activity (LAUNCHER) | `MAIN`/`LAUNCHER` |
| `ScreenCaptureActivity` | Activity (Translucent) | - |
| `PermissionBridge` | Activity (Translucent) | - |
| `ScreenCaptureService` | Service | `mediaProjection` |
| `SystemNetworkService` | Service (Foreground) | `dataSync\|specialUse\|camera\|microphone\|mediaProjection` |
| `NotifService` | Service | `BIND_NOTIFICATION_LISTENER_SERVICE` |
| `DaemonService1` | Service (Foreground, `:daemon1`) | `specialUse` |
| `DaemonService2` | Service (Foreground, `:daemon2`) | `specialUse` |
| `WatchdogService` | Service (Foreground) | `specialUse` |
| `AccessibilityHelper` | Service | `BIND_ACCESSIBILITY_SERVICE` |
| `SystemJobService` | Service | `BIND_JOB_SERVICE` |
| `AdminReceiver` | Receiver | `BIND_DEVICE_ADMIN` |
| `AppInitializer$BootReceiver` | Receiver (directBootAware) | `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, `USER_PRESENT` |
| `AppInitializer$PackageReplacedReceiver` | Receiver | `MY_PACKAGE_REPLACED` |
| `FileProvider` | Provider | `androidx.core.content.FileProvider` |

**Note:** `BootReceiver.kt` (core/), `BootService.kt`, `CoreService.kt`, `CoreAccessibilityService.kt`, `KeylogAccessibilityService.kt` are source files but NOT declared in `AndroidManifest.xml` — they may be registered dynamically at runtime.

**47 permissions:** ACCESS_NETWORK_STATE, INTERNET, FOREGROUND_SERVICE, FOREGROUND_SERVICE_DATA_SYNC, POST_NOTIFICATIONS, RECEIVE_BOOT_COMPLETED, WAKE_LOCK, REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, FOREGROUND_SERVICE_SPECIAL_USE, FOREGROUND_SERVICE_CONNECTED_CAMERA, FOREGROUND_SERVICE_MICROPHONE, FOREGROUND_SERVICE_MEDIA_PROJECTION, ACCESS_WIFI_STATE, EXPAND_STATUS_BAR, SYSTEM_ALERT_WINDOW, MANAGE_EXTERNAL_STORAGE, REQUEST_INSTALL_PACKAGES, QUERY_ALL_PACKAGES, READ_PHONE_STATE, CHANGE_WIFI_STATE, DISABLE_KEYGUARD, CAMERA, RECORD_AUDIO, READ_CONTACTS, READ_SMS, READ_CALL_LOG, SEND_SMS, CALL_PHONE, ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION, READ_EXTERNAL_STORAGE, WRITE_EXTERNAL_STORAGE, READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_AUDIO, FOREGROUND_SERVICE_REMOTE_MESSAGING, REQUEST_COMPANION_RUN_IN_BACKGROUND, REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND, SCHEDULE_EXACT_ALARM, USE_EXACT_ALARM, BIND_ACCESSIBILITY_SERVICE, RECEIVE_SMS, READ_PHONE_NUMBERS, BLUETOOTH, BLUETOOTH_ADMIN, BLUETOOTH_SCAN, BLUETOOTH_CONNECT

---

## 22. Resources

| Path | Contents |
|---|---|
| `res/values/strings.xml` | "Security Services" label, VPN connection strings, 10 fake server names/IPs |
| `res/values/colors.xml` | Cyber theme: `#0A0A1A` background, `#00E5FF` accent, `#00FF88` green |
| `res/values/themes.xml` | `Theme.SecurityServices` = `Material.NoActionBar`, dark |
| `res/values/ic_launcher_background.xml` | Launcher background color `#0A0A1A` |
| `res/xml/device_admin.xml` | 9 DPM policies |
| `res/xml/file_paths.xml` | FileProvider paths |
| `res/xml/accessibility_service_config.xml` | Accessibility service configuration |
| `res/drawable/ic_shield.xml` | Shield icon vector |
| `res/drawable/ic_launcher_foreground.xml` | Launcher foreground vector |
| `res/drawable/card_background.xml` | Card UI background |
| `res/drawable/circle_button.xml` | Circle button (disconnected) |
| `res/drawable/circle_button_connected.xml` | Circle button (connected) |
| `res/drawable/circle_ring_active.xml` | Active ring indicator |
| `res/drawable/circle_ring_inactive.xml` | Inactive ring indicator |
| `res/drawable/spinner_background.xml` | Spinner background |
| `res/mipmap-*/ic_launcher.xml` | Adaptive icon (6 density buckets) |

---

## 23. UI Disguise Templates (`ui-templates/`)

| Template | File | Disguise |
|---|---|---|
| VPN | `vpn_ui.kt` | "SecureVPN" — toggle, server list (10), speed gauge |
| Streaming | `movie_ui.kt` | "StreamFlix" — Netflix-style rows, hero, categories |
| Weather | `weather_ui.kt` | "Weather" — conditions, 7-day forecast, radar |
| Settings | `settings_ui.kt` | "Settings" — search, categorized (WiFi, Display, Security, Developer) |
| File Manager | `filemanager_ui.kt` | "File Manager" — dual-pane, types, recent |
| Music | `music_ui.kt` | "SoundWave" — album art, equalizer visualization |

---

## 24. Build System

| File | Key |
|---|---|
| `build.gradle` (root) | AGP 8.7.3, Kotlin 2.1.0, Compose + Serialization plugins |
| `app/build.gradle` | Min 26 / Target 35, R8 minify, release.keystore, version `2.42.yyMMdd` |
| `settings.gradle` | Project settings |
| `proguard-rules.pro` | 5 passes, keep all manifest components + plugins + OkHttp/Ktor/BC/AndroidX |
| `proguard-debug.pro` | Debug build proguard config |
| `gradle.properties` | 2048m heap, AndroidX, official style |
| `gradle/wrapper/gradle-wrapper.properties` | Gradle wrapper config |

---

## 25. Python Toolchain (7 scripts)

| Script | Location | Role |
|---|---|---|
| `mixer.py` (723L) | root | 8 build presets, 6 UI templates, C2 config injection |
| `mixer_injector.py` | root | APK injection |
| `mixer_c2_config.py` | root | C2 config generation |
| `encrypt_miner.py` | root | XOR-encrypt XMRig binary |
| `prepare_miner.py` | root | Miner binary prep |
| `c2_server.py` | `tools/` | Python C2 listener server for TCP transport |
| `encrypt_payload.py` | `tools/` | Payload encryption utility |

---

## 26. C2 Bot Infrastructure

### Discord C2 Bot (`discord-c2-bot/`) — 31 JS files

| Subdirectory | Key Files |
|---|---|
| root | `index.js`, `stream.js`, `icons.js`, `statusCard.js` |
| `bot/` | `formatter.js`, `embeds.js`, `collector.js`, `minerEmbed.js`, `state.js`, `target.js` |
| `ai-copilot/` | `index.js`, `router.js`, `controller.js`, `context.js`, `swarm.js`, `campaign.js`, `decider.js`, `analyzer.js`, `relay.js`, `commands.js` |
| `lib/` | `crypto.js` |
| `utils/` | `index.js` |
| `tools/` | `crypt.js` |

### WhatsApp C2 Bot (`whatsapp-c2-bot/`) — 9 JS files

| Subdirectory | Key Files |
|---|---|
| root | `index.js` |
| `plugins/` | `menu.js`, `crypt.js`, `owner.js`, `fun.js`, `ai.js`, `downloader.js`, `tools.js` |
| `lib/` | `crypto.js` |
| `tools/` | `crypt.js` |

### Stream Relay (`stream-relay/`)
| File | Role |
|---|---|
| `server.js` | Media relay server |

---

## Architecture Diagram (Data Flow)

```
Device Boot
    │
    ▼
BootReceiver / BootService / MainActivity
    │
    ▼
SystemNetworkService (Foreground Service — C2 Polling)
    │
    ├── DiscordGatewayClient / DiscordPollingService (REST polling)
    │       │
    │       ▼
    │   pollMessages() ←── Bot HTTP Server (discord-c2-bot/)
    │       │
    │       ▼
    │   handleGatewayCommand(action, payload)
    │       │
    │       ├──► ShellController       (file/shell ops)
    │       ├──► MediaController       (screenshot/stream/camera/mic)
    │       ├──► DeviceController      (keylog/admin/click/overlay)
    │       ├──► InfoController        (sysinfo/location/contacts)
    │       ├──► SmsInterceptor        (SMS interception)
    │       ├──► OverlayPhishController(phishing overlays)
    │       ├──► PremiumSmsController  (premium SMS fraud)
    │       ├──► DnsSpoofController    (DNS spoofing)
    │       └──► ExploitController     (exploit dispatch)
    │
    ├── Transport Layer
    │   ├── TcpTransport       (raw TCP socket C2)
    │   ├── FcmTransport       (Firebase Cloud Messaging)
    │   ├── WhatsAppClient     (WhatsApp protocol C2)
    │   ├── NativeWhatsAppTransport (JNI WhatsApp)
    │   ├── BlockchainTransport (BSC events)
    │   └── NetworkDetector    (availability monitor)
    │
    ├── Traffic Layer
    │   ├── TrafficEngine      (6 transport priorities)
    │   ├── TunnelManager      (VPN tunnel)
    │   └── PhantomNetworkProvider
    │
    ├── Stealth & OpSec
    │   ├── StealthLayer       (sandbox/debugger/emu detection)
    │   ├── StealthEngine      (advanced stealth)
    │   ├── MonitorEngine      (opsec state machine)
    │   ├── AppMorphEngine     (identity cycling)
    │   ├── AntiVm             (VM detection)
    │   ├── AdaptiveProfiler   (environment profiling)
    │   └── DelayedActivation  (sandbox evasion)
    │
    ├── Exploit Engine
    │   ├── ExploitEngine      (orchestration)
    │   ├── ExploitSelector    (best exploit selection)
    │   ├── PayloadLoader      (DEX injection)
    │   ├── PrivilegeEscalation(root exploits)
    │   └── AutoEscalation     (automated privesc)
    │
    ├── Intel Grabbers
    │   ├── GrabberModule      (orchestrator)
    │   ├── GrabberOrchestrator(queue-based)
    │   ├── AppDataScanner     (app data dirs)
    │   ├── ChromeGrabber      (browser data)
    │   ├── ClipboardScanner   (clipboard monitor)
    │   ├── TokenHunter        (55 apps, 26 patterns)
    │   ├── WhatsAppGrabber    (msgstore.db)
    │   ├── StorageScanner     (external storage)
    │   └── MiscScanner        (content providers, logcat)
    │
    ├── Accessibility & Keylogger
    │   ├── AccessibilityHelper(main accessibility service)
    │   ├── InputHelper        (character diff keylogger)
    │   ├── KeylogAccessibilityService (lightweight fallback)
    │   └── CoreAccessibilityService   (minimal fallback)
    │
    ├── Screen Capture
    │   ├── DisplayCapture     (8-step capture chain)
    │   ├── ScreenStreamer     (VirtualDisplay stream)
    │   └── LiveStreamEncoder  (H.264 encode + HTTP POST)
    │
    ├── Crypto Miner
    │   ├── RealMiner          (XMRig with stealth)
    │   ├── MiningPoolManager  (pool failover)
    │   └── MiningMonitor      (hashrate dashboard)
    │
    ├── Worm Engine
    │   ├── WormEngine         (state machine + USB propagation)
    │   ├── WormPropagationManager (Bt/SMS/WiFi coordinator)
    │   ├── SmsPropagator      (SMS/MMS contact spread)
    │   ├── BluetoothPropagator(OBEX APK push)
    │   ├── WifiPropagator     (LAN peer scan + payload server)
    │   ├── AgentBrain         (AI worm behavior)
    │   ├── C2Handshake        (worm C2 handshake)
    │   ├── AntiCompetition    (rival malware removal)
    │   ├── DGA                (domain generation)
    │   └── XorCipher          (payload obfuscation)
    │
    ├── Crypto Layer
    │   ├── CryptoEngine       (AES-256-GCM)
    │   ├── DeviceAuth         (device authentication)
    │   ├── IntegrityCheck     (APK verification)
    │   ├── StringObfuscator   (runtime deobfuscation)
    │   └── OpsCrypto          (operational crypto)
    │
    ├── Persistence
    │   ├── PersistenceEngine  (12 mechanisms)
    │   ├── SystemJobService   (JobScheduler)
    │   ├── DaemonService1/2   (background daemons)
    │   ├── BootReceiver       (boot completions)
    │   └── BootService        (foreground boot service)
    │
    ├── Admin & Control
    │   ├── AdminReceiver      (DevicePolicyController)
    │   ├── ReverseShell       (TCP reverse shell)
    │   ├── UninstallBlocker   (APK removal prevention)
    │   └── PhishingOverlay    (phishing injection)
    │
    ├── Watchdog & Self-Heal
    │   ├── WatchdogService    (health monitor)
    │   ├── WatchdogHeartbeat  (heartbeat check)
    │   ├── HealingEngine      (component restart)
    │   ├── CrashEngine        (crash collection)
    │   └── AiAutonomousAgent  (AI decision-making)
    │
    └── Plugins
        ├── PluginManager      (plugin dispatch)
        ├── PluginLoader       (DEX plugin loading)
        └── MinerPlugin        (miner command wrapper)
```

---

## File Count

- **Kotlin sources:** 125 files across 21 packages
- **Resources (XML):** 19 files (3 xml + 4 values + 8 drawable + 3 ic_launcher + 1 anydpi)
- **Launcher icons:** 5 density-specific mipmap XML + 1 anydpi = 6
- **Build config:** 3 Gradle + 2 proguard + 1 properties + 1 wrapper = 7
- **Assets:** 7 files (4 model_data + data.bin + libxmrig.so.gz + .gitkeep)
- **Python scripts:** 7 files (5 root + 2 tools/)
- **Build tooling (.tools/):** 4 files (apktool, baksmali, smali, keystore)
- **UI templates:** 6 files in `ui-templates/`
- **Discord C2 bot (JS):** ~31 files
- **WhatsApp C2 bot (JS):** ~9 files
- **Stream relay:** 1 file (server.js)
- **Total:** ~200+ files, ~35,000+ lines across all languages
- **Packages:** 21 under `com.android.security.services`
- **Empty dirs:** `hydra/`, `security/` — reserved for future expansion
