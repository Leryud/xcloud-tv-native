#!/usr/bin/env bash
set -euo pipefail

# Opens a temporary scrcpy control window on the Mac tunneled through the VM's ADB server.
# Requires: brew install scrcpy

DIR="$(cd "$(dirname "$0")" && pwd)"
TV_ADDR="${TV_ADDR:?Set TV_ADDR=<android-tv-ip>:5555}"

pkill -f "5038:127.0.0.1:5037" 2>/dev/null || true
ANDROID_ADB_SERVER_PORT=5038 adb kill-server 2>/dev/null || true

"${DIR}/ssh-vm.sh" "adb connect ${TV_ADDR} >/dev/null"

ssh -i "${DIR}/id_ed25519" \
  -o StrictHostKeyChecking=no \
  -o UserKnownHostsFile=/dev/null \
  -o LogLevel=ERROR \
  -o ExitOnForwardFailure=yes \
  -N -f \
  -L 5038:127.0.0.1:5037 \
  -L 27183:127.0.0.1:27183 \
  -p 2222 relay@127.0.0.1
TUNNEL_PID=$(pgrep -f "5038:127.0.0.1:5037" | tail -n 1 || true)
trap '[[ -n "${TUNNEL_PID}" ]] && kill "${TUNNEL_PID}" 2>/dev/null || true' EXIT

ANDROID_ADB_SERVER_PORT=5038 \
  scrcpy --no-audio --port=27183 --force-adb-forward --max-size=1280 \
  --window-title="Android TV" -s "${TV_ADDR}" "$@"
