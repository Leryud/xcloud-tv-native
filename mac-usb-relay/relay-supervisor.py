#!/usr/bin/env python3
"""
Unified, self-healing Mac companion supervisor for xcloud-tv-native ("It Just Works" daemon).

Manages the entire Mac-side stack from a single lightweight process (designed for macOS launchd):
  1. Smart TV Stick Presence Watcher:
     - Probes TV_ADDR via lightweight TCP connect (0% CPU when projector/stick is off).
     - Auto-discovers dynamic Android 14 Wireless Debugging ports via `adb mdns services` if needed.
     - Automatically powers down the QEMU VM and stops scrcpy helpers when the TV stick is off.
  2. On-Demand QEMU ARM64 VM + Zero-Touch Xbox USB Hotplug & Self-Heal:
     - Boots the 512 MB QEMU VM only when the TV stick is online AND an Xbox USB device (0x045e)
       is plugged in (or ALWAYS_RUN_VM=1), unconditionally forcing `libusb_set_configuration(1)`.
     - Detects cable bumps / unplug-replug and cleanly recycles QEMU (~6s) for a fresh macOS
       libusb context (avoiding -32/-EPIPE), then verifies zero `-32` errors via SSH.
     - Detects macOS sleep/wake clock jumps and automatically refreshes ADB tunnels + USB state.
  3. Dynamic Audio Output Router (Projector <-> Mac) on 127.0.0.1:27192 (adb reverse):
     - `SET mac` / `SET projector` toggles low-latency Opus scrcpy audio live mid-game.
     - `RECYCLE_USB` lets the user trigger a clean 6s Xbox controller reconnect right from the TV remote.
     - `STATUS` / `STATUS_JSON` feeds live relay status into both `xcloud-relay status` and the TV APK.
  4. Mac Ekipad / Bluetooth HID Gamepad Relay (Player 2):
     - Automatically runs headless SDL3 `scrcpy --gamepad=uhid` on port 27185 whenever TV stick is online.
"""

import ctypes
import fcntl
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

WORK_DIR = Path(os.environ.get("RELAY_DIR", str(Path(__file__).resolve().parent))).resolve()
TV_ADDR_INITIAL = os.environ.get("TV_ADDR", "").strip()
CONTROL_PORT = int(os.environ.get("AUDIO_CONTROL_PORT", "27192"))
AUDIO_SCRCPY_PORT = int(os.environ.get("AUDIO_SCRCPY_PORT", "27184"))
P2_SCRCPY_PORT = int(os.environ.get("MAC_GAMEPAD_PORT", "27185"))
AUDIO_BUFFER = os.environ.get("AUDIO_BUFFER", "120")
AUDIO_CODEC = os.environ.get("AUDIO_CODEC", "opus")
AUDIO_BITRATE = os.environ.get("AUDIO_BITRATE", "128K")

VM_RAM = os.environ.get("VM_RAM", "512")
VM_CPUS = os.environ.get("VM_CPUS", "2")
SSH_PORT = os.environ.get("SSH_PORT", "2222")
USB_VENDOR = int(os.environ.get("USB_VENDOR", "0x045e"), 0)
USB_PRODUCT = os.environ.get("USB_PRODUCT", "").strip()
ALWAYS_RUN_VM = os.environ.get("ALWAYS_RUN_VM", "0") == "1"
ENABLE_P2_RELAY = os.environ.get("ENABLE_P2_RELAY", "1") == "1"
AUTO_MDNS = os.environ.get("AUTO_MDNS", "1") == "1"

TV_OFFLINE_GRACE_SEC = float(os.environ.get("TV_OFFLINE_GRACE_SEC", "30"))
USB_UNPLUG_GRACE_SEC = float(os.environ.get("USB_UNPLUG_GRACE_SEC", "15"))

STATE_FILE = Path(os.environ.get("AUDIO_STATE_FILE", str(WORK_DIR / ".audio-route")))
QMP_SOCK = Path(os.environ.get("QMP_SOCK", str(WORK_DIR / "qmp.sock")))
LOCK_FILE = Path(os.environ.get("RELAY_LOCK_FILE", str(WORK_DIR / "relay-supervisor.lock")))
ADB_VENDOR_KEYS = os.environ.get("ADB_VENDOR_KEYS", str(WORK_DIR / "adbkey") if (WORK_DIR / "adbkey").exists() else "")
QMP_USB_ID = "xbox0"


