#!/usr/bin/env python3
"""
Lightweight Linux evdev FF_RUMBLE bridge for xcloud-tv-native + scrcpy --gamepad=uhid.

Listens on 127.0.0.1:27190 (tunneled from Android TV via `adb reverse tcp:27190 tcp:27190`),
receives 8-byte rumble frames from xcloud-tv-native, and drives the Xbox controller's
strong/weak force-feedback motors directly via Linux EVIOCSFF.
"""

import fcntl
import glob
import os
import socket
import struct
import sys
import time

PORT = int(os.environ.get("RUMBLE_PORT", "27190"))
FF_RUMBLE = 0x50
EV_FF = 0x15
EVIOCSFF = 0x40304580  # 64-bit Linux (aarch64 / x86_64), sizeof(struct ff_effect) == 48


class EvdevRumble:
    def __init__(self) -> None:
        self.fd: int | None = None
        self.effect_id: int = -1

    def _find_device(self) -> str | None:
        by_id = sorted(glob.glob("/dev/input/by-id/*event-joystick"))
        if by_id:
            return by_id[0]
        if os.path.exists("/dev/input/event1"):
            return "/dev/input/event1"
        return None

    def _ensure_open(self) -> bool:
        if self.fd is not None:
            return True
        path = self._find_device()
        if not path:
            return False
        try:
            self.fd = os.open(path, os.O_RDWR)
            self.effect_id = -1
            print(f"[rumble-bridge] Opened {path}", flush=True)
            return True
        except OSError as exc:
            print(f"[rumble-bridge] Failed to open {path}: {exc}", flush=True)
            self.fd = None
            return False

    def close_device(self) -> None:
        if self.fd is not None:
            try:
                os.close(self.fd)
            except OSError:
                pass
            self.fd = None
            self.effect_id = -1

    def play(self, strong_pct: int, weak_pct: int, duration_ms: int, delay_ms: int) -> None:
        if not self._ensure_open():
            return
        assert self.fd is not None

        strong = min(0xFFFF, max(0, int(strong_pct * 65535 / 100)))
        weak = min(0xFFFF, max(0, int(weak_pct * 65535 / 100)))
        dur = min(5000, max(0, duration_ms))
        delay = min(1000, max(0, delay_ms))

        try:
            if dur == 0 or (strong == 0 and weak == 0):
                if self.effect_id >= 0:
                    os.write(self.fd, struct.pack("<qqHHi", 0, 0, EV_FF, self.effect_id, 0))
                return

            # struct ff_effect (48 bytes on 64-bit Linux):
            # type(u16), id(s16), direction(u16), trigger(u16,u16), replay(u16,u16), pad(2B),
            # u.rumble: strong(u16), weak(u16), remaining union padding (28B)
            buf = bytearray(48)
            struct.pack_into(
                "<HhHHHHHxxHH",
                buf,
                0,
                FF_RUMBLE,
                self.effect_id,
                0,
                0,
                0,
                dur,
                delay,
                strong,
                weak,
            )
            fcntl.ioctl(self.fd, EVIOCSFF, buf, True)
            self.effect_id = struct.unpack_from("<h", buf, 2)[0]
            os.write(self.fd, struct.pack("<qqHHi", 0, 0, EV_FF, self.effect_id, 1))
        except OSError as exc:
            print(f"[rumble-bridge] evdev error ({exc}), reopening on next event", flush=True)
            self.close_device()


def recv_exact(conn: socket.socket, n: int) -> bytes | None:
    chunks = bytearray()
    while len(chunks) < n:
        data = conn.recv(n - len(chunks))
        if not data:
            return None
        chunks.extend(data)
    return bytes(chunks)


def main() -> None:
    rumble = EvdevRumble()

    if len(sys.argv) > 1 and sys.argv[1] == "--test":
        print("[rumble-bridge] Firing 200ms test buzz...", flush=True)
        rumble.play(60, 40, 200, 0)
        time.sleep(0.25)
        rumble.play(0, 0, 0, 0)
        rumble.close_device()
        return

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", PORT))
    srv.listen(4)
    print(f"[rumble-bridge] Listening on 127.0.0.1:{PORT}", flush=True)

    while True:
        conn, addr = srv.accept()
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        print(f"[rumble-bridge] Client connected from {addr}", flush=True)
        try:
            while True:
                pkt = recv_exact(conn, 8)
                if pkt is None:
                    break
                left, right, ltrig, rtrig, dur_ms, delay_ms = struct.unpack("<BBBBHH", pkt)
                # Blend trigger impulse lightly into main motors for controllers/drivers without trigger FF
                strong = max(left, int(ltrig * 0.6))
                weak = max(right, int(rtrig * 0.6))
                rumble.play(strong, weak, dur_ms, delay_ms)
        except OSError:
            pass
        finally:
            rumble.play(0, 0, 0, 0)
            conn.close()
            print("[rumble-bridge] Client disconnected", flush=True)


if __name__ == "__main__":
    main()
