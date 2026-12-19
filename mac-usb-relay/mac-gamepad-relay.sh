#!/usr/bin/env bash
set -euo pipefail

# Headless macOS HID Gamepad -> Android TV UHID relay (Player 2 / Ekipad / Bluetooth pads).
# Forwards any native macOS HID gamepad — including iPhone controllers exposed via Ekipad Host
# (CoreHID) or Bluetooth DualSense/Xbox Series/Switch pads — directly to Android TV over Wi-Fi
# via scrcpy --gamepad=uhid on port 27185 (does not collide with VM gamepad or Mac audio).
# Auto-reconnects whenever the TV stick comes online.

DIR="$(cd "$(dirname "$0")" && pwd)"
TV_ADDR="${TV_ADDR:?Set TV_ADDR=<android-tv-ip>:5555}"
PORT="${MAC_GAMEPAD_PORT:-27185}"

if [[ ! -f "${DIR}/adbkey" && -f "${DIR}/id_ed25519" ]]; then
  "${DIR}/ssh-vm.sh" "cat ~/.android/adbkey" > "${DIR}/adbkey"
  "${DIR}/ssh-vm.sh" "cat ~/.android/adbkey.pub" > "${DIR}/adbkey.pub"
  chmod 600 "${DIR}/adbkey"
fi

if [[ -f "${DIR}/adbkey" ]]; then
  export ADB_VENDOR_KEYS="${DIR}/adbkey"
fi

export SDL_VIDEO_DRIVER=dummy
export SDL_AUDIO_DRIVER=dummy
export SDL_VIDEODRIVER=dummy
export SDL_AUDIODRIVER=dummy

echo "[mac-gamepad-relay] Watching macOS HID gamepads (Ekipad / BT) -> ${TV_ADDR} (port ${PORT})"

while true; do
  adb connect "${TV_ADDR}" >/dev/null 2>&1 || true
  if adb -s "${TV_ADDR}" get-state 2>/dev/null | grep -qx "device"; then
    scrcpy --no-video --no-audio --gamepad=uhid \
      --port="${PORT}" --force-adb-forward \
      -s "${TV_ADDR}" "$@" || true
    echo "[mac-gamepad-relay] Relay disconnected; retrying in 4s..."
  fi
  sleep 4
done