def log(msg: str) -> None:
    ts = time.strftime("%Y-%m-%d %H:%M:%S")
    print(f"[{ts}] [relay] {msg}", flush=True)


def find_bin(name: str) -> str:
    for prefix in ("/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/bin"):
        candidate = os.path.join(prefix, name)
        if os.path.exists(candidate):
            return candidate
    return shutil.which(name) or name


ADB_BIN = find_bin("adb")
SCRCPY_BIN = find_bin("scrcpy")
QEMU_BIN = find_bin("qemu-system-aarch64")


def find_edk2_firmware() -> str:
    for candidate in (
        "/opt/homebrew/share/qemu/edk2-aarch64-code.fd",
        "/usr/local/share/qemu/edk2-aarch64-code.fd",
    ):
        if os.path.exists(candidate):
            return candidate
    return "/opt/homebrew/share/qemu/edk2-aarch64-code.fd"


def base_env() -> dict[str, str]:
    env = os.environ.copy()
    path = env.get("PATH", "")
    extra = "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin"
    if "/opt/homebrew/bin" not in path:
        env["PATH"] = f"{extra}:{path}" if path else extra
    if ADB_VENDOR_KEYS and os.path.exists(ADB_VENDOR_KEYS):
        env["ADB_VENDOR_KEYS"] = ADB_VENDOR_KEYS
    return env


def run_adb(args: list[str], timeout: float = 5.0) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [ADB_BIN, *args],
        env=base_env(),
        capture_output=True,
        text=True,
        timeout=timeout,
    )


def tcp_reachable(addr: str, timeout: float = 1.0) -> bool:
    if ":" not in addr:
        return False
    host, port_s = addr.rsplit(":", 1)
    try:
        port = int(port_s)
    except ValueError:
        return False
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def discover_mdns_tv_addr(preferred_ip: str) -> str | None:
    try:
        res = run_adb(["mdns", "services"], timeout=3.0)
        if res.returncode != 0:
            return None
        fallback = None
        for line in res.stdout.splitlines():
            if "_adb-tls-connect._tcp" in line:
                m = re.search(r"(\d+\.\d+\.\d+\.\d+:\d+)", line)
                if m:
                    cand = m.group(1)
                    if preferred_ip and cand.startswith(preferred_ip + ":"):
                        return cand
                    fallback = fallback or cand
        return fallback
    except Exception:
        return None


