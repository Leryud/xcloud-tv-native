# Contributing to xcloud-tv-native

Contributions that keep this project fast, lean, and accessible on low-end Android TV hardware are very welcome!

## Design Principles

1. **Zero WebView / Zero heavy UI runtimes**: Target devices often have 2 GB RAM and 32-bit ARM (`armeabi-v7a`) SoCs. Prefer plain Android Views, minimal dependencies, and low-allocation paths.
2. **Hardware low-latency first**: Always verify MediaCodec flags (`KEY_LOW_LATENCY`, vendor Codec2 hooks) and avoid extra GPU blit / SurfaceTexture copies.
3. **Measure before optimizing**: Include before/after `DT` (decode time), `FPS`, `top` CPU/RAM, or `adb logcat` evidence when submitting performance changes.
4. **Never commit secrets or device-specific data**: Keep tokens, SSH keys, local IPs, and `local.properties` strictly out of git.

## Local Development

```sh
# Run JVM unit tests (input binary serialization & SDP munging)
./gradlew testDebugUnitTest

# Build universal APK (armeabi-v7a + arm64-v8a)
./gradlew assembleDebug

# Build minimal 32-bit stick APK (~16 MB)
./gradlew assembleDebug -Pabi=armeabi-v7a
```

## Pull Request Checklist

- [ ] `./gradlew testDebugUnitTest assembleDebug` passes cleanly
- [ ] Tested on an Android TV / Google TV device (note SoC, RAM, and Android version in the PR)
- [ ] Updated `docs/ARCHITECTURE.md` if protocol or decoder behavior changed
