<p align="center">
  <img src="docs/icon.svg" alt="xcloud-tv-native logo" width="128" height="128" />
</p>

<h1 align="center">xcloud-tv-native</h1>

A zero-WebView, native Kotlin Xbox Cloud Gaming client for low-end Android TV / Google TV sticks — paired with an optional 512 MB headless ARM64 QEMU relay that lets pre-Bluetooth Xbox One controllers (Model 1697) work over Wi-Fi from an Apple Silicon Mac.

> [!NOTE]
> **Why this exists:** Budget 2 GB RAM, 32-bit (`armeabi-v7a`) Android TV sticks often have capable 4K60 hardware H.264 decoders (`c2.amlogic.avc.decoder` with `<Feature name="low-latency" />`), yet browser/WebView-based xCloud apps consume ~550 MB RAM, peg the CPU, and buffer 5–8 video frames (`95–145 ms` decode latency). Dropping Chromium WebView completely and speaking xCloud's WebRTC + binary input protocol natively unlocks hardware low-latency playback on cheap sticks.

## Measured Baseline vs. Native Architecture

Measured on a **Skyworth HP4609** (Android TV 14, 2 GB RAM, 32-bit `armeabi-v7a` Amlogic SoC) streaming *Battlefield 6* on the same Wi-Fi network (`PING 32–40 ms`, `0%` packet loss):

| Metric | Chromium WebView Wrapper | `xcloud-tv-native` |
| --- | --- | --- |
| **Decode Time (`DT`)** | `143.8 ms` (1080p) / `94.9 ms` (720p 5M) | **`~13 ms`** (10× faster, `LL:ON`) |
| **App + Renderer RAM** | ~557 MB (`291M` + `266M`) | ~55 MB private (~171 MB RSS incl. shared libs) |
| **Stick CPU Headroom** | 5–9% idle (pegged) | ~65% idle |
| **Video Decoder Path** | WebView `<video>` (no `low-latency` flag) | Direct `HardwareVideoDecoderFactory` + `KEY_LOW_LATENCY=1` + `vendor.amlogic.lowlatency.mode=1` |
| **TV Sign-In** | Android TV WebView OAuth / OTP focus traps | Native Microsoft **Device Code OAuth** (approve on phone/Mac browser) |
| **Gamepad Rumble** | Browser Gamepad API only | Native Android 12+ `VibratorManager` + ADB-reverse `FF_RUMBLE` bridge for `mac-usb-relay` |
| **APK Size (`armeabi-v7a`)** | — | ~16 MB |

## Features

- **Zero WebView**: Pure Kotlin + prebuilt native `libwebrtc` (`io.github.webrtc-sdk:android`) rendering straight onto a hardware `SurfaceViewRenderer`.
- **Amlogic & Android 11+ Low-Latency `MediaCodec` Hook**: Wraps `HardwareVideoDecoderFactory` directly (bypassing `VideoDecoderFallback`) to inject `KEY_LOW_LATENCY=1`, `KEY_PRIORITY=0`, `KEY_OPERATING_RATE=0x7FFF`, and `vendor.amlogic.lowlatency.mode=1` into `MediaFormat`.
- **Frictionless TV Auth**: Microsoft Consumer Device Code flow (`microsoft.com/devicelogin`) with automatic silent token refresh and GSSV v5 `ReadyToConnect` MSAL `/connect` support.
- **Fast Low-RAM Library**: Uses Xbox Game Pass's lightweight `RemoteLowJade0` hydration endpoint (~20 KB per 50 titles instead of 10 MB DisplayCatalog blobs) with `RGB_565` 10 MB LRU-cached cover art and recently played games pinned first.
- **Native Binary Input Channel**: Maps Android `KeyEvent` / `MotionEvent` directly into xCloud's little-endian binary WebRTC `input` DataChannel with configurable inner deadzone and a `View + Menu` (Select + Start) in-stream menu chord.
- **Live Telemetry HUD**: Real-time decoder name, `LL:ON/OFF` indicator, resolution, decode time (`DT`), `FPS`, `PING`, bitrate, and frame loss.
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

- **Top bar**: Toggle **`1080p • 12M`** / **`720p • 8M`**, cycle xCloud **Region**, or **Sign Out**.
- **In-stream menu**: Press **`View + Menu`** (`Select + Start`) together — or **Back** on the TV remote — to toggle the HUD, request a keyframe, or exit the stream cleanly.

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

Optional companion helpers in `mac-usb-relay/`:
- `TV_IP=<tv-ip> ./check-latency.sh` — measures VM→TV Wi-Fi RTT and real-time USB polling Hz/jitter.
- `TV_ADDR=<tv-ip>:5555 ./tv-audio.sh` — streams uncompressed raw PCM audio from Android 11+ TV sticks to your Mac with zero CPU audio encoding on the stick.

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