class MacLibUsb:
    """Thin, 64-bit-safe ctypes wrapper around libusb-1.0 on macOS."""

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

    def __init__(self) -> None:
        self.lib = None
        self.ctx = ctypes.c_void_p()
        if sys.platform != "darwin":
            return
        for candidate in ("/opt/homebrew/lib/libusb-1.0.dylib", "/usr/local/lib/libusb-1.0.dylib"):
            if os.path.exists(candidate):
                try:
                    lib = ctypes.CDLL(candidate)
                    self._bind(lib)
                    if lib.libusb_init(ctypes.byref(self.ctx)) == 0:
                        self.lib = lib
                    break
                except OSError:
                    pass

    def _bind(self, lib: ctypes.CDLL) -> None:
        lib.libusb_init.argtypes = [ctypes.POINTER(ctypes.c_void_p)]
        lib.libusb_init.restype = ctypes.c_int
        lib.libusb_exit.argtypes = [ctypes.c_void_p]
        lib.libusb_exit.restype = None
        lib.libusb_get_device_list.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))]
        lib.libusb_get_device_list.restype = ctypes.c_ssize_t
        lib.libusb_free_device_list.argtypes = [ctypes.POINTER(ctypes.c_void_p), ctypes.c_int]
        lib.libusb_free_device_list.restype = None
        lib.libusb_get_device_descriptor.argtypes = [ctypes.c_void_p, ctypes.POINTER(self.DevDesc)]
        lib.libusb_get_device_descriptor.restype = ctypes.c_int
        lib.libusb_get_bus_number.argtypes = [ctypes.c_void_p]
        lib.libusb_get_bus_number.restype = ctypes.c_uint8
        lib.libusb_get_device_address.argtypes = [ctypes.c_void_p]
        lib.libusb_get_device_address.restype = ctypes.c_uint8
        lib.libusb_open.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
        lib.libusb_open.restype = ctypes.c_int
        lib.libusb_close.argtypes = [ctypes.c_void_p]
        lib.libusb_close.restype = None
        lib.libusb_set_configuration.argtypes = [ctypes.c_void_p, ctypes.c_int]
        lib.libusb_set_configuration.restype = ctypes.c_int

    def scan_vendor(self, vendor_id: int) -> list[tuple[int, int, int]]:
        """Returns list of (bus, addr, product_id) without opening devices."""
        if not self.lib:
            return []
        devs = ctypes.POINTER(ctypes.c_void_p)()
        cnt = self.lib.libusb_get_device_list(self.ctx, ctypes.byref(devs))
        found: list[tuple[int, int, int]] = []
        try:
            for i in range(max(0, cnt)):
                dev = devs[i]
                desc = self.DevDesc()
                if self.lib.libusb_get_device_descriptor(dev, ctypes.byref(desc)) == 0 and desc.idVendor == vendor_id:
                    bus = int(self.lib.libusb_get_bus_number(dev))
                    addr = int(self.lib.libusb_get_device_address(dev))
                    found.append((bus, addr, int(desc.idProduct)))
        finally:
            if cnt >= 0:
                self.lib.libusb_free_device_list(devs, 1)
        return found

    def force_configure(self, vendor_id: int) -> bool:
        """Unconditionally calls libusb_set_configuration(1) on matching devices."""
        if not self.lib:
            return False
        devs = ctypes.POINTER(ctypes.c_void_p)()
        cnt = self.lib.libusb_get_device_list(self.ctx, ctypes.byref(devs))
        ok = False
        try:
            for i in range(max(0, cnt)):
                dev = devs[i]
                desc = self.DevDesc()
                if self.lib.libusb_get_device_descriptor(dev, ctypes.byref(desc)) == 0 and desc.idVendor == vendor_id:
                    h = ctypes.c_void_p()
                    if self.lib.libusb_open(dev, ctypes.byref(h)) == 0:
                        rc = self.lib.libusb_set_configuration(h, 1)
                        log(f"USB 0x{desc.idVendor:04x}:0x{desc.idProduct:04x}: set_configuration(1) -> rc={rc}")
                        if rc == 0:
                            ok = True
                        self.lib.libusb_close(h)
        finally:
            if cnt >= 0:
                self.lib.libusb_free_device_list(devs, 1)
        if ok:
            time.sleep(0.30)
        return ok

    def close(self) -> None:
        if self.lib:
            self.lib.libusb_exit(self.ctx)
            self.lib = None


def qmp_execute(command: str, arguments: dict[str, object] | None = None) -> dict[str, object] | None:
    if not QMP_SOCK.exists():
        return None
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
            s.settimeout(2.0)
            s.connect(str(QMP_SOCK))
            f = s.makefile("rwb", buffering=0)
            f.readline()
            f.write(b'{"execute":"qmp_capabilities"}\r\n')
            f.readline()
            payload: dict[str, object] = {"execute": command}
            if arguments:
                payload["arguments"] = arguments
            f.write((json.dumps(payload) + "\r\n").encode("utf-8"))
            for _ in range(8):
                line = f.readline()
                if not line:
                    break
                msg = json.loads(line.decode("utf-8", errors="ignore"))
                if "return" in msg or "error" in msg:
                    return msg
    except Exception:
        return None
    return None


