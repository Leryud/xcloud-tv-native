<p align="center">
  <img src="docs/icon.svg" alt="xcloud-tv-native logo" width="128" height="128" />
</p>

<h1 align="center">xcloud-tv-native</h1>

A zero-WebView, native Kotlin Xbox Cloud Gaming client for low-end Android TV / Google TV sticks — paired with an optional 512 MB headless ARM64 QEMU relay that lets pre-Bluetooth Xbox One controllers (Model 1697) work over Wi-Fi from an Apple Silicon Mac.

> [!NOTE]
> **Why this exists:** Budget 2 GB RAM, 32-bit (`armeabi-v7a`) Android TV sticks often have capable 4K60 hardware H.264 decoders (`c2.amlogic.avc.decoder` with `<Feature name="low-latency" />`), yet browser/WebView-based xCloud apps consume ~550 MB RAM, peg the CPU, and buffer 5–8 video frames (`95–145 ms` decode latency). Dropping Chromium WebView completely and speaking xCloud's WebRTC + binary input protocol natively unlocks hardware low-latency playback on cheap sticks.

## Measured Progression on Real Hardware

Measured on a **Skyworth HP4609** (Android TV 14, 2 GB RAM, 32-bit `armeabi-v7a` Amlogic SoC) streaming *Battlefield 6* at `1920x1080` (~12 Mbps) on Wi-Fi (`0%` packet loss):

| Metric | Chromium WebView Wrapper | Native v1 (`SurfaceViewRenderer` + `LL:ON`) | Native v2 (**Zero-Copy Direct-to-Surface**) |
| --- | --- | --- | --- |
| **Decode Time (`DT`)** | `143.8 ms` (1080p) / `94.9 ms` (720p 5M) | `14.8 ms` (`LL:ON`) | **`6.4 ms`** (`avg 6.35 ms` — **22× faster**) |
| **Total Video Processing Delay** | — | `34.4 ms` | **`11.5 ms`** (sub-16.7 ms single-frame budget) |
| **Frame Rate / Drops** | `~48–55 fps` / `20.1%` drops | `52 fps` / `11.97%` drops | **`59–60 fps` / `0.0%` rolling drops** (4/4,670) |
| **GPU / EGL Blit Threads** | Heavy Chromium GPU | `16.6%` (`EglThread` + `mali-cmar`) | **`0%` — completely eliminated** |
| **App Heap / Memory** | ~557 MB (`291M` + `266M`) | `24.2 MB` Java / `19.4 MB` Native | **`13.5 MB` Java / `16.7 MB` Native** (~52 MB private) |
| **Video Decoder Path** | WebView `<video>` (no `low-latency`) | `HardwareVideoDecoderFactory` + `SurfaceTexture` | **Direct `MediaCodec` → `SurfaceView` HWC** (`ZC+LL`) |
| **TV Sign-In** | Android TV WebView OAuth / OTP traps | Native Microsoft **Device Code OAuth** | Native Microsoft **Device Code OAuth** |
| **Gamepad Rumble** | Browser Gamepad API only | Native `VibratorManager` + ADB-reverse `FF_RUMBLE` | Native `VibratorManager` + ADB-reverse `FF_RUMBLE` |
| **APK Size (`armeabi-v7a`)** | — | ~16 MB | ~16 MB |

## Features

