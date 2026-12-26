# Architecture & Engineering Notes

This document captures the **goals, root-cause diagnostics, and architectural decisions** behind `xcloud-tv-native` and its `mac-usb-relay` companion — because *why* each layer is shaped this way is often more useful than the code alone.

> **Development note:** This project was developed with the help of AI (**Antigravity — Gemini 4 Neon**) in an iterative, test-on-real-hardware workflow — proving how AI can make low-level systems engineering (Android `MediaCodec`, WebRTC binary protocols, QEMU USB passthrough) accessible to solve real everyday hardware limits.

---

## 1. The Core Idea: Make Cheap Hardware Punch Above Its Weight

Cloud gaming promises AAA games on a $30 streaming stick and whatever controller you already own. In practice, two artificial software walls get in the way:

1. **The WebView Wall on Budget Android TV Sticks**: Most xCloud TV clients wrap `xbox.com/play` inside Chromium WebView. On a 2 GB RAM, 32-bit ARM (`armeabi-v7a`) stick, Chromium alone consumes ~550 MB RAM, pegs the CPU, and drops into a high-latency hardware decode queue (`95–145 ms` decode time), making fast games feel sluggish even on great Wi-Fi.
2. **The Non-Bluetooth Controller Wall on Apple Silicon**: Millions of perfectly good Xbox One controllers (Model 1697, pre-Bluetooth) speak Microsoft's proprietary USB GIP protocol (`bDeviceClass=0xff`, vendor `0x045e`). macOS has no native wired GIP driver, and Apple's `Virtualization.framework` (OrbStack, Lima `vz`, UTM Apple Virt) cannot pass raw non-HID USB devices into a Linux guest.

Both walls are pure software problems — the underlying silicon is already fast enough.

---

## 2. End-to-End System Architecture

```mermaid
flowchart LR
    subgraph Mac["Optional: Apple Silicon Mac Host"]
        Pad["Xbox One 1697 (USB GIP)\nor Wireless USB Adapter"] --> Pre["libusb pre-init\nset_configuration(1)"]
        Pre --> QEMU["QEMU ARM64 HVF VM\n512 MB RAM, guest-reset=false\nxpad / xone_dongle"]
        QEMU --> Scrcpy["scrcpy --no-video --no-audio\n--gamepad=uhid (SDL3 dummy)"]
    end

    subgraph Stick["Android TV Stick (Android 11+, e.g. 2 GB Amlogic armeabi-v7a)"]
        UHID["/dev/uhid Virtual Gamepad\n(or native BT/USB pad)"] --> Input["GamepadInputHandler\nonKeyDown / onGenericMotionEvent"]
        Input --> Ser["InputPacketSerializer\nLittle-endian binary (38B/frame)"]
        Ser --> DC["WebRTC DataChannels\ninput (1.0) / control (controlV1) / message (messageV1)"]
        DC <--> Cloud["Xbox Cloud Gaming\nGSSV v5 WebRTC"]
        Cloud --> PC["libwebrtc PeerConnection\n(armeabi-v7a / arm64-v8a)"]
        PC --> Dec["DirectSurfaceH264Decoder (async URGENT_DISPLAY)\nc2.amlogic.avc.decoder\nlow-latency=1, priority=0, operating-rate=0x7FFF"]
        Dec --> Surf["Zero-Copy Plain SurfaceView (HWC Plane)\nNo EglBase / No SurfaceTexture / No GPU Blit"]
        PC --> Aud["JavaAudioDeviceModule\nUSAGE_GAME + LowLatency"]
    end

    Scrcpy -- "ADB over Wi-Fi (~3.8 ms one-way)" --> UHID
```

---

## 3. Android TV Native Client: Key Findings & Decisions

