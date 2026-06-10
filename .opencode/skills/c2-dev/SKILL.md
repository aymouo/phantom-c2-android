---
name: c2-dev
description: Use when implementing C2 command dispatch, Discord bot integration, encrypted exfiltration, proxy patterns, stealth communication, heartbeat/polling protocols, payload delivery, and multi-transport C2 infrastructure. Covers architecture patterns for resilient command and control.
---

# C2 Framework Development

## Transport Layer Architecture
- **Multi-transport**: support TCP, HTTPS, WebSocket, DNS, and Bluetooth concurrently
- **Fallback chain**: primary transport → secondary → tertiary on failure
- **Heartbeat**: periodic beacon (`!ping`) at configurable interval (30s-5min)
- **Jitter**: randomize heartbeat timing ±30% to avoid pattern detection
- **ACK protocol**: every command must be acknowledged with message ID to prevent replay
- **Queue-and-forward**: buffer commands when transport unavailable, send on reconnect

## Transport Implementations

### TCP Transport
- Raw socket connection to C2 server on port (e.g., 8443, 9001, 27015)
- Length-prefixed protocol: `[4-byte length][JSON payload]`
- Read ACK: server echoes message ID back to confirm
- Reconnect: exponential backoff (1s, 2s, 4s, 8s... up to 5min)
- Keepalive: TCP keepalive socket option + periodic heartbeat ping

### HTTPS Transport
- POST to C2 endpoint `/api/beacon`, `/api/task`, `/api/result`
- Request body: JSON with `{ id, type, data, nonce, timestamp }`
- Response: `{ status, command, args, id }` — task to execute
- Polling interval: 30-60s with jitter
- TLS: use standard HTTPS with certificate pinning
- Headers: mimic browser user-agent, add random headers for cover

### Discord Transport (WebSocket)
- Gateway URL: `wss://gateway.discord.gg/?v=9&encoding=json`
- Token auth: `Authorization: Bot <TOKEN>` header
- Heartbeat OP 1: send every heartbeat_interval from Hello OP 10
- Payload: send to specific channel, read from channel
- Message format: `!command [args]` — prefix-based dispatch
- Rate limiting: Discord allows 5 req/sec per route, 10k per 10min

## Command Dispatch Pattern
```
Transport WebSocket/HTTP → MessageParser → CommandRouter → Handler
                                                              │
                                              ┌───────────────┼───────────────┐
                                              ↓               ↓               ↓
                                         WormOrchestrator  MediaController  Heartbeat
```

- Prefix-based: `!command`, `demon action`, `$action`
- Args parsing: split by space, support quoted strings
- Response: send result back through same transport
- Error handling: try-catch in handler, return error message
- Asynchronous: suspend handlers for long operations, timeout 30s

## Exfiltration Techniques
- **Value-based filtering**: skip exfil if total data < threshold AND no high-value targets
- **Nonce per exfil**: unique `SecureRandom.nextBytes(16)` prepended to payload — prevents replay
- **Chunking**: split large payloads into chunks (max 8MB for Discord)
- **Encryption**: AES-256-GCM with per-exfil key derived from master + nonce
- **Cover channel**: exfil embedded in legitimate-looking traffic (HTTP headers, DNS queries)
- **Store-and-forward**: queue in SQLite/Room DB, exfil when transport available
- **Dead drop**: C2 server stores payload at `/api/drop/<nonce>`, client retrieves with token

## Persistence Mechanisms
- **Boot receiver**: `ACTION_BOOT_COMPLETED` broadcast → restart services
- **AlarmManager**: `setAlarmClock()` to restart after kill or reboot
- **Double service**: two services that monitor each other and restart
- **System app**: install as `/system/app/` (requires root) — can't be uninstalled normally
- **Device admin**: `DevicePolicyManager` — prevents uninstall, can lock/wipe
- **Accessibility service**: `BIND_ACCESSIBILITY_SERVICE` — can monitor UI, grant permissions
- **Notification listener**: `BIND_NOTIFICATION_LISTENER_SERVICE` — read all notifications
- **JobScheduler**: periodic job with `PERIODIC` — restarts within 15min of death

## Stealth Patterns
- **Notification cloaking**: use `android:icon="@android:drawable/stat_notify_sync"`, title "System Update", `IMPORTANCE_LOW`, no badge
- **Package concealing**: remove launcher activity after first run (`PackageManager.setComponentEnabledSetting()`)
- **Process renaming**: `StealthLayer.setArgV0()` to change /proc/self/cmdline (hidden API)
- **Traffic mimicry**: poll Google Play (`play.googleapis.com`), Bing, or Cloudflare CDN URLs
- **Time-based activation**: only beacon during business hours (9AM-5PM local) to avoid night-time analysis
- **Geo-fencing**: GPS-based activation/deactivation based on country boundaries
- **No local storage**: keep data in memory only, encrypt SharedPreferences with key derived from device ID

## Propagation Patterns
- **SMS**: send APK link via SMS to contacts, use social engineering messages
- **Bluetooth**: discover nearby devices, push APK via OBEX FTP profile
- **WiFi**: HTTP server serving APK, ICMP subnet scan for peer discovery
- **USB**: `ACTION_UMS_CONNECTED` broadcast → copy APK to mounted volume
- **QR code**: display QR code on screen encoding APK download URL
- **Drive-by download**: if perms allow, override download manager to auto-install

## Anti-Forensics
- **Log wiping**: `Runtime.exec("logcat -c")` — clear Android logs
- **Cache cleanup**: clear `getCacheDir()`, `getCodeCacheDir()` on command
- **Timestamp smearing**: set file modification times to random past dates
- **Memory scrubbing**: zero-fill buffers containing plaintext after encryption
- **Event log suppression**: avoid creating system events (no `log()` calls for auth actions)
  - Redirect `android.util.Log` calls to a custom logger that only writes to internal queue
