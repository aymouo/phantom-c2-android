# PHANTOM C2 — Android Implant Architecture Map

> **Package:** `com.android.security.services`  
> **Disguise:** "Security Services" (VPN-style)  
> **C2 Protocol:** Discord REST polling + optional WebSocket  
> **Min/Target SDK:** 26 / 35  
> **Build:** Kotlin 2.1.0, AGP 8.7.3, R8 obfuscated

---

## 1. Entry Points

| File | Role |
|---|---|
| `SecurityApp.kt` | `Application` — crash handler → writes `crash_reports/` |
| `MainActivity.kt` | Launcher `Activity` — requests 12 permissions (2 groups) → starts `SystemNetworkService` → finishes |

---

## 2. Activities (Disguise Proxy)

| File | Theme | Purpose |
|---|---|---|
| `PermissionBridge.kt` | Translucent | Maps 11 human-readable keys → `Manifest.permission.*` system dialog |
| `ScreenCaptureActivity.kt` | Translucent | Launches `createScreenCaptureIntent()` → feeds `DisplayCapture.setProjection()` |

---

## 3. Core C2 Service + Controllers

### `SystemNetworkService.kt` (Legacy Monolith — Still Active)

- **Lifecycle:** `onCreate` → foreground wake lock → creates `NetworkManager`, `DiscordGatewayClient`, 4 controllers, screen-request receiver
- **`handleGatewayCommand(action, payload)`** dispatches to controllers
- Contains **duplicated legacy methods**: `takePhoto`, `getLocation`, `getContacts`, `getSms`, `getCallLog`, `recordAudio`, `getClipboard`, `findPackageByName`

### Controller Layer — Modular Dispatch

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

### `CoreAccessibilityService.kt` — Minimal fallback service

---

## 5. Device Admin

### `AdminReceiver.kt` — DevicePolicyController

- **Policies:** `limit-password`, `watch-login`, `reset-password`, `force-lock`, `wipe-data`, `expire-password`, `encrypted-storage`, `disable-camera`, `disable-keyguard-features`
- **Methods:** `lockScreen()`, `wipeDevice()` (DATA_WIPE + WIPE_EXTERNAL_STORAGE), `disableCamera()`

---

## 6. Boot & Persistence