### A. Diagnosing Why WebView Was Slow (`94.9–143.8 ms` DT)
Live inspection on a Skyworth HP4609 (2 GB RAM, Android TV 14, `armeabi-v7a` Amlogic) during *Battlefield 6* revealed:
- Network was healthy (`PING 32–40 ms`, `0%` packet loss).
- Yet `com.redphx.betterxc` + `webview:sandboxed_process0` consumed **557 MB RAM** (pushing the stick into 462 MB of swap) and **148–238% CPU**, with `DT = 143.8 ms` at 1080p (`20.1%` frame loss) and `DT = 94.9 ms` even at 720p / 5 Mbps with 40% idle CPU.
- Inspecting `/vendor/etc/media_codecs_amlogic_video.xml` proved the hardware itself was *not* the limit:
  ```xml
  <MediaCodec name="c2.amlogic.avc.decoder" type="video/avc">
      <Limit name="size" min="96x96" max="4096x4096" />
      <Limit name="blocks-per-second" range="1-1036800" />
      <Feature name="adaptive-playback" />
      <Feature name="tunneled-playback" />
      <Feature name="low-latency" />
  </MediaCodec>
  ```
- Furthermore, `logcat` showed Chromium's sandboxed renderer spamming `Access denied finding property "vendor.media.c2.vdec.game_low_latency"` on every frame.

### B. Bypassing `VideoDecoderFallback` to Inject `KEY_LOW_LATENCY`
In Android's `libwebrtc`, `DefaultVideoDecoderFactory` wraps hardware decoders inside `org.webrtc.VideoDecoderFallback`, which hides `AndroidVideoDecoder`'s `mediaCodecWrapperFactory` field from reflection.

In `AmlogicLowLatencyVideoDecoderFactory.kt`, we wrap **`HardwareVideoDecoderFactory`** directly (falling back to `SoftwareVideoDecoderFactory` only when hardware creation returns `null`), then proxy `MediaCodecWrapperFactory.createByCodecName()` → `MediaCodecWrapper.configure(MediaFormat, ...)` to inject:
- `MediaFormat.KEY_LOW_LATENCY = 1` (Android 11+ standard low-latency decoder mode)
- `MediaFormat.KEY_PRIORITY = 0` (realtime thread/codec priority)
- `MediaFormat.KEY_OPERATING_RATE = 0x7FFF` (max decoder clock)
- `allow-frame-drop = 1`, `vdec-lowlatency = 1`, `vendor.low-latency.enable = 1`
- For Amlogic codecs (`c2.amlogic.*`): `vendor.amlogic.lowlatency.mode = 1`, `vendor.amlogic.tunnel.mode = 0`

### B2. Zero-Copy Direct-to-Surface Decoding & Live Telemetry Wins
Adding a localhost telemetry endpoint (`127.0.0.1:27191/metrics` via `TelemetryServer.kt` + `mac-usb-relay/probe-metrics.sh`) exposed why v1 (`SurfaceViewRenderer` + `LL:ON`) still saw `processingDelayMs = 34.4 ms`, `11.97%` frame drops (`52 fps`), and `16.6%` CPU on `EglThread` (`NI=0`) + `mali-cmar-backe`:
- WebRTC's built-in `AndroidVideoDecoder` decodes into a `SurfaceTexture` guarded by a 1-frame `renderedTextureMetadataLock`, hands off to `decoder-texture` and `EglThread` (both at normal `NI=0` priority), and blits every 1080p frame through a Mali-G31 GLES shader + `eglSwapBuffers` before unblocking the decoder.
- Meanwhile, shared audio/video `a=msid` stream IDs in the remote SDP answer let WebRTC's A/V synchronizer drag video behind NetEq's `~76 ms` audio jitter buffer.

Two targeted changes resolved both completely:
1. **`DirectSurfaceH264Decoder` (`DirectSurfaceH264Decoder.kt`)**: Implements `org.webrtc.VideoDecoder` directly over Android's asynchronous `MediaCodec.Callback` (on a `THREAD_PRIORITY_URGENT_DISPLAY` handler thread) configured straight onto a plain `SurfaceView`'s `Surface` with adaptive `1920x1080` bounds + low-latency vendor keys, calling `releaseOutputBuffer(index, true)` immediately so SurfaceFlinger's Hardware Composer (HWC) scans out the YUV plane directly to HDMI. Passing a zero-allocation `DirectRenderedFrameBuffer(width, height)` back to `decodeCallback.onDecodedFrame(...)` keeps WebRTC's `getStats()` 100% accurate.
   - Verified result on Skyworth HP4609 (*Battlefield 6* 1080p @ 12 Mbps): **`DT` cut from `14.8 ms` → `6.4 ms`**, **`processingDelayMs` cut from `34.4 ms` → `11.5 ms`**, **drops cut from `11.97%` (`52 fps`) → `0.0%` (`59–60 fps`)**, **`EglThread`/`mali` CPU cut to `0%`**, and **Java heap cut from `24.2 MB` → `13.5 MB`**.
