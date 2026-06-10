---
name: android-api
description: Use when working on Android API 35-37 specific behavior including foreground services, MediaProjection, BAL_BLOCK, permissions, notification channels, virtual displays, and appops. Covers emulator-specific quirks on sdk_gphone16k_x86_64.
---

# Android API Reference (35-37)

## API 37 (Android 16) Quirks
- `screencap` blocked on `sdk_gphone16k_x86_64` — use `DisplayCapture.captureFrame()` via MediaProjection
- MediaProjection token is **single-use** — once `onStop()` fires, only system dialog can re-grant
- Recording privacy chip NOT suppressible on this emulator regardless of `FLAG_SUPPRESS_BACK_GESTURE` or virtual display flags
- BAL_BLOCK enforces: ALL `startActivity()` from `FOREGROUND_SERVICE` state blocked — only notification `PendingIntent` with user tap bypasses
- `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` requires `PROJECT_MEDIA` appop — only valid when app has visible window

## Foreground Services
- FGS type must match BOTH manifest `<service foregroundServiceType="...">` AND `startForeground(type)` parameter
- Background FGS cannot hold `PROJECT_MEDIA` appop
- Safe types for background: `dataSync`, `specialUse`, `location`
- Remove `camera|microphone|mediaProjection` from manifest if service runs in background
- `startForeground()` with wrong type → `IllegalArgumentException` crash

## MediaProjection
- Creation chain: system dialog → `onActivityResult(REQUEST_CODE_SCREEN_CAPTURE, RESULT_OK, data)` → `MediaProjectionManager.getMediaProjection(RESULT_OK, data)`
- Virtual display flags: `PRESENTATION | OWN_CONTENT_ONLY | 0x40 | 0x08` (0x40 = secure content, 0x08 = ROTATES_WITH_CONTENT)
- KeepAlive: acquire/release one `ImageReader` frame every 10s to prevent idle `onStop()`
- Stale callback guard: `if (mediaProjection !== self) return` in `onStop()` prevents corruption
- Re-init: always release old projection before creating new one

## BAL_BLOCK Workarounds
- Notification-based only: `NotificationCompat.Builder` + `PendingIntent.getActivity()` → user taps → system launches intent
- Cooldown per notification type (15s) using `isOnCooldown(id)` for ids 9001-9004
- No `startActivity()` from service context — use `PendingIntent` in notification

## Permissions Runtime
- `requestPermissions()` from Activity context (not service)
- Required: CAMERA, RECORD_AUDIO, READ/WRITE_EXTERNAL_STORAGE, READ_SMS, READ_CONTACTS, READ_CALL_LOG, ACCESS_FINE_LOCATION, READ_PHONE_STATE
- Manifest must declare `<uses-permission>` AND `<uses-permission android:maxSdkVersion="32"/>` for storage on API 33+
- `PROJECT_MEDIA` appop: `adb shell appops set <package> PROJECT_MEDIA foreground`

## AppOps
- `appops set <pkg> PROJECT_MEDIA foreground` — only effective with visible window
- `appops set <pkg> SYSTEM_ALERT_WINDOW allow` — for overlay permission (API 35+)
- `POST_NOTIFICATIONS` — runtime permission on API 33+, grant via `appops set <pkg> POST_NOTIFICATIONS allow`
