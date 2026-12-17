#!/usr/bin/env bash
set -euo pipefail

# Direct Mac -> Android TV low-latency Opus audio stream via scrcpy (bypasses QEMU NAT & SSH).
# Copies the VM's authorized ADB key once into ./adbkey (gitignored) and passes ADB_VENDOR_KEYS
# so no extra pairing prompt is needed on the TV.
# Requires: brew install scrcpy

DIR="$(cd "$(dirname "$0")" && pwd)"
TV_ADDR="${TV_ADDR:?Set TV_ADDR=<android-tv-ip>:5555}"
# 120ms absorbs ~65ms Android REMOTE_SUBMIX capture bursts on Amlogic Android TV 14 (0 underflows).
AUDIO_BUFFER="${AUDIO_BUFFER:-120}"
AUDIO_CODEC="${AUDIO_CODEC:-opus}"
AUDIO_BITRATE="${AUDIO_BITRATE:-128K}"

if [[ ! -f "${DIR}/adbkey" && -f "${DIR}/id_ed25519" ]]; then
  "${DIR}/ssh-vm.sh" "cat ~/.android/adbkey" > "${DIR}/adbkey"
  "${DIR}/ssh-vm.sh" "cat ~/.android/adbkey.pub" > "${DIR}/adbkey.pub"
  chmod 600 "${DIR}/adbkey"
fi

if [[ -f "${DIR}/adbkey" ]]; then
  export ADB_VENDOR_KEYS="${DIR}/adbkey"
  adb start-server >/dev/null 2>&1 || true
fi

adb connect "${TV_ADDR}" >/dev/null

# Default: --audio-source=output (forwards TV audio to Mac & mutes TV).
# Pass `--audio-source=playback --audio-dup` to play audio on both TV and Mac.
exec scrcpy --no-video --no-window \
  --audio-codec="${AUDIO_CODEC}" --audio-bit-rate="${AUDIO_BITRATE}" \
  --audio-buffer="${AUDIO_BUFFER}" --audio-output-buffer=10 \
  --port=27184 --force-adb-forward \
  -s "${TV_ADDR}" "$@"