| File | Mechanism |
|---|---|
| `BootReceiver.kt` | `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `AOS_REVIVE` → starts `SystemNetworkService` |
| `BootService.kt` | Foreground service (ID 7777) → inits `CoreService` + all engines |
| `AppInitializer.kt` | Legacy: `BootReceiver` + `PackageReplacedReceiver` inner classes |
| `PersistenceEngine.kt` | 12 mechanisms: SYSTEM_PRIV_APP, MAGISK_MODULE, RECOVERY_HOOK, INIT_SCRIPT, SELINUX_POLICY, JOB_SCHEDULER, ALARM_BOOT, ACCESSIBILITY, DEVICE_ADMIN, PROPERTY_TRIGGER, DUAL_APK |
| `SystemJobService.kt` | `JobService` — reschedules itself |

---

## 7. Plugin System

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

---

## 8. Gateway / Transport

### `DiscordGatewayClient.kt` — Primary C2 Bridge

- **Architecture:** REST polling to bot HTTP server (NOT direct Discord WS)
- **Flow:** `pollMessages()` GET → parse commands → `onCommand(action, payload)` → process → `processQueuedMessage()` POST to webhook
- **Message queue:** `Channel<QueuedMessage>` (1000 cap) with 5 retries
- **Heartbeat:** random 5–10 min interval → sends `:heartbeat:` embed with IP, uptime, model
- **State persistence:** `channelId`, `guildId`, `sessionId`, `seq` in `SharedPreferences`
- **Offline queue:** stores commands in prefs → replays on reconnect
- **Large output chunking:** respects code block boundaries, URL safety

### `DiscordConfig.kt` — Token Obfuscation

- XOR-encrypted 70-byte token + 16-byte key → `BOT_TOKEN` (lazy decoded)
- `GATEWAY_URL`, `INTENTS = 33281`, `CHANNEL_PREFIX = "device-"`, `GUILD_ID`

### `GatewayWebSocket.kt` — Direct Discord WS (unused, REST active)

- Full v10 protocol: identify, resume, heartbeat, reconnection, fatal close codes
- Interface: `Callbacks(onStatus, onDispatch, onConnected, onDisconnected, ...)`

### `TrafficEngine.kt` — Multi-Transport Layer

- 6 transports (priority order): `DOMAIN_FRONTING(10)` → `IPFS_RELAY(8)` → `BLOCKCHAIN(6)` → `DIRECT_HTTPS(4)` → `WEBSOCKET(2)` → `DNS_TUNNEL(1)`
- **Domain fronting:** CDN (CloudFront), JA3 fingerprint spoofing
- **IPFS:** Pub/sub relay
- **Blockchain:** BSC smart contract events
- Data: `Message(channelId, content, transportUsed, timestamp)`

### `GatewayClient.kt` — Stub

---

## 9. Security / Stealth

### `StealthLayer.kt` — Detection & Evasion

| Check | Method |
|---|---|
| Sandbox | Build props, /proc/self/status, known models |
| Debugger | TracerPid from /proc/self/status |
| Emulator | ro.kernel.qemu, Build.RADIO, tty devices |
| Root | SU binary paths (8 locations), test-keys, build tags |
| Frida | /proc/self/maps scanning, pipe detection |
| Analysis | Play Protect, USB debugging, mock location |

### `MonitorEngine.kt` — OpSec State Machine

- **States:** `NORMAL` → `STEALTH` → `PARANOID` → `DORMANT` → `DEAD`
- **Transitions:** Based on `dangerScore` (0.0–1.0+) from `EnvironmentProfile`
- **DORMANT** = no heartbeat, no actions. **DEAD** = `killProcesses()`
- Scale: `DORMANT` uses ~0 heartbeat, `NORMAL` uses 5–10min

### `AppMorphEngine.kt` — Identity Cycling

- 15 identities (System Update, WiFi Service, Battery Stats, Device Care, etc.)
- Cycles every 5 minutes: recreates notification channel, updates notification, changes process name

### `CryptoLayer.kt` / `CryptoEngine.kt`

- AES-256-GCM with device-derived PBKDF2 key (10000 iterations)
- SHA-256 hashing, XOR encryption utility

---

## 10. Intel Grabber

### `GrabberModule.kt` — Orchestrator

- Targets: `all`, `browser`, `messenger`, `tokens`, `wallets`, `files`, `clipboard`, `banks`, `whatsapp`, `chrome`, `docs`
- Deep mode → ZIP archive in cache dir

### Scanner Files

| File | Target |
|---|---|
| `AppDataScanner.kt` | App internal + external data dirs |
| `ChromeGrabber.kt` | Chrome history, passwords (SQLite), cookies |
| `ClipboardScanner.kt` | Clipboard content → CLIPBOARD_KEYWORDS match |
| `MiscScanner.kt` | Content providers (100 rows/TSV), logcat (500 lines), backups |
| `StorageScanner.kt` | External storage: sensitive files + documents |
| `TokenHunter.kt` | SharedPreferences XML + SQLite across 55 apps → 26 token patterns |
| `WhatsAppGrabber.kt` | msgstore.db → per-contact chat files → media scan |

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

## 11. Crypto Miner

### `RealMiner.kt` — XMRig with Stealth

- **Binary:** XOR-encrypted in `data.bin` + AES-encrypted chunks in `model_data_*.bin` → decrypted with `MinerConfig.MINER_AES_KEY`
- **Process stealth:** 13 decoy names, periodic PID renaming, nohup wrapper, secure delete
- **Battery-aware:** Pauses at 15%, resumes at 35%, minimum 25% to start
- **Adaptive polling:** 30–90s, rename every 3–10min

### `MiningPoolManager.kt` — Pool Failover

- 2 default pools (supportxmr.com, minexmr.com)
- Auto-failover with latency testing

### `MiningMonitor.kt` — Stats Dashboard

- Regex-parses XMRig output for hashrate/shares
- Thermal zone temps, battery, CPU usage from /proc/stat
- `formatDashboard()` with hashrate bar

---

## 12. Screen Capture

### `DisplayCapture.kt` — Capture Chain

1. Accessibility screenshot (Android 14+)
2. MediaProjection VirtualDisplay + ImageReader
3. `screencap -p` → sdcard
4. `screencap -p` → cache
5. `screencap -p` pipe
6. `su -c screencap -p` (root)
7. `screencap -p` → /data/local/tmp/
8. Failure callback

- **Stream:** VirtualDisplay at 480px (aspect-ratio-maintained), ImageReader RGBA_8888

### `LiveStreamEncoder.kt` — H.264 Stream

- MediaCodec encoder, 480×360 @ 30fps, 1Mbps
- HTTP POST to bot server

### `AnimatedGifEncoder.kt` — GIF Encoder

- LZW compression, palette-based

---

## 13. Update & Config

### `UpdateManager.kt`

- Status: `NONE → CHECKING → DOWNLOADING → DOWNLOADED → INSTALLING → INSTALLED → FAILED`
- Install methods: root `pm install` → accessibility auto-click → SAF intent

### `ConfigManager.kt`

- Remote feature toggles: 27 commands, 6 settings, 4 features
- `isCommandEnabled(cmd)`, `getSetting(key, default)`

---

## 14. Utilities

| File | Role |
|---|---|
| `ShellExec.kt` | Reflective `Runtime.exec()` bypass |
| `NotificationHelper.kt` | Rotating disguise notification (ID 1337) |
| `NotifService.kt` | `NotificationListenerService` — captures `CapturedNotif(pkg, title, text, time)` |
| `NetworkManager.kt` | `ConnectivityManager.NetworkCallback` — `register()/unregister()` |
| `AdvancedFeatures.kt` | WiFi passwords (`/data/misc/wifi/*.conf`), network scan, sysinfo |

---

## 15. Assets

| File | Purpose |
|---|---|
| `data.bin` | XOR-encrypted XMRig binary |
| `libxmrig.so.gz` | GZipped XMRig shared lib (fallback) |
| `model_data_[0-3].bin` | AES-encrypted XMRig chunks |
| `libnativebridge.so` (JNI) | Prebuilt arm64-v8a native lib |
| `librust_agent.so` (JNI) | Prebuilt arm64-v8a native lib |

---

## 16. AndroidManifest — Registered Components

| Component | Type | Permission/Intent |
|---|---|---|
| `MainActivity` | Activity (LAUNCHER) | `MAIN`/`LAUNCHER` |
| `ScreenCaptureActivity` | Activity (Translucent) | - |
| `PermissionBridge` | Activity (Translucent) | - |
| `SystemNetworkService` | Service (Foreground) | `dataSync|specialUse` |
| `NotifService` | Service | `BIND_NOTIFICATION_LISTENER_SERVICE` |
| `AccessibilityHelper` | Service | `BIND_ACCESSIBILITY_SERVICE` |
| `SystemJobService` | Service | `BIND_JOB_SERVICE` |
| `AdminReceiver` | Receiver | `BIND_DEVICE_ADMIN` |
| `AppInitializer$BootReceiver` | Receiver | `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED` |
| `AppInitializer$PackageReplacedReceiver` | Receiver | `MY_PACKAGE_REPLACED` |
| `FileProvider` | Provider | `androidx.core.content.FileProvider` |

**21 permissions:** INTERNET, CAMERA, MIC, SMS, CONTACTS, LOCATION, STORAGE, PHONE_STATE, ADMIN, etc.

---

## 17. Resources

| Path | Contents |
|---|---|
| `res/values/strings.xml` | "Security Services" label, VPN connection strings, 10 fake server names/IPs |
| `res/values/colors.xml` | Cyber theme: `#0A0A1A` background, `#00E5FF` accent, `#00FF88` green |
| `res/values/themes.xml` | `Theme.SecurityServices` = `Material.NoActionBar`, dark |
| `res/xml/device_admin.xml` | 9 DPM policies |
| `res/xml/file_paths.xml` | FileProvider paths |
| `res/drawable/` | Shield icon, VPN-style buttons, rings, cards |

---

## 18. Build System

| File | Key |
|---|---|
| `build.gradle` (root) | AGP 8.7.3, Kotlin 2.1.0, Compose + Serialization plugins |
| `app/build.gradle` | Min 26 / Target 35, R8 minify, release.keystore, version `2.42.yyMMdd` |
| `proguard-rules.pro` | 5 passes, keep all manifest components + plugins + OkHttp/Ktor/BC/AndroidX |
| `gradle.properties` | 2048m heap, AndroidX, official style |

---

## 19. UI Disguise Templates (6 themes)

| Template | Disguise |
|---|---|
| `vpn_ui.kt` | "SecureVPN" — toggle, server list (10), speed gauge |
| `movie_ui.kt` | "StreamFlix" — Netflix-style rows, hero, categories |
| `weather_ui.kt` | "Weather" — conditions, 7-day forecast, radar |
| `settings_ui.kt` | "Settings" — search, categorized (WiFi, Display, Security, Developer) |
| `filemanager_ui.kt` | "File Manager" — dual-pane, types, recent |
| `music_ui.kt` | "SoundWave" — album art, equalizer visualization |

---

## 20. Python Toolchain

| Script | Role |
|---|---|
| `mixer.py` (723L) | 8 build presets, 6 UI templates, C2 config injection |
| `mixer_injector.py` | APK injection |
| `mixer_c2_config.py` | C2 config generation |
| `encrypt_miner.py` | XOR-encrypt XMRig binary |
| `prepare_miner.py` | Miner binary prep |

---

## Architecture Diagram (Data Flow)

```
Device Boot
    │
    ▼
BootReceiver / MainActivity
    │
    ▼
SystemNetworkService (Foreground Service)
    │
    ├── DiscordGatewayClient (REST polling)
    │       │
    │       ▼
    │   pollMessages() ←── Bot HTTP Server
    │       │
    │       ▼
    │   handleGatewayCommand(action, payload)
    │       │
    │       ├──► ShellController  (file/shell ops)
    │       ├──► MediaController  (screenshot/stream/camera/mic)
    │       ├──► DeviceController (keylog/admin/click/overlay)
    │       └──► InfoController   (sysinfo/location/contacts/etc.)
    │
    ├── DisplayCapture  (screen capture chain)
    ├── InputHelper     (keylogger via AccessibilityEvent)
    ├── AccessibilityHelper (accessibility service)
    ├── AdminReceiver   (device admin)
    ├── RealMiner       (XMRig process miner)
    ├── GrabberModule   (intel ZIP archive)
    └── NetworkManager  (connectivity tracking)
```

---

## File Count

- **Kotlin sources:** 57 files
- **Resources (XML):** 18 files
- **Build config:** 4 Gradle + 3 proguard + 1 properties = 8
- **Assets:** 7 files
- **Python scripts:** 5 files
- **UI templates:** 6 files
- **Discord bot (JS):** ~20 files (separate repo)
- **Total:** ~100+ files, ~22,000+ lines across all languages
- **Packages:** 19 under `com.android.security.services`
