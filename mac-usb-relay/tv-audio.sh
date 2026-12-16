#!/usr/bin/env bash
set -euo pipefail

# Streams low-latency uncompressed PCM audio from an Android 11+ TV stick to the Mac
# using scrcpy (zero CPU audio encoding on the TV stick). Requires: brew install scrcpy

DIR="$(cd "$(dirname "$0")" && pwd)"
TV_ADDR="${TV_ADDR:?Set TV_ADDR=<android-tv-ip>:5555}"
AUDIO_BUFFER="${AUDIO_BUFFER:-30}"

pkill -f "5039:127.0.0.1:5037" 2>/dev/null || true
ANDROID_ADB_SERVER_PORT=5039 adb kill-server 2>/dev/null || true

"${DIR}/ssh-vm.sh" "adb connect ${TV_ADDR} >/dev/null"

ssh -i "${DIR}/id_ed25519" \
  -o StrictHostKeyChecking=no \
  -o UserKnownHostsFile=/dev/null \
  -o LogLevel=ERROR \
  -o ExitOnForwardFailure=yes \
  -N -f \
  -L 5039:127.0.0.1:5037 \
  -L 27184:127.0.0.1:27184 \
  -p 2222 relay@127.0.0.1
TUNNEL_PID=$(pgrep -f "5039:127.0.0.1:5037" | tail -n 1 || true)
trap '[[ -n "${TUNNEL_PID}" ]] && kill "${TUNNEL_PID}" 2>/dev/null || true' EXIT

# Pass `--audio-source=playback --audio-dup` to play audio on both TV and Mac.
ANDROID_ADB_SERVER_PORT=5039 \
  scrcpy --no-video --no-window \
  --audio-codec=raw --audio-buffer="${AUDIO_BUFFER}" \
  --port=27184 --force-adb-forward \
  -s "${TV_ADDR}" "$@"
