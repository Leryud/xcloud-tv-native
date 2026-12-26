#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
VM_RAM="${VM_RAM:-512}"
VM_CPUS="${VM_CPUS:-2}"
SSH_PORT="${SSH_PORT:-2222}"
USB_VENDOR="${USB_VENDOR:-0x045e}"
USB_PRODUCT="${USB_PRODUCT:-}"
QMP_SOCK="${QMP_SOCK:-${DIR}/qmp.sock}"
VM_AUTO_RESTART="${VM_AUTO_RESTART:-1}"
QEMU_SHARE="$(brew --prefix qemu)/share/qemu"
LIBUSB_DYLIB="$(brew --prefix libusb)/lib/libusb-1.0.dylib"

STOPPING=0
QEMU_PID=""

cleanup() {
  STOPPING=1
  if [[ -n "${QEMU_PID}" ]] && kill -0 "${QEMU_PID}" 2>/dev/null; then
    kill -TERM "${QEMU_PID}" 2>/dev/null || true
    wait "${QEMU_PID}" 2>/dev/null || true
  fi
  rm -f "${QMP_SOCK}"
  exit 0
}
trap cleanup INT TERM

preconfig_xbox_usb() {
  # macOS leaves vendor-specific (class 0xff) Xbox USB devices without IOUSBHostInterface nodes
  # (or with stale interface state after unplug/replug). Force cfg=1 before starting QEMU.
  python3 - "${USB_VENDOR}" "${LIBUSB_DYLIB}" <<'PY' || true
import ctypes, sys, time
vid = int(sys.argv[1], 0)
try:
    lib = ctypes.CDLL(sys.argv[2])
except OSError:
    sys.exit(0)
class DevDesc(ctypes.Structure):
    _fields_ = [
        ("bLength", ctypes.c_uint8), ("bDescriptorType", ctypes.c_uint8),
        ("bcdUSB", ctypes.c_uint16), ("bDeviceClass", ctypes.c_uint8),
        ("bDeviceSubClass", ctypes.c_uint8), ("bDeviceProtocol", ctypes.c_uint8),
        ("bMaxPacketSize0", ctypes.c_uint8), ("idVendor", ctypes.c_uint16),
        ("idProduct", ctypes.c_uint16), ("bcdDevice", ctypes.c_uint16),
        ("iManufacturer", ctypes.c_uint8), ("iProduct", ctypes.c_uint8),
        ("iSerialNumber", ctypes.c_uint8), ("bNumConfigurations", ctypes.c_uint8),
    ]
lib.libusb_init.argtypes = [ctypes.POINTER(ctypes.c_void_p)]
lib.libusb_init.restype = ctypes.c_int
lib.libusb_exit.argtypes = [ctypes.c_void_p]
lib.libusb_get_device_list.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.POINTER(ctypes.c_void_p))]
lib.libusb_get_device_list.restype = ctypes.c_ssize_t
lib.libusb_free_device_list.argtypes = [ctypes.POINTER(ctypes.c_void_p), ctypes.c_int]
lib.libusb_get_device_descriptor.argtypes = [ctypes.c_void_p, ctypes.POINTER(DevDesc)]
lib.libusb_get_device_descriptor.restype = ctypes.c_int
lib.libusb_open.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_void_p)]
lib.libusb_open.restype = ctypes.c_int
lib.libusb_close.argtypes = [ctypes.c_void_p]
lib.libusb_set_configuration.argtypes = [ctypes.c_void_p, ctypes.c_int]
lib.libusb_set_configuration.restype = ctypes.c_int
ctx = ctypes.c_void_p()
if lib.libusb_init(ctypes.byref(ctx)) != 0:
    sys.exit(0)
devs = ctypes.POINTER(ctypes.c_void_p)()
cnt = lib.libusb_get_device_list(ctx, ctypes.byref(devs))
for i in range(max(0, cnt)):
    desc = DevDesc()
    if lib.libusb_get_device_descriptor(devs[i], ctypes.byref(desc)) == 0 and desc.idVendor == vid:
        h = ctypes.c_void_p()
        if lib.libusb_open(devs[i], ctypes.byref(h)) == 0:
            lib.libusb_set_configuration(h, 1)
            time.sleep(0.30)
            lib.libusb_close(h)
if cnt >= 0:
    lib.libusb_free_device_list(devs, 1)
lib.libusb_exit(ctx)
PY
}

USB_ARGS=(-device qemu-xhci,id=xhci)
if [[ -n "$USB_PRODUCT" ]]; then
  USB_ARGS+=(-device "usb-host,id=xbox0,bus=xhci.0,vendorid=${USB_VENDOR},productid=${USB_PRODUCT},guest-reset=false")
else
  USB_ARGS+=(-device "usb-host,id=xbox0,bus=xhci.0,vendorid=${USB_VENDOR},guest-reset=false")
fi

while true; do
  preconfig_xbox_usb
  rm -f "${QMP_SOCK}"

  SEED_ARGS=()
  if [[ -f "${DIR}/seed.iso" && ! -f "${DIR}/.cloud-init-done" ]]; then
    SEED_ARGS=(-drive "if=virtio,format=raw,media=cdrom,readonly=on,file=${DIR}/seed.iso")
  fi

  qemu-system-aarch64 \
    -name xbox-relay \
    -machine virt,accel=hvf,highmem=on \
    -cpu host \
    -smp "${VM_CPUS}" \
    -m "${VM_RAM}" \
    -nographic \
    -drive "if=pflash,format=raw,readonly=on,file=${QEMU_SHARE}/edk2-aarch64-code.fd" \
    -drive "if=pflash,format=raw,file=${DIR}/efi-vars.fd" \
    -drive "if=virtio,format=qcow2,file=${DIR}/vm-disk.qcow2" \
    "${SEED_ARGS[@]+"${SEED_ARGS[@]}"}" \
    -netdev "user,id=net0,hostfwd=tcp:127.0.0.1:${SSH_PORT}-:22,hostfwd=tcp:127.0.0.1:27190-:27190" \
    -device virtio-net-pci,netdev=net0 \
    -qmp "unix:${QMP_SOCK},server=on,wait=off" \
    "${USB_ARGS[@]}" &
  QEMU_PID=$!
  wait "${QEMU_PID}" || true
  QEMU_PID=""

  if [[ "${STOPPING}" == "1" || "${VM_AUTO_RESTART}" != "1" ]]; then
    break
  fi
  echo "[start-vm] QEMU exited cleanly (e.g. USB hotplug recycle) — rebooting fresh libusb context in 1s..."
  sleep 1
done
