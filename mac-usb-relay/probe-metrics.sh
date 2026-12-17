#!/usr/bin/env bash
set -euo pipefail

# Zero-overhead live telemetry probe for xcloud-tv-native over ADB.
# Queries localhost:27191/metrics inside StreamActivity plus EglRenderer & CPU stats.

DIR="$(cd "$(dirname "$0")" && pwd)"
TV_ADDR="${TV_ADDR:?Set TV_ADDR=<android-tv-ip>:5555}"
PORT="${TELEMETRY_PORT:-27191}"

if [[ -f "${DIR}/adbkey" ]]; then
  export ADB_VENDOR_KEYS="${DIR}/adbkey"
fi

adb connect "${TV_ADDR}" >/dev/null
adb -s "${TV_ADDR}" forward "tcp:${PORT}" "tcp:${PORT}" >/dev/null

echo "=== 1. xCloud Native Live WebRTC / Decoder / Input / Thermal Metrics ==="
if ! curl -fsS --max-time 2 "http://127.0.0.1:${PORT}/metrics"; then
  echo "(StreamActivity not active — launch a game first to query /metrics)"
fi

echo ""
echo "=== 2. Decoder / Renderer Log Highlights (last 5 lines) ==="
adb -s "${TV_ADDR}" shell "logcat -d | grep -E 'DirectSurfaceH264|AmlogicLowLatency|EglRenderer: Duration:' | tail -n 5" || true

echo ""
echo "=== 3. Per-Thread CPU & Memory ==="
adb -s "${TV_ADDR}" shell 'PID=$(pidof com.xcloudtv); if [ -n "$PID" ]; then top -H -bn1 -p "$PID" -m 8; else echo "com.xcloudtv not running"; fi'