- **Zero WebView & Zero-Copy Direct-to-Surface H.264**: Pure Kotlin + prebuilt native `libwebrtc` (`io.github.webrtc-sdk:android`) paired with a custom async `DirectSurfaceH264Decoder` that binds `MediaCodec` (`c2.amlogic.avc.decoder`) straight to a plain Android `SurfaceView`'s Hardware Composer (HWC) plane — eliminating WebRTC's 1-frame `SurfaceTexture` lock, `EglThread`, and Mali-G31 1080p GLES shader blit completely (with automatic fallback to `AmlogicLowLatencyVideoDecoderFactory` + `SurfaceViewRenderer` on devices without hardware AVC).
- **Decoupled A/V Sync + Zero-Playout-Delay WebRTC**: Separates the remote SDP video `a=msid` sync group from audio so WebRTC never stalls low-latency video waiting for NetEq's audio jitter buffer, alongside verified `WebRTC-ZeroPlayoutDelay` / `WebRTC-ForcePlayoutDelay` field trials.
- **Frictionless TV Auth**: Microsoft Consumer Device Code flow (`microsoft.com/devicelogin`) with automatic silent token refresh and GSSV v5 `ReadyToConnect` MSAL `/connect` support.
- **Fast Low-RAM Library with Search & Favorites**: Uses Xbox Game Pass's lightweight `RemoteLowJade0` hydration endpoint (~20 KB per 50 titles) filtered strictly by per-account `hasEntitlement`, with `RGB_565` 10 MB LRU-cached cover art, instant search, and persistent favorites (`Y` / long-press).
- **Event-Driven Binary Input & Rumble**: Maps Android `KeyEvent` / `MotionEvent` into xCloud's little-endian binary WebRTC `input` DataChannel with 0 ms button dispatch on `THREAD_PRIORITY_URGENT_DISPLAY`, 8 ms analog coalescing, native Android 12+ `VibratorManager` rumble, and a localhost ADB-reverse `FF_RUMBLE` bridge for USB-relayed controllers.
- **Live HUD & Localhost Telemetry Probe**: On-screen `(ZC+LL)` stats pill plus a zero-overhead `127.0.0.1:27191/metrics` HTTP probe (`mac-usb-relay/probe-metrics.sh`) for live decode, processing delay, jitter buffer, thermal, and per-thread CPU profiling over ADB.
- **Companion Mac USB Controller Relay (`mac-usb-relay/`)**: Ultra-lightweight 512 MB Debian 13 ARM64 QEMU VM on Apple Silicon that claims non-HID Xbox GIP USB devices (wired Model 1697 or Xbox Wireless USB Adapter) and relays them to Android TV over Wi-Fi via `scrcpy --gamepad=uhid` (~6–8 ms added latency, no root required on the stick).

## Quick Start: Android TV App

### Prerequisites

- **JDK 17** and **Android SDK API 34** (`platforms;android-34`, `build-tools;34.0.0`)
- An Android TV / Google TV device (Android 11+ / API 30+) with ADB debugging enabled
- An active Xbox Game Pass Ultimate account

### Build & Sideload

```sh
# Universal APK (armeabi-v7a + arm64-v8a)
./gradlew testDebugUnitTest assembleDebug

# Minimal 32-bit stick APK (~16 MB)
./gradlew assembleDebug -Pabi=armeabi-v7a

# Sideload onto your Android TV stick over Wi-Fi
adb connect <tv-ip>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.xcloudtv/.ui.MainActivity
```

### Controls

- **Top bar**: Toggle **`Co-op 2P`** / **`1P`** (local co-op Player 2 support), **`Audio: Projector`** / **`Audio: Mac`** (switches live between TV/projector HDMI and Mac Opus audio via `audio-router.py`), cycle quality presets (**`1080p Fast • 12M`** default for sub-frame `6.4 ms` DT, **`1080p Crisp • 15M`**, **`1080p HQ • 20M`**, **`1440p Max • 25M`**, **`720p Ultra • 8M`**), cycle xCloud **Region**, or **Sign Out**.
- **In-stream menu**: Press **`View + Menu`** (`Select + Start`) together — or **Back** on the TV remote — to open Xbox Guide, toggle the Stats HUD, switch **Audio Output (Projector ↔ Mac)** or **Local Co-op (1P ↔ 2P)** live mid-game, tap **Reconnect Xbox Controller (~6s)** from the couch, request a keyframe, or exit the stream cleanly.

## Quick Start: Optional Mac M1 Xbox USB Relay

If you have a pre-Bluetooth Xbox One controller (Model 1697, Micro-USB) or Microsoft Xbox Wireless USB Adapter and want to relay it from an Apple Silicon Mac to Android TV over Wi-Fi:

```sh
brew install qemu scrcpy

cd mac-usb-relay
./setup-vm.sh                               # Downloads Debian 13 ARM64 generic image & generates SSH key + seed.iso
./start-vm.sh                               # Starts 512 MB headless HVF VM with USB passthrough (keep running)

# In a second terminal:
TV_ADDR=<tv-ip>:5555 ./provision-vm.sh      # Installs xpad/xone + builds latest scrcpy + systemd auto-reconnect service
./ssh-vm.sh "adb pair <tv-ip>:<pair-port> <6-digit-code> && adb connect <tv-ip>:5555"
./ssh-vm.sh "sudo systemctl enable --now scrcpy-gamepad.service"
```

