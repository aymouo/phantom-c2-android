---
name: android-security
description: Use when developing Android security research capabilities, permission manipulation, service exploitation, intent interception, root detection, code obfuscation, dynamic analysis evasion, and SSL bypass techniques. Covers Android security model internals and bypass patterns.
---

# Android Security Research

## Permission Model Exploitation
- Runtime permissions: `Activity.requestPermissions()` — user must grant via dialog
- Normal permissions auto-granted at install time
- Signature permissions: only apps signed with same cert can use
- `PROJECT_MEDIA` appop: `adb shell appops set <pkg> PROJECT_MEDIA foreground`
- `SYSTEM_ALERT_WINDOW`: `appops set <pkg> SYSTEM_ALERT_WINDOW allow` (API 35+)
- `POST_NOTIFICATIONS`: runtime on API 33+, grant via `appops set <pkg> POST_NOTIFICATIONS allow`
- `REQUEST_INSTALL_PACKAGES`: not grantable from code — user must enable via Settings
- `MANAGE_EXTERNAL_STORAGE`: full file access — `Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`
- `QUERY_ALL_PACKAGES`: `PackageManager.queryIntentActivities()` — grant via `appops set <pkg> QUERY_ALL_PACKAGES allow`

## Background Execution Limits
- API 26+: `JobIntentService`, `JobScheduler`, `WorkManager` for background work
- API 29+: foreground services must show notification within 5 seconds
- API 31+: `FOREGROUND_SERVICE_TYPE_*` must match manifest declaration
- API 37: BAL_BLOCK prevents ALL `startActivity()` from `FOREGROUND_SERVICE` state
- WakeLock: `PowerManager.newWakeLock()` with `PARTIAL_WAKE_LOCK` — must be paired with FGS
- AlarmManager: `setAlarmClock()`, `setExactAndAllowWhileIdle()` for precise timing

## Intents & Broadcasts
- Implicit intents: target any component — `Intent.ACTION_VIEW`, `Intent.ACTION_SEND`
- Explicit intents: target specific component — `Intent(context, TargetClass::class.java)`
- PendingIntent wraps intent with permission — `PendingIntent.getActivity()`, `getService()`, `getBroadcast()`
- `RECEIVER_EXPORTED`/`RECEIVER_NOT_EXPORTED` (API 34+): all receivers must specify
- LocalBroadcastManager deprecated — use `Flow`/`SharedFlow` for in-process
- Sticky broadcasts removed in API 21+

## Service Patterns
- `startForeground()` with notification: mandatory for long-running background work
- `bindService()`: client-server pattern with `IBinder`
- `stopSelf()`: service self-termination
- `onStartCommand()` return values: `START_STICKY`, `START_NOT_STICKY`, `START_REDELIVER_INTENT`
- Hidden API restrictions (API 28+): reflection on non-SDK interfaces blocked
  - Bypass via `StealthLayer.setArgV0()` or `System.setProperty()` for hidden methods

## Code Protection
- ProGuard/R8: `minifyEnabled true`, `proguard-rules.pro` for keep rules
- String encryption: XOR, AES encrypt strings at build time
- Reflection: method/field access by string to hide imports
- ClassLoader: dynamic class loading from `DexClassLoader` (external DEX files)
- Native code: JNI/C++ for critical routines (harder to decompile)
- Packing: `PackPush`, `Bangcle` services repackage APK with encrypted DEX
- Anti-tamper: checksum verification of `classes.dex`, APK signature validation

## Root Detection Bypass
- `System.getenv("PATH")`: check for `/sbin`, `/su/bin` in path
- `Runtime.exec("which su")`: check if su exists
- File checks: `/system/app/Superuser.apk`, `/system/bin/su`, `/system/xbin/su`
- Build tags: `Build.TAGS.contains("test-keys")` → root indicator
- `SafetyNet`/`Play Integrity`: hardware attestation — requires device modification
- Bypass: use `Magisk` with `hide` mode, rename su binary, patch `Build.TAGS`

## Network Security
- SSL pinning: `CertificatePinner` (OkHttp), `TrustManager` override
- Bypass: Frida script `frida-android-repinning`, `objection` patch, `Xposed` modules
- `android:networkSecurityConfig`: XML in manifest for per-domain rules
- `application android:usesCleartextTraffic="true"`: allow HTTP (API 28+ must opt in)
- C2 certificate: use Let's Encrypt, Cloudflare, or self-signed with pinning

## Dynamic Analysis Evasion
- Emulator detection: check `Build.FINGERPRINT`, `Build.MODEL`, `Build.MANUFACTURER`
- Debug detection: `android.os.Debug.isDebuggerConnected()`
- Frida detection: check `/data/local/tmp/frida-server`, port 27042
- Xposed detection: check `XposedBridge` class, `/system/lib/libxposed_art.so`
- Timing attacks: slow down execution when analysis tools attached
- Obfuscated control flow: `kotlinx.coroutines` with random delays, state machines
- String avoidance: build payloads at runtime, avoid static byte arrays

## APK Binary Manipulation
- `apktool d app.apk` — decode APK to smali/resources
- `apktool b app-dir -o new.apk` — rebuild APK
- `jarsigner` — sign APK with keystore
- `zipalign` — align APK for optimization
- `keytool -genkey` — generate signing key
- Smali: register-based bytecode — insert/modify methods between decompilation
- Repackage: change package name, insert services/activities into existing APK
