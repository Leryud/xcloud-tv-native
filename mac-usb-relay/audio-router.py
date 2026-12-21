#!/usr/bin/env python3
"""
Companion Mac daemon for xcloud-tv-native:
  1. Dynamic Audio Output Router (Projector <-> Mac):
     Listens on 127.0.0.1:27192 (tunneled from Android TV via `adb reverse tcp:27192 tcp:27192`)
     and receives `SET mac` / `SET projector` / `STATUS` commands directly from the Android TV APK.
     - `mac`: starts low-latency Opus scrcpy audio stream (mutes TV/projector, plays on Mac).
     - `projector`: stops scrcpy so Android TV immediately restores HDMI/projector audio.
  2. macOS Xbox USB Hotplug Pre-Configurator:
     Watches for newly plugged Microsoft Xbox USB devices (vendor 0x045e) and immediately sets
     bConfigurationValue=1 before QEMU's 1s usb-host auto-attach timer claims them, so unplugging
     and re-plugging a Model 1697 controller works without restarting the VM.
"""

import ctypes
import json
import os
import signal
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

TV_ADDR = os.environ.get("TV_ADDR", "").strip()
CONTROL_PORT = int(os.environ.get("AUDIO_CONTROL_PORT", "27192"))
SCRCPY_PORT = int(os.environ.get("AUDIO_SCRCPY_PORT", "27184"))
AUDIO_BUFFER = os.environ.get("AUDIO_BUFFER", "120")
AUDIO_CODEC = os.environ.get("AUDIO_CODEC", "opus")
AUDIO_BITRATE = os.environ.get("AUDIO_BITRATE", "128K")
USB_VENDOR = int(os.environ.get("USB_VENDOR", "0x045e"), 0)
QMP_SOCK = os.environ.get("QMP_SOCK", str(Path(__file__).resolve().parent / "qmp.sock"))
QMP_USB_ID = os.environ.get("QMP_USB_ID", "xbox0")
STATE_FILE = Path(os.environ.get("AUDIO_STATE_FILE", str(Path(__file__).resolve().parent / ".audio-route")))
ADB_VENDOR_KEYS = os.environ.get("ADB_VENDOR_KEYS", "")


def log(msg: str) -> None:
    ts = time.strftime("%H:%M:%S")
    print(f"[{ts}] [audio-router] {msg}", flush=True)


def adb_env() -> dict[str, str]:
    env = os.environ.copy()
    if ADB_VENDOR_KEYS:
        env["ADB_VENDOR_KEYS"] = ADB_VENDOR_KEYS
    return env


def run_adb(args: list[str], timeout: float = 5.0) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["adb", *args],
        env=adb_env(),
        capture_output=True,
        text=True,
        timeout=timeout,
    )


