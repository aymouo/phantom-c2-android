---
name: project-arc
description: Use when working on the Android C2 project structure, build system, key files, command dispatch, Discord gateway, worm orchestration, and transport layers. Covers package locations, build commands, and architecture decisions.
---

# Project Architecture — Phantom C2 Android

## Build
- `gradlew assembleDebug` — compile APK
- `gradlew lint` — static analysis
- APK output: `app/build/outputs/apk/debug/app-debug.apk`
- Package: `com.android.security.services`
- SDK: targetSdk 35, minSdk 28, compileSdk 35

## Key Files
- `AndroidManifest.xml` — permissions, services, receivers, activity declarations
- `app/build.gradle` — dependencies, SDK versions, build config
- `MAP.md` — full project map (125 files, 21 packages)

## Core Components

### C2 Transport (`transport/`)
| Class | Protocol |
|---|---|
| `TcpTransport.kt` | Raw TCP with ACK (w/test server) |
| `HttpsTransport.kt` | HTTPS polling |
| `DiscordTransport.kt` | Discord gateway (websocket) — main C2 channel |

### Services (`service/`)
- `SystemNetworkService.kt` — FGS broker, command dispatch, notification helpers
- `NotificationHelper.kt` — all notification display, cooldown (ids 9001-9004)
- `ScreenCaptureService.kt` — MediaProjection lifecycle, stale callback guard

### Worm (`worm/`)
- `WormOrchestrator.kt` — DΞMON1 (Infector) + DΞMON2 (Controller) nuclei
- `ExfiltrationManager.kt` — encrypted exfil, value filter, nonce, drop state
- `EnvironmentScanner.kt` — fullScan(), high-value package detection
- `GrabberQueue.kt` — queued grab storage, flush, count
- `AgentBrain.kt` — Q-learning propagation strategy engine
- `WormEngine.kt` — propagation coordinator (SMS/Bluetooth/WiFi/USB)
- `BluetoothPropagator.kt` — Bluetooth device discovery + payload push
- `WifiPropagator.kt` — HTTP server serving APK, ICMP subnet scan
- `WormPropagationManager.kt` — isRunning() guard, duplicate coroutine prevention

### OPSEC (`opsec/`)
- `MonitorEngine.kt` — runtime monitoring, kill-switch
- `CrashEngine.kt` — crash handling and recovery
- `StealthLayer.kt` — process hiding, hidden API access

### Crypto (`crypto/`)
- `OpsCrypto.kt` — AES encryption for exfil
- `XorCipher.kt` — XOR obfuscation
- `DGA.kt` — domain generation algorithm

### Display
- `DisplayCapture.kt` — MediaProjection wrapper, virtual display, KeepAlive thread
- `ScreenCaptureActivity.kt` — receives system dialog result via notification PendingIntent

### UI
- `MainActivity.kt` — launcher, runtime permission requests, 300ms delay

## Command Dispatch (SystemNetworkService.kt ~line 1089)
- `!screenshot` → `MediaController.handleScreenshot()`
- `!ping` → heartbeat response
- `demon <action>` → `WormOrchestrator.handleCommand()`
  - `demon status` — nuclei status, resurrection state
  - `demon recon` — DΞMON1 triggers EnvironmentScanner.fullScan()
  - `demon preview [N]` — show first N high-value packages
  - `demon exfil` — DΞMON2 triggers ExfiltrationManager.autoExfil()
  - `demon drop` — set dropped=true (skip exfil)
  - `demon undrop` — clear dropped state
  - `demon start|stop` — start/stop worm nuclei

## Key Architecture Decisions
- No WorkManager — AlarmManager + coroutines (less detectable)
- Notification-based BAL_BLOCK bypass — all permission flows via PendingIntent
- Persistent virtual display — prevents MediaProjection idle kill (trade-off: privacy chip stays)
- Identity check in onStop() — prevents stale projection callback corruption
- Value-based exfil filter — <1KB + zero high-value items → skip
- Resurrection chain — DΞMON1 and DΞMON2 revive each other every 45s
