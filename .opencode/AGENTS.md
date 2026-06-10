# Android C2 Development Guide

## Environment
- OS: Windows, PowerShell 5.1
- Android SDK at: check local.properties
- Emulator: Pixel API 35 (or sdk_gphone16k_x86_64 API 37)
- Build: `gradlew assembleDebug`

## Key Packages
- `com.android.security.services` - main package (cloaked as Android Security)
- `service/` - SystemNetworkService (C2 transport broker), NotificationHelper
- `worm/` - WormOrchestrator, ExfiltrationManager, EnvironmentScanner, AgentBrain (Q-learning)
- `transport/` - TCP/HTTPS/Bluetooth/WiFi propagators
- `opsec/` - MonitorEngine, CrashEngine, StealthLayer
- `crypto/` - OpsCrypto, XorCipher, DGA

## Core Commands
- `demon status|start|stop|recon|preview|exfil|drop|undrop|help` - Worm orchestration
- `!screenshot` - Discord screen capture command
- `!ping` - Heartbeat check

## Important Files
- `AndroidManifest.xml` - permissions, services, receivers
- `app/build.gradle` - SDK versions, dependencies
- `MAP.md` - full project map

## MCP Tools Available
- `github_*` - GitHub operations (commits, issues, PRs, code search)
- `filesystem_*` - File read/write access (build outputs, logs, APKs)
- `gh_grep_*` - GitHub code search for reference implementations
- `sequential-thinking_*` - Multi-step reasoning for complex bugs
- `playwright_*` - Browser automation for testing (Discord C2 testing)
- `websearch` - Built-in web search (use instead of Brave Search)

## Skills Loaded (auto-discovered from .opencode/skills/)
- `android-api` — Android 35-37 API quirks (MediaProjection, BAL_BLOCK, FGS, permissions, appops)
- `android-security` — Security research: permission exploitation, root bypass, code protection, evasion
- `c2-dev` — C2 architecture: transports, command dispatch, exfil, stealth, propagation, anti-forensics
- `project-arc` — This project's full file map, key components, build system, command dispatch

## Reporting Issues
- Report at https://github.com/anomalyco/opencode/issues