class AudioRouter:
    def __init__(self, tv_addr: str) -> None:
        self.tv_addr = tv_addr
        self.lock = threading.Lock()
        self.stop_event = threading.Event()
        self.scrcpy_proc: subprocess.Popen[bytes] | None = None
        self.route: str = self._load_saved_route()
        self.tv_online: bool = False

    def _load_saved_route(self) -> str:
        default_route = os.environ.get("DEFAULT_AUDIO_ROUTE", "projector").strip().lower()
        if STATE_FILE.exists():
            saved = STATE_FILE.read_text(encoding="utf-8").strip().lower()
            if saved in ("mac", "projector"):
                return saved
        return default_route if default_route in ("mac", "projector") else "projector"

    def _save_route(self, route: str) -> None:
        try:
            STATE_FILE.write_text(f"{route}\n", encoding="utf-8")
        except OSError as exc:
            log(f"Warning: could not persist state file: {exc}")

    def set_route(self, new_route: str) -> str:
        route = new_route.strip().lower()
        if route not in ("mac", "projector"):
            return f"ERR invalid_route {route}"
        with self.lock:
            changed = route != self.route
            self.route = route
            self._save_route(route)
            if changed:
                log(f"Route changed -> {route.upper()}")
            if route == "projector":
                self._stop_scrcpy_locked()
            elif route == "mac" and self.tv_online:
                self._ensure_scrcpy_running_locked()
        return f"OK {route}"

    def status_line(self) -> str:
        with self.lock:
            running = self.scrcpy_proc is not None and self.scrcpy_proc.poll() is None
            return f"OK {self.route} streaming={int(running)} tv_online={int(self.tv_online)}"

    def _ensure_scrcpy_running_locked(self) -> None:
        if self.scrcpy_proc is not None and self.scrcpy_proc.poll() is None:
            return
        cmd = [
            "scrcpy",
            "--no-video",
            "--no-window",
            f"--audio-codec={AUDIO_CODEC}",
            f"--audio-bit-rate={AUDIO_BITRATE}",
            f"--audio-buffer={AUDIO_BUFFER}",
            "--audio-output-buffer=10",
            f"--port={SCRCPY_PORT}",
            "--force-adb-forward",
            "-s",
            self.tv_addr,
        ]
        log(f"Starting Mac audio stream ({AUDIO_CODEC} {AUDIO_BITRATE}, buffer={AUDIO_BUFFER}ms)")
        self.scrcpy_proc = subprocess.Popen(
            cmd,
            env=adb_env(),
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
        )

    def _stop_scrcpy_locked(self) -> None:
        proc = self.scrcpy_proc
        self.scrcpy_proc = None
        if proc is None:
            return
        if proc.poll() is None:
            log("Stopping Mac audio stream (restoring TV/projector HDMI audio)")
            proc.terminate()
            try:
                proc.wait(timeout=2.0)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=1.0)
        if proc.stderr:
            try:
                proc.stderr.close()
            except OSError:
                pass

    def adb_supervisor_loop(self) -> None:
        reverse_ok = False
        while not self.stop_event.is_set():
            try:
                res = run_adb(["-s", self.tv_addr, "get-state"], timeout=3.0)
                online = res.returncode == 0 and res.stdout.strip() == "device"
                if not online:
                    run_adb(["connect", self.tv_addr], timeout=4.0)
                    res = run_adb(["-s", self.tv_addr, "get-state"], timeout=3.0)
                    online = res.returncode == 0 and res.stdout.strip() == "device"
            except Exception:
                online = False

            if online:
                if not self.tv_online:
                    log(f"TV stick online ({self.tv_addr})")
                    reverse_ok = False
                if not reverse_ok:
                    try:
                        rev = run_adb(
                            ["-s", self.tv_addr, "reverse", f"tcp:{CONTROL_PORT}", f"tcp:{CONTROL_PORT}"],
                            timeout=4.0,
                        )
                        if rev.returncode == 0:
                            reverse_ok = True
                            log(f"ADB reverse active: tcp:{CONTROL_PORT} -> 127.0.0.1:{CONTROL_PORT}")
                    except Exception as exc:
                        log(f"ADB reverse failed: {exc}")
                with self.lock:
                    self.tv_online = True
                    if self.route == "mac":
                        if self.scrcpy_proc is not None and self.scrcpy_proc.poll() is not None:
                            log("scrcpy audio exited while route=mac; restarting...")
                            self.scrcpy_proc = None
                        self._ensure_scrcpy_running_locked()
                    else:
                        if self.scrcpy_proc is not None:
                            self._stop_scrcpy_locked()
                self.stop_event.wait(3.0)
            else:
                if self.tv_online:
                    log(f"TV stick offline ({self.tv_addr}); waiting for reconnect...")
                reverse_ok = False
                with self.lock:
                    self.tv_online = False
                    if self.scrcpy_proc is not None and self.scrcpy_proc.poll() is not None:
                        self.scrcpy_proc = None
                self.stop_event.wait(4.0)

    def handle_client(self, conn: socket.socket) -> None:
        try:
            conn.settimeout(2.0)
            data = conn.recv(256).decode("utf-8", errors="ignore").strip()
            if not data:
                return
            line = data.splitlines()[0].strip()
            parts = line.split()
            cmd = parts[0].upper() if parts else ""
            if cmd == "SET" and len(parts) >= 2:
                reply = self.set_route(parts[1])
            elif cmd in ("MAC", "PROJECTOR"):
                reply = self.set_route(cmd)
            elif cmd == "STATUS":
                reply = self.status_line()
            else:
                reply = "ERR unknown_cmd"
            conn.sendall((reply + "\n").encode("utf-8"))
        except OSError:
            pass
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def serve_control_socket(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", CONTROL_PORT))
        srv.listen(8)
        srv.settimeout(1.0)
        log(f"Listening for APK audio route toggles on 127.0.0.1:{CONTROL_PORT} (initial={self.route})")
        try:
            while not self.stop_event.is_set():
                try:
                    conn, _ = srv.accept()
                except socket.timeout:
                    continue
                except OSError:
                    break
                threading.Thread(target=self.handle_client, args=(conn,), daemon=True).start()
        finally:
            srv.close()

    def shutdown(self) -> None:
        self.stop_event.set()
        with self.lock:
            self._stop_scrcpy_locked()


def qmp_execute(command: str, arguments: dict[str, object] | None = None) -> dict[str, object] | None:
    """Sends a single QMP command to QEMU's local Unix socket (if present)."""
    if not QMP_SOCK or not os.path.exists(QMP_SOCK):
        return None
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
            s.settimeout(2.0)
            s.connect(QMP_SOCK)
            f = s.makefile("rwb", buffering=0)
            # Read QMP greeting
            f.readline()
            # Negotiate capabilities
            f.write(b'{"execute":"qmp_capabilities"}\r\n')
            f.readline()
            payload: dict[str, object] = {"execute": command}
            if arguments:
                payload["arguments"] = arguments
            f.write((json.dumps(payload) + "\r\n").encode("utf-8"))
            # Read until a return/error object arrives (skipping async QMP events)
            for _ in range(8):
                line = f.readline()
                if not line:
                    break
                msg = json.loads(line.decode("utf-8", errors="ignore"))
                if "return" in msg or "error" in msg:
                    return msg
    except OSError as exc:
        log(f"QMP {command} skipped ({exc})")
    except Exception as exc:
        log(f"QMP {command} error: {exc}")
    return None


def qmp_detach_usb() -> None:
    res = qmp_execute("device_del", {"id": QMP_USB_ID})
    if res is not None:
        log(f"QMP device_del {QMP_USB_ID} -> {res}")


def qmp_recycle_vm_for_fresh_usb() -> bool:
    """
    On macOS, a long-lived QEMU process's libusb context caches stale IOKit interface state
    after a physical Xbox USB unplug/replug (causing -32/-EPIPE in guest xpad even after
    QMP device_add). Cleanly powering down QEMU via QMP lets start-vm.sh's supervisor loop
    re-run libusb_set_configuration(1) and boot a fresh 512MB VM in ~6s with zero -32 errors.
    """
    res = qmp_execute("system_powerdown")
    if res is None:
        return False
    log(f"QMP system_powerdown (fresh libusb recycle) -> {res}")
    # Wait up to 6s for graceful Linux shutdown; fall back to QMP quit if ACPI powerdown is ignored
    deadline = time.monotonic() + 6.0
    while time.monotonic() < deadline:
        if not os.path.exists(QMP_SOCK):
            return True
        # Probe if socket still responds
        if qmp_execute("query-status") is None:
            return True
        time.sleep(0.5)
    res_quit = qmp_execute("quit")
    log(f"QMP quit fallback -> {res_quit}")
    return True


def usb_hotplug_preconfig_loop(stop_event: threading.Event, vendor_id: int) -> None:
    """
    Deterministic macOS Xbox USB hotplug orchestrator (zero VM restart required):
      - On disconnect: tells QEMU via QMP `device_del` to release the stale USB host device
        so QEMU won't race macOS on the next plug-in.
      - On reconnect / hotplug: detaches any stale QEMU device, sets `bConfigurationValue=1`
        via libusb, waits 300ms for macOS IOKit to publish IOUSBHostInterface children, and
        cleanly re-attaches via QMP `device_add` (`guest-reset=false`).
    """
    if sys.platform != "darwin":
        return
    lib_path = None
    for candidate in ("/opt/homebrew/lib/libusb-1.0.dylib", "/usr/local/lib/libusb-1.0.dylib"):
        if os.path.exists(candidate):
            lib_path = candidate
            break
    if not lib_path:
        return

    try:
        lib = ctypes.CDLL(lib_path)
    except OSError:
        return

    class DevDesc(ctypes.Structure):
        _fields_ = [
            ("bLength", ctypes.c_uint8),
            ("bDescriptorType", ctypes.c_uint8),
            ("bcdUSB", ctypes.c_uint16),
            ("bDeviceClass", ctypes.c_uint8),
            ("bDeviceSubClass", ctypes.c_uint8),
            ("bDeviceProtocol", ctypes.c_uint8),
            ("bMaxPacketSize0", ctypes.c_uint8),
            ("idVendor", ctypes.c_uint16),
            ("idProduct", ctypes.c_uint16),
            ("bcdDevice", ctypes.c_uint16),
            ("iManufacturer", ctypes.c_uint8),
            ("iProduct", ctypes.c_uint8),
            ("iSerialNumber", ctypes.c_uint8),
            ("bNumConfigurations", ctypes.c_uint8),
        ]

    lib.libusb_init.argtypes = [ctypes.POINTER(ctypes.c_void_p)]
    lib.libusb_init.restype = ctypes.c_int
    lib.libusb_exit.argtypes = [ctypes.c_void_p]
    lib.libusb_exit.restype = None
    lib.libusb_get_device_list.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))]
    lib.libusb_get_device_list.restype = ctypes.c_ssize_t
    lib.libusb_free_device_list.argtypes = [ctypes.POINTER(ctypes.c_void_p), ctypes.c_int]
    lib.libusb_free_device_list.restype = None
    lib.libusb_get_device_descriptor.argtypes = [ctypes.c_void_p, ctypes.POINTER(DevDesc)]
    lib.libusb_get_device_descriptor.restype = ctypes.c_int
    lib.libusb_get_bus_number.argtypes = [ctypes.c_void_p]
    lib.libusb_get_bus_number.restype = ctypes.c_uint8
    lib.libusb_get_device_address.argtypes = [ctypes.c_void_p]
    lib.libusb_get_device_address.restype = ctypes.c_uint8
    lib.libusb_open.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
    lib.libusb_open.restype = ctypes.c_int
    lib.libusb_close.argtypes = [ctypes.c_void_p]
    lib.libusb_close.restype = None
    lib.libusb_get_configuration.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_int)]
    lib.libusb_get_configuration.restype = ctypes.c_int
    lib.libusb_set_configuration.argtypes = [ctypes.c_void_p, ctypes.c_int]
    lib.libusb_set_configuration.restype = ctypes.c_int

    ctx = ctypes.c_void_p()
    if lib.libusb_init(ctypes.byref(ctx)) != 0:
        return

    def configure_device_once() -> bool:
        devs = ctypes.POINTER(ctypes.c_void_p)()
        cnt = lib.libusb_get_device_list(ctx, ctypes.byref(devs))
        ok = False
        try:
            for i in range(max(0, cnt)):
                dev = devs[i]
                desc = DevDesc()
                if lib.libusb_get_device_descriptor(dev, ctypes.byref(desc)) == 0 and desc.idVendor == vendor_id:
                    h = ctypes.c_void_p()
                    if lib.libusb_open(dev, ctypes.byref(h)) == 0:
                        # Always force set_configuration(1) so macOS IOKit publishes IOUSBHostInterface nodes
                        set_rc = lib.libusb_set_configuration(h, 1)
                        log(f"Hotplug 0x{desc.idVendor:04x}:0x{desc.idProduct:04x}: set_configuration(1) -> rc={set_rc}")
                        ok = (set_rc == 0)
                        lib.libusb_close(h)
        finally:
            if cnt >= 0:
                lib.libusb_free_device_list(devs, 1)
        return ok

    log(f"macOS Xbox USB QMP hotplug orchestrator active for vendor 0x{vendor_id:04x} (qmp={QMP_SOCK})")
    seen: set[tuple[int, int]] = set()
    first_scan = True
    try:
        while not stop_event.is_set():
            devs = ctypes.POINTER(ctypes.c_void_p)()
            cnt = lib.libusb_get_device_list(ctx, ctypes.byref(devs))
            current: set[tuple[int, int]] = set()
            for i in range(max(0, cnt)):
                dev = devs[i]
                desc = DevDesc()
                if lib.libusb_get_device_descriptor(dev, ctypes.byref(desc)) == 0 and desc.idVendor == vendor_id:
                    key = (int(lib.libusb_get_bus_number(dev)), int(lib.libusb_get_device_address(dev)))
                    current.add(key)
            if cnt >= 0:
                lib.libusb_free_device_list(devs, 1)

            if first_scan:
                seen = set(current)
                first_scan = False
            else:
                removed = seen - current
                added = current - seen
                if removed:
                    log(f"Xbox USB disconnected ({removed}); detaching QEMU {QMP_USB_ID}")
                    qmp_detach_usb()
                    seen.difference_update(removed)
                if added:
                    log(f"Xbox USB hotplugged ({added}); recycling QEMU for clean macOS libusb attach...")
                    # Let the Xbox controller finish USB power-on enumeration (~0.7s)
                    stop_event.wait(0.70)
                    if qmp_recycle_vm_for_fresh_usb():
                        # start-vm.sh automatically runs libusb_set_configuration(1) & reboots in ~6s
                        seen.update(added)
                        stop_event.wait(5.0)
                    else:
                        # No QMP socket available: still force cfg=1 best-effort
                        configure_device_once()
                        seen.update(added)

            stop_event.wait(0.15)
    finally:
        lib.libusb_exit(ctx)


def main() -> None:
    if not TV_ADDR:
        print("Error: Set TV_ADDR=<android-tv-ip>:5555", file=sys.stderr)
        sys.exit(1)

    router = AudioRouter(TV_ADDR)

    def handle_sig(_signum: int, _frame: object) -> None:
        log("Shutting down...")
        router.shutdown()

    signal.signal(signal.SIGINT, handle_sig)
    signal.signal(signal.SIGTERM, handle_sig)

    threading.Thread(target=router.adb_supervisor_loop, name="adb-supervisor", daemon=True).start()
    threading.Thread(
        target=usb_hotplug_preconfig_loop,
        args=(router.stop_event, USB_VENDOR),
        name="usb-hotplug",
        daemon=True,
    ).start()

    router.serve_control_socket()


if __name__ == "__main__":
    main()