2. **Decoupled A/V Sync (`SdpMunger.decoupleAvSync`)**: Rewrites the video m-section's `a=msid` stream ID in the remote SDP answer to `xcloud-video-nosync` (without touching audio or `cname`), preventing NetEq's audio buffer from holding back video frames.
3. **Zero-Playout-Delay WebRTC C++ Field Trials**: Passing `WebRTC-ZeroPlayoutDelay/min_pacing:0ms,max_decode_queue_size:3/`, `WebRTC-ForcePlayoutDelay/min_ms:0,max_ms:0/`, and `WebRTC-Audio-MinimizeResamplingOnMobile/Enabled/` to `PeerConnectionFactory.InitializationOptions` keeps the video jitter buffer at `~2.6 ms`.
4. **Event-Driven Input TX (0 ms Button Wait)**: Replacing fixed polling with immediate `THREAD_PRIORITY_URGENT_DISPLAY` dispatch on button presses (`0 ms` wait) + `8 ms` (125 Hz) analog stick coalescing + `500 ms` idle keepalive cuts ~8–16 ms of input-to-wire delay.
5. **Display VSync & Compositor Hygiene**: `Surface.setFrameRate(60f, FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)` + `Window.setSustainedPerformanceMode(true)` lock 60 Hz pacing, and pausing `getStats()` when the HUD is hidden frees UI-thread CPU completely.

### C. Why Plain Android Views + `RGB_565` Bitmaps
No Jetpack Compose, no React Native, no WebView:
- `MainActivity` and `StreamActivity` use programmatic Android Views + `RecyclerView` + a 35-line `CoverImageLoader` backed by a 10 MB `LruCache` decoding `360x240` CDN thumbnails as **`Bitmap.Config.RGB_565`** (half the memory of `ARGB_8888`).
- Catalog metadata uses Xbox Game Pass's **`catalog.gamepass.com/products?hydration=RemoteLowJade0`** endpoint (~20 KB per 50 titles) rather than `displaycatalog.mp.microsoft.com` (~10 MB per 40 titles, which caused continuous GC pauses on a 32-bit heap).

### D. xCloud GSSV v5 Auth & Protocol Traps
1. **Device Code OAuth**: Avoids Android TV WebView's notorious Microsoft 6-box OTP focus-reset bug completely by authenticating via `login.microsoftonline.com/consumers/oauth2/v2.0/devicecode` (`client_id=1f907974-e22b-4810-a9de-d9647380c97e`).
2. **`ReadyToConnect` → `/connect` Handshake**: Cloud sessions often pause at `state = "ReadyToConnect"` before entering `"Provisioned"`. Sending SDP/ICE at `ReadyToConnect` fails with `400 SessionNotConnectable`. The client must first exchange its refresh token at `login.live.com/oauth20_token.srf` (`PURPOSE_XBOX_CLOUD_CONSOLE_TRANSFER_TOKEN`) and `POST /v5/sessions/cloud/{id}/connect` with `{ "userToken": lpt }`, then keep polling until `"Provisioned"`.
3. **SDP Before ICE**: `setLocalDescription(offer)` triggers `onIceCandidate` immediately, so local ICE candidates are buffered until `exchangeSdp` and `setRemoteDescription(answer)` complete.
4. **Exact Binary `input` DataChannel Header**:
   - Offset `0..1`: `uint16` `reportType` (LE) — `8` for `ClientMetadata`, `2` for `Gamepad`
   - Offset `2..5`: `uint32` `sequence` (LE)
   - Offset `6..13`: `float64` `timestampMs` (LE)
   - Offset `14`: `uint8` `gamepadCount` (`1`)
   - Offset `15..37`: 23-byte `GamepadFrame` (`uint8 index`, `uint16 buttonMask`, `int16 LX/-LY/RX/-RY`, `uint16 LT/RT`, `uint32 physicalPhysicality (LE)`, `uint32 virtualPhysicality (BE)`).
   - Required DataChannel subprotocols: `messageV1`, `controlV1`, `1.0` (`input`), `chatV1`.