> [!TIP]
> On macOS, set **System Settings → Privacy & Security → Allow accessories to connect → Always** so your Xbox USB device enumerates even when the Mac screen is locked.

### Permanent "It Just Works" Background Service (macOS `launchd`)

Instead of keeping terminal windows open, install the unified `relay-supervisor.py` daemon as a macOS LaunchAgent (`~/Library/LaunchAgents/com.xcloudtv.relay.plist`):

```sh
cd mac-usb-relay
TV_ADDR=<tv-ip>:5555 ./xcloud-relay install-service   # Survives Mac reboots & closing terminals
./xcloud-relay status                                 # Live TV, USB, VM, P2 & Audio status
./xcloud-relay fix-usb                                # Manual 6s USB/VM recycle (also in TV app menu)
./xcloud-relay audio mac                              # Or: ./xcloud-relay audio projector
./xcloud-relay logs                                   # Tail supervisor logs
```

The supervisor watches your TV stick at **0% idle CPU** when the projector is off (automatically putting QEMU to sleep), boots the 512 MB VM in ~6 seconds the moment both TV stick and Xbox USB are ready, auto-recovers from Mac sleep/wake and USB cable bumps with post-boot `-32` verification, and manages Mac Opus audio + Ekipad/Bluetooth Player 2 forwarding automatically.

Optional standalone helpers in `mac-usb-relay/`:
- `TV_ADDR=<tv-ip>:5555 ./probe-metrics.sh` — queries the in-app `127.0.0.1:27191/metrics` telemetry endpoint and per-thread CPU stats over ADB.
- `TV_IP=<tv-ip> ./check-latency.sh` — measures VM→TV Wi-Fi RTT and real-time USB polling Hz/jitter.
- `TV_ADDR=<tv-ip>:5555 ./tv-audio.sh` — standalone low-latency Opus audio stream from Android 11+ TV sticks directly to your Mac.
- `TV_ADDR=<tv-ip>:5555 ./mac-gamepad-relay.sh` — standalone headless macOS HID gamepad relay (Ekipad / Bluetooth Player 2).

## Architecture & Engineering Notes

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the full design rationale, xCloud protocol breakdown, Amlogic Codec2 low-latency findings, and the macOS `libusb` `bConfigurationValue=0` / `guest-reset=false` root-cause analysis.

## Built With AI

This entire project — from live hardware diagnosis on the Skyworth HP4609 stick and macOS USB passthrough debugging to the native Kotlin WebRTC client, binary input serializer, unit tests, and architecture notes — was developed with the help of AI (**Antigravity — Gemini 4 Neon**), guided by human goals, real hardware testing, and iterative feedback.

## Disclaimer & Acknowledgments

> [!WARNING]
> **Unofficial Client & Terms of Use**: This is an **unofficial, independent open-source project** and is not affiliated with, endorsed by, or supported by Microsoft or Xbox. Like other community clients (Greenlight, Better xCloud, XStreaming), third-party clients are unsupported under the Microsoft Services Agreement — use at your own risk. By design, this client:
> - Uses Microsoft's official OAuth Device Code flow (`login.microsoftonline.com`) with all tokens stored strictly locally on your device.
> - Enforces Microsoft's per-account `hasEntitlement` checks (no subscription, region, or DRM bypasses).
> - Sends pure 1:1 manual controller input with no gameplay modification or automation.

Standing on the shoulders of great open-source reverse-engineering and tooling work:
- [unknownskl/greenlight](https://github.com/unknownskl/greenlight), [unknownskl/xal-node](https://github.com/unknownskl/xal-node), and [unknownskl/xbox-xcloud-player](https://github.com/unknownskl/xbox-xcloud-player) for documenting Xbox Live / GSSV v5 signaling and the binary WebRTC input protocol
- [Geocld/XStreaming](https://github.com/Geocld/XStreaming) for Android/Amlogic `MediaCodec` low-latency decoder research
- [Genymobile/scrcpy](https://github.com/Genymobile/scrcpy) for headless UHID gamepad and raw PCM audio forwarding
- [dlundqvist/xone](https://github.com/dlundqvist/xone) for maintained modern Linux Xbox Wireless Adapter drivers

## License

Licensed under the [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE) (`LicenseRef-MITNC-1.0`, from [the-shop/mitnc](https://github.com/the-shop/mitnc)).
