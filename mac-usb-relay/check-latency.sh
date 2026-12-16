#!/usr/bin/env bash
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
TV_IP="${TV_IP:?Set TV_IP=<android-tv-ip> (e.g. TV_IP=192.168.1.50 ./check-latency.sh)}"

echo "=== 1. Network Latency (VM -> TV Stick ${TV_IP}) ==="
"${DIR}/ssh-vm.sh" "ping -c 10 -i 0.2 ${TV_IP} | tail -n 2"

echo ""
echo "=== 2. USB Controller Polling Rate & Jitter (spin a stick for 4s...) ==="
"${DIR}/ssh-vm.sh" "python3 - <<'PY'
import glob, struct, time, statistics

devs = sorted(glob.glob('/dev/input/by-id/*event-joystick')) or ['/dev/input/event1']
DEV = devs[0]
FMT = 'llHHi'
SZ = struct.calcsize(FMT)
times = []
start = time.monotonic()

with open(DEV, 'rb') as f:
    while time.monotonic() - start < 4.0:
        data = f.read(SZ)
        if not data:
            break
        sec, usec, typ, code, val = struct.unpack(FMT, data)
        if typ == 0 and code == 0:
            times.append(sec + usec / 1e6)

if len(times) < 2:
    print(f'No controller movement detected on {DEV} in 4s — wiggle a stick during the test.')
else:
    deltas = [(times[i] - times[i-1]) * 1000.0 for i in range(1, len(times))]
    active = [d for d in deltas if d < 50.0] or deltas
    active.sort()
    p95 = active[int(len(active) * 0.95)]
    avg = statistics.mean(active)
    print(f'Device: {DEV}')
    print(f'Samples: {len(active)} active reports')
    print(f'Polling rate: ~{1000.0 / avg:.1f} Hz')
    print(f'Interval (ms): min={min(active):.2f}  avg={avg:.2f}  p95={p95:.2f}  max={max(active):.2f}')
PY"