---

## 4. Apple Silicon Mac USB Controller Relay: Key Findings & Decisions

Running a 512 MB headless Debian 13 ARM64 VM under `qemu-system-aarch64 -accel hvf` uncovered three non-obvious macOS USB passthrough quirks:

1. **Debian `generic` vs `genericcloud` image**: `genericcloud` strips USB/input/joydev/`xpad` kernel modules. Use `debian-13-generic-arm64.qcow2` so `xpad`, `xhci_pci`, and `linux-headers-arm64` (for `xone` DKMS) work natively.
2. **macOS `bConfigurationValue = 0` (`-EPIPE` on every endpoint)**: Because Xbox One controllers advertise `bDeviceClass = 0xff` (Vendor Specific) and macOS has no native driver, macOS leaves them unconfigured (`cfg = 0`) with zero `IOUSBHostInterface` nodes. QEMU's `libusb` backend then fails every transfer with `-EPIPE` (`-32` / `LIBUSB_ERROR_NOT_FOUND`), so the Xbox Guide button never lights up. Calling `libusb_set_configuration(h, 1)` on the Mac host right before launching QEMU creates the `IOUSBHostInterface` nodes and unlocks full USB I/O.
3. **QEMU `guest-reset=false` + `xpad` vs `xone_wired`**:
   - Calling `libusb_reset_device()` on macOS tears down claimed IOKit interfaces; passing `guest-reset=false` on `-device usb-host` prevents Linux resets from breaking passthrough.
   - `xpad` actively sends the GIP power-on packet on `open()` (lighting the Guide button immediately), whereas `xone_wired` waits for a fresh plug-in Announce packet. Blacklisting only `xone_wired` lets built-in `xpad` handle wired controllers while keeping `xone_dongle` (+ Microsoft firmware) ready for wireless USB adapters.
4. **SDL3 Headless `scrcpy`**: `scrcpy` v5+ links against SDL3, which reads `SDL_VIDEO_DRIVER=dummy` and `SDL_AUDIO_DRIVER=dummy` (with underscores). Setting both SDL2 and SDL3 env vars keeps `scrcpy --no-video --no-audio --gamepad=uhid` working headlessly without `--no-window` (which disables control).
5. **macOS Lock-Screen USB Restriction**: On Apple Silicon Macs, newly plugged USB devices stay at `UsbEnumerationState = 0` while the screen is locked unless **System Settings → Privacy & Security → Allow accessories to connect** is set to **Always**.
6. **Hands-Free USB Unplug/Replug Recovery & macOS `launchd` Loopback Architecture**:
   - On macOS, a running QEMU process's `libusb` context caches stale `IOUSBHostInterface` state after a physical Xbox USB cable disconnect/reconnect (causing `-32` / `-EPIPE` in guest `xpad`). Furthermore, macOS Sequoia/Tahoe restricts background `launchd` `LaunchAgent` children (`qemu-system-aarch64`) from opening direct LAN sockets (`No route to host`).
   - `relay-supervisor.py` (installed via `xcloud-relay install-service` into `~/Library/LaunchAgents/com.xcloudtv.relay.plist`) solves both permanently:
     - Runs the 512 MB QEMU VM **on-demand** (sleeping at **0% CPU** whenever the TV stick is off or the controller is unplugged) and recycles QEMU cleanly (~6s) on cable replug or post-boot `-32` detection.
     - Routes VM `scrcpy-gamepad` through the Mac's own `adb` server over QEMU `slirp` loopback (`ADB_SERVER_SOCKET=tcp:10.0.2.2:5037` + `--tunnel-host=10.0.2.2 --force-adb-forward`) and routes rumble over `adb reverse tcp:27190` + QEMU `hostfwd=tcp:127.0.0.1:27190-:27190` — zero direct LAN sockets from QEMU, surviving Mac reboots, sleep/wake, and closed terminals effortlessly.