class RelaySupervisor:
    def __init__(self, tv_addr: str) -> None:
        self.tv_addr = tv_addr
        self.preferred_ip = tv_addr.rsplit(":", 1)[0] if ":" in tv_addr else tv_addr
        self.lock = threading.Lock()
        self.vm_op_lock = threading.Lock()
        self.stop_event = threading.Event()
        self.usb = MacLibUsb()

        self.route: str = self._load_saved_route()
        self.tv_online: bool = False
        self.tv_offline_since: float | None = None
        self.reverse_ok: bool = False
        self.last_mdns_check: float = 0.0

        self.audio_proc: subprocess.Popen[bytes] | None = None
        self.p2_proc: subprocess.Popen[bytes] | None = None
        self.vm_proc: subprocess.Popen[bytes] | None = None
        self.vm_started_at: float = 0.0
        self.vm_health_checked: bool = False
        self.vm_auto_retries: int = 0
        self.vm_manual_stop: bool = False

        self.usb_devices: list[tuple[int, int, int]] = []
        self.usb_unplugged_since: float | None = None
        self.usb_healthy: bool = False
        self.last_event: str = "started"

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
            log(f"Warning: could not persist audio route: {exc}")

    # --- Audio & P2 scrcpy subprocess management ---

    def _ensure_audio_locked(self) -> None:
        if self.route != "mac" or not self.tv_online:
            self._stop_proc_locked("audio")
            return
        if self.audio_proc is not None and self.audio_proc.poll() is None:
            return
        cmd = [
            SCRCPY_BIN,
            "--no-video",
            "--no-window",
            f"--audio-codec={AUDIO_CODEC}",
            f"--audio-bit-rate={AUDIO_BITRATE}",
            f"--audio-buffer={AUDIO_BUFFER}",
            "--audio-output-buffer=10",
            f"--port={AUDIO_SCRCPY_PORT}",
            "--force-adb-forward",
            "-s",
            self.tv_addr,
        ]
        log(f"Starting Mac Opus audio stream ({AUDIO_CODEC} {AUDIO_BITRATE}, {AUDIO_BUFFER}ms)")
        self.audio_proc = subprocess.Popen(cmd, env=base_env(), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def _ensure_p2_relay_locked(self) -> None:
        if not ENABLE_P2_RELAY or not self.tv_online:
            self._stop_proc_locked("p2")
            return
        if self.p2_proc is not None and self.p2_proc.poll() is None:
            return
        env = base_env()
        env["SDL_VIDEO_DRIVER"] = "dummy"
        env["SDL_AUDIO_DRIVER"] = "dummy"
        env["SDL_VIDEODRIVER"] = "dummy"
        env["SDL_AUDIODRIVER"] = "dummy"
        cmd = [
            SCRCPY_BIN,
            "--no-video",
            "--no-audio",
            "--gamepad=uhid",
            f"--port={P2_SCRCPY_PORT}",
            "--force-adb-forward",
            "-s",
            self.tv_addr,
        ]
        log(f"Starting Mac Ekipad/HID P2 gamepad relay (port {P2_SCRCPY_PORT})")
        self.p2_proc = subprocess.Popen(cmd, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

    def _stop_proc_locked(self, which: str) -> None:
        proc = self.audio_proc if which == "audio" else self.p2_proc
        if which == "audio":
            self.audio_proc = None
        else:
            self.p2_proc = None
        if proc is None:
            return
        if proc.poll() is None:
            label = "Mac audio stream" if which == "audio" else "Mac P2 gamepad relay"
            log(f"Stopping {label}")
            proc.terminate()
            try:
                proc.wait(timeout=2.0)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=1.0)

    # --- QEMU VM Lifecycle & Self-Heal ---

    def _is_vm_running(self) -> bool:
        return self.vm_proc is not None and self.vm_proc.poll() is None

    def start_vm(self, reason: str) -> None:
        with self.vm_op_lock:
            if self._is_vm_running():
                return
            if not (WORK_DIR / "vm-disk.qcow2").exists() or not (WORK_DIR / "efi-vars.fd").exists():
                log(f"Skipping VM start ({reason}): vm-disk.qcow2 or efi-vars.fd missing in {WORK_DIR}")
                return

            self.vm_manual_stop = False
            self.usb_healthy = False
            self.vm_health_checked = False
            self.last_event = f"vm_starting:{reason}"
            log(f"Booting 512MB QEMU Xbox relay VM ({reason})...")
            self.usb.force_configure(USB_VENDOR)
            try:
                QMP_SOCK.unlink(missing_ok=True)
            except OSError:
                pass

            usb_dev = (
                f"usb-host,id={QMP_USB_ID},bus=xhci.0,vendorid=0x{USB_VENDOR:04x},"
                + (f"productid={USB_PRODUCT}," if USB_PRODUCT else "")
                + "guest-reset=false"
            )
            cmd = [
                QEMU_BIN,
                "-name", "xbox-relay",
                "-machine", "virt,accel=hvf,highmem=on",
                "-cpu", "host",
                "-smp", str(VM_CPUS),
                "-m", str(VM_RAM),
                "-nographic",
                "-drive", f"if=pflash,format=raw,readonly=on,file={find_edk2_firmware()}",
                "-drive", f"if=pflash,format=raw,file={WORK_DIR / 'efi-vars.fd'}",
                "-drive", f"if=virtio,format=qcow2,file={WORK_DIR / 'vm-disk.qcow2'}",
                "-netdev", f"user,id=net0,hostfwd=tcp:127.0.0.1:{SSH_PORT}-:22,hostfwd=tcp:127.0.0.1:27190-:27190",
                "-device", "virtio-net-pci,netdev=net0",
                "-qmp", f"unix:{QMP_SOCK},server=on,wait=off",
                "-device", "qemu-xhci,id=xhci",
                "-device", usb_dev,
            ]
            vm_log_path = WORK_DIR / "logs" / "qemu-vm.log"
            vm_log_path.parent.mkdir(parents=True, exist_ok=True)
            vm_log_f = open(vm_log_path, "ab")
            self.vm_proc = subprocess.Popen(
                cmd,
                env=base_env(),
                stdin=subprocess.DEVNULL,
                stdout=vm_log_f,
                stderr=subprocess.STDOUT,
            )
            vm_log_f.close()
            self.vm_started_at = time.monotonic()

    def stop_vm(self, reason: str, manual: bool = False) -> None:
        with self.vm_op_lock:
            if manual:
                self.vm_manual_stop = True
            self.usb_healthy = False
            self.vm_health_checked = False
            proc = self.vm_proc
            if proc is None or proc.poll() is not None:
                self.vm_proc = None
                return
            self.last_event = f"vm_stopping:{reason}"
            log(f"Gracefully stopping QEMU VM ({reason})...")
            qmp_execute("system_powerdown")
            try:
                proc.wait(timeout=6.0)
            except subprocess.TimeoutExpired:
                qmp_execute("quit")
                try:
                    proc.wait(timeout=2.0)
                except subprocess.TimeoutExpired:
                    proc.terminate()
                    try:
                        proc.wait(timeout=2.0)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        proc.wait(timeout=1.0)
            self.vm_proc = None
            try:
                QMP_SOCK.unlink(missing_ok=True)
            except OSError:
                pass
            log("QEMU VM stopped cleanly (0% CPU)")

    def recycle_vm_for_usb(self, reason: str) -> None:
        log(f"Recycling QEMU VM for fresh macOS libusb context ({reason})...")
        self.stop_vm(reason=reason, manual=False)
        time.sleep(0.5)
        if not self.stop_event.is_set() and (self.tv_online or ALWAYS_RUN_VM):
            # Re-scan USB before starting
            self.usb_devices = self.usb.scan_vendor(USB_VENDOR)
            if self.usb_devices or ALWAYS_RUN_VM:
                self.start_vm(reason=f"recycle:{reason}")

    def verify_vm_usb_health(self) -> None:
        """Runs once ~10s after VM boot to confirm xpad bound with zero -32/-EPIPE errors."""
        ssh_script = WORK_DIR / "ssh-vm.sh"
        if not ssh_script.exists():
            self.vm_health_checked = True
            self.usb_healthy = bool(self.usb_devices)
            return
        try:
            res = subprocess.run(
                [
                    str(ssh_script),
                    "lsusb; echo '---EPIPE---'; sudo dmesg | grep -c 'unable to disable audio interface: -32' || true; "
                    "echo '---SVC---'; systemctl is-active scrcpy-gamepad.service || true",
                ],
                env=base_env(),
                capture_output=True,
                text=True,
                timeout=8.0,
            )
            if res.returncode != 0:
                return  # VM still booting SSH; retry next tick
            out = res.stdout
            has_xbox = f"{USB_VENDOR:04x}:" in out.lower()
            epipe_match = re.search(r"---EPIPE---\s*(\d+)", out)
            epipe_count = int(epipe_match.group(1)) if epipe_match else 0
            svc_active = "active" in out.split("---SVC---")[-1]

            self.vm_health_checked = True
            if has_xbox and epipe_count == 0 and svc_active:
                self.usb_healthy = True
                self.vm_auto_retries = 0
                self.last_event = "usb_verified_ok"
                log("Post-boot USB check PASSED: 045e attached, 0 -32 errors, scrcpy-gamepad active")
            elif epipe_count > 0 and self.vm_auto_retries < 2:
                self.vm_auto_retries += 1
                self.usb_healthy = False
                self.last_event = f"usb_epipe_retry_{self.vm_auto_retries}"
                log(f"Post-boot USB check detected {epipe_count}x -32 errors — auto-recycling VM (attempt {self.vm_auto_retries}/2)")
                threading.Thread(target=self.recycle_vm_for_usb, args=("epipe-self-heal",), daemon=True).start()
            else:
                self.usb_healthy = has_xbox and epipe_count == 0
                log(f"Post-boot USB check: has_xbox={has_xbox}, epipe={epipe_count}, svc={svc_active}")
        except Exception:
            pass

    # --- Control Socket Commands (127.0.0.1:27192) ---

    def set_route(self, new_route: str) -> str:
        route = new_route.strip().lower()
        if route not in ("mac", "projector"):
            return f"ERR invalid_route {route}"
        with self.lock:
            changed = route != self.route
            self.route = route
            self._save_route(route)
            if changed:
                self.last_event = f"audio_route:{route}"
                log(f"Audio route -> {route.upper()}")
            self._ensure_audio_locked()
        return f"OK {route}"

    def build_status_dict(self) -> dict[str, object]:
        with self.lock:
            audio_running = self.audio_proc is not None and self.audio_proc.poll() is None
            p2_running = self.p2_proc is not None and self.p2_proc.poll() is None
            vm_running = self._is_vm_running()
            vm_uptime = int(time.monotonic() - self.vm_started_at) if vm_running and self.vm_started_at else 0
            usb_pids = [f"0x{pid:04x}" for _, _, pid in self.usb_devices]
            return {
                "route": self.route,
                "audioStreaming": audio_running,
                "tvOnline": self.tv_online,
                "tvAddr": self.tv_addr,
                "adbReverse": self.reverse_ok,
                "vmRunning": vm_running,
                "vmUptimeSec": vm_uptime,
                "usbPresent": len(self.usb_devices) > 0,
                "usbProducts": usb_pids,
                "usbHealthy": self.usb_healthy,
                "p2RelayRunning": p2_running,
                "lastEvent": self.last_event,
                "pid": os.getpid(),
            }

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
                st = self.build_status_dict()
                reply = (
                    f"OK {st['route']} streaming={int(bool(st['audioStreaming']))} "
                    f"tv_online={int(bool(st['tvOnline']))} vm={int(bool(st['vmRunning']))} "
                    f"usb={int(bool(st['usbPresent']))} p2={int(bool(st['p2RelayRunning']))} "
                    f"healthy={int(bool(st['usbHealthy']))}"
                )
            elif cmd == "STATUS_JSON":
                reply = json.dumps(self.build_status_dict())
            elif cmd == "RECYCLE_USB":
                self.vm_auto_retries = 0
                threading.Thread(target=self.recycle_vm_for_usb, args=("user-request",), daemon=True).start()
                reply = "OK recycling"
            elif cmd == "START_VM":
                threading.Thread(target=self.start_vm, args=("manual",), daemon=True).start()
                reply = "OK starting_vm"
            elif cmd == "STOP_VM":
                threading.Thread(target=self.stop_vm, args=("manual", True), daemon=True).start()
                reply = "OK stopping_vm"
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
        srv.listen(16)
        srv.settimeout(1.0)
        log(f"Control socket ready on 127.0.0.1:{CONTROL_PORT} (initial audio={self.route}, tv={self.tv_addr})")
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

    # --- Main Smart Supervision Loops ---

    def tv_and_sleep_loop(self) -> None:
        prev_wall = time.time()
        prev_mono = time.monotonic()

        while not self.stop_event.is_set():
            now_wall = time.time()
            now_mono = time.monotonic()
            sleep_gap = (now_wall - prev_wall) - (now_mono - prev_mono)
            prev_wall, prev_mono = now_wall, now_mono

            if sleep_gap > 10.0:
                log(f"Detected macOS wake from sleep (~{int(sleep_gap)}s) — refreshing ADB & USB...")
                self.reverse_ok = False
                self.last_event = f"wake_from_sleep:{int(sleep_gap)}s"
                if self._is_vm_running():
                    threading.Thread(target=self.recycle_vm_for_usb, args=("macos-wake",), daemon=True).start()

            online = False
            try:
                # Ask local ADB server (127.0.0.1:5037) first: <2ms, avoids macOS launchd raw LAN restrictions
                res = run_adb(["-s", self.tv_addr, "get-state"], timeout=3.0)
                online = res.returncode == 0 and res.stdout.strip() == "device"
                if not online:
                    run_adb(["connect", self.tv_addr], timeout=3.0)
                    res = run_adb(["-s", self.tv_addr, "get-state"], timeout=3.0)
                    online = res.returncode == 0 and res.stdout.strip() == "device"
            except Exception:
                online = False

            if not online and AUTO_MDNS and (now_mono - self.last_mdns_check) >= 30.0:
                self.last_mdns_check = now_mono
                discovered = discover_mdns_tv_addr(self.preferred_ip)
                if discovered and discovered != self.tv_addr:
                    log(f"mDNS discovered TV stick at {discovered} (was {self.tv_addr})")
                    self.tv_addr = discovered
                    self.reverse_ok = False

            if online:
                self.tv_offline_since = None
                if not self.tv_online:
                    log(f"TV stick online ({self.tv_addr})")
                    self.reverse_ok = False
                    self.last_event = "tv_online"
                if not self.reverse_ok:
                    try:
                        rev_ctrl = run_adb(
                            ["-s", self.tv_addr, "reverse", f"tcp:{CONTROL_PORT}", f"tcp:{CONTROL_PORT}"],
                            timeout=4.0,
                        )
                        rev_rumble = run_adb(
                            ["-s", self.tv_addr, "reverse", "tcp:27190", "tcp:27190"],
                            timeout=4.0,
                        )
                        if rev_ctrl.returncode == 0 and rev_rumble.returncode == 0:
                            self.reverse_ok = True
                            log(f"ADB reverse active: tcp:{CONTROL_PORT} (control) + tcp:27190 (rumble)")
                    except Exception as exc:
                        log(f"ADB reverse failed: {exc}")

                with self.lock:
                    self.tv_online = True
                    self._ensure_audio_locked()
                    self._ensure_p2_relay_locked()
                self.stop_event.wait(3.0)
            else:
                if self.tv_online:
                    log(f"TV stick offline ({self.tv_addr}) — pausing audio/P2 relay")
                    self.tv_offline_since = now_mono
                    self.last_event = "tv_offline"
                elif self.tv_offline_since is None:
                    self.tv_offline_since = now_mono

                self.reverse_ok = False
                with self.lock:
                    self.tv_online = False
                    self._stop_proc_locked("audio")
                    self._stop_proc_locked("p2")

                if (
                    not ALWAYS_RUN_VM
                    and self._is_vm_running()
                    and self.tv_offline_since is not None
                    and (now_mono - self.tv_offline_since) >= TV_OFFLINE_GRACE_SEC
                ):
                    self.stop_vm(reason=f"tv-offline-{int(TV_OFFLINE_GRACE_SEC)}s", manual=False)

                self.stop_event.wait(3.0)

    def usb_and_vm_loop(self) -> None:
        prev_keys: set[tuple[int, int]] = set()
        first_scan = True

        while not self.stop_event.is_set():
            # When TV stick is off and VM isn't forced, sleep cleanly at 0% CPU
            if not self.tv_online and not ALWAYS_RUN_VM:
                self.usb_devices = self.usb.scan_vendor(USB_VENDOR)
                prev_keys = {(b, a) for b, a, _ in self.usb_devices}
                first_scan = True
                self.stop_event.wait(2.5)
                continue

            current_list = self.usb.scan_vendor(USB_VENDOR)
            self.usb_devices = current_list
            current_keys = {(b, a) for b, a, _ in current_list}
            now_mono = time.monotonic()

            if first_scan:
                prev_keys = set(current_keys)
                first_scan = False
                if (current_keys or ALWAYS_RUN_VM) and not self._is_vm_running() and not self.vm_manual_stop:
                    self.start_vm(reason="tv-online-usb-ready")
            else:
                removed = prev_keys - current_keys
                added = current_keys - prev_keys

                if removed:
                    log(f"Xbox USB disconnected ({removed})")
                    self.usb_healthy = False
                    self.usb_unplugged_since = now_mono
                    self.last_event = "usb_disconnected"
                    if self._is_vm_running():
                        qmp_execute("device_del", {"id": QMP_USB_ID})
                    prev_keys.difference_update(removed)

                if added:
                    log(f"Xbox USB plugged in ({added})")
                    self.usb_unplugged_since = None
                    self.vm_auto_retries = 0
                    self.vm_manual_stop = False
                    self.last_event = "usb_plugged_in"
                    prev_keys.update(added)
                    # Let controller firmware complete USB power-on (~0.7s)
                    self.stop_event.wait(0.7)
                    if self._is_vm_running():
                        self.recycle_vm_for_usb(reason="usb-replug")
                    else:
                        self.start_vm(reason="usb-hotplug")

                # If TV is online + USB is present + VM exited unexpectedly, bring it back
                if current_keys and not self._is_vm_running() and not self.vm_manual_stop:
                    self.start_vm(reason="vm-auto-recover")

                # If USB has been unplugged for > USB_UNPLUG_GRACE_SEC, sleep QEMU to save Mac CPU
                if (
                    not current_keys
                    and not ALWAYS_RUN_VM
                    and self._is_vm_running()
                    and self.usb_unplugged_since is not None
                    and (now_mono - self.usb_unplugged_since) >= USB_UNPLUG_GRACE_SEC
                ):
                    self.stop_vm(reason=f"usb-unplugged-{int(USB_UNPLUG_GRACE_SEC)}s", manual=False)

            # Post-boot USB & xpad self-heal check (~10s after VM launch)
            if (
                self._is_vm_running()
                and not self.vm_health_checked
                and current_keys
                and (now_mono - self.vm_started_at) >= 10.0
            ):
                self.verify_vm_usb_health()

            self.stop_event.wait(0.5)

    def shutdown(self) -> None:
        self.stop_event.set()
        with self.lock:
            self._stop_proc_locked("audio")
            self._stop_proc_locked("p2")
        self.stop_vm(reason="supervisor-shutdown", manual=False)
        self.usb.close()


def acquire_single_instance_lock() -> object:
    LOCK_FILE.parent.mkdir(parents=True, exist_ok=True)
    lock_fp = open(LOCK_FILE, "w", encoding="utf-8")
    try:
        fcntl.flock(lock_fp.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        print(f"Another relay-supervisor instance is already running (lock: {LOCK_FILE})", file=sys.stderr)
        sys.exit(1)
    lock_fp.write(f"{os.getpid()}\n")
    lock_fp.flush()
    return lock_fp


def main() -> None:
    if not TV_ADDR_INITIAL:
        print("Error: Set TV_ADDR=<android-tv-ip>:5555", file=sys.stderr)
        sys.exit(1)

    _lock_fp = acquire_single_instance_lock()
    sup = RelaySupervisor(TV_ADDR_INITIAL)

    def handle_sig(_signum: int, _frame: object) -> None:
        log("Received shutdown signal — stopping cleanly...")
        sup.shutdown()

    signal.signal(signal.SIGINT, handle_sig)
    signal.signal(signal.SIGTERM, handle_sig)

    threading.Thread(target=sup.tv_and_sleep_loop, name="tv-sleep-watcher", daemon=True).start()
    threading.Thread(target=sup.usb_and_vm_loop, name="usb-vm-watcher", daemon=True).start()

    sup.serve_control_socket()


if __name__ == "__main__":
    main()
