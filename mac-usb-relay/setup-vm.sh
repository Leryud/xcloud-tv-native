#!/usr/bin/env bash
set -euo pipefail

# One-time setup for the ultra-lightweight headless Debian 13 ARM64 QEMU VM on Apple Silicon.
# Requires: brew install qemu

DIR="$(cd "$(dirname "$0")" && pwd)"
IMAGE_URL="${IMAGE_URL:-https://cloud.debian.org/images/cloud/trixie/latest/debian-13-generic-arm64.qcow2}"
BASE_IMAGE="${DIR}/debian-13-generic-arm64.qcow2"
VM_DISK="${DIR}/vm-disk.qcow2"
EFI_VARS="${DIR}/efi-vars.fd"
SEED_DIR="${DIR}/seed"
SEED_ISO="${DIR}/seed.iso"
SSH_KEY="${DIR}/id_ed25519"
QEMU_SHARE="$(brew --prefix qemu)/share/qemu"

command -v qemu-system-aarch64 >/dev/null || { echo "Install QEMU first: brew install qemu"; exit 1; }
command -v hdiutil >/dev/null || { echo "hdiutil (macOS) is required to build seed.iso"; exit 1; }

if [[ ! -f "${BASE_IMAGE}" ]]; then
  echo "Downloading Debian 13 ARM64 generic image (includes xpad & USB modules)..."
  curl -fSL -o "${BASE_IMAGE}" "${IMAGE_URL}"
fi

if [[ ! -f "${SSH_KEY}" ]]; then
  ssh-keygen -t ed25519 -N "" -f "${SSH_KEY}" -C "xbox-tv-relay"
fi

if [[ ! -f "${VM_DISK}" ]]; then
  qemu-img create -f qcow2 -F qcow2 -b "$(basename "${BASE_IMAGE}")" "${VM_DISK}" 6G
fi

if [[ ! -f "${EFI_VARS}" ]]; then
  cp "${QEMU_SHARE}/edk2-arm-vars.fd" "${EFI_VARS}"
fi

PUB_KEY="$(cat "${SSH_KEY}.pub")"
mkdir -p "${SEED_DIR}"
cat > "${SEED_DIR}/meta-data" <<'EOF'
instance-id: xbox-relay-01
local-hostname: xbox-relay
EOF

cat > "${SEED_DIR}/user-data" <<EOF
#cloud-config
hostname: xbox-relay
manage_etc_hosts: true
users:
  - name: relay
    gecos: Xbox Relay User
    groups: [sudo, input, plugdev]
    sudo: ALL=(ALL) NOPASSWD:ALL
    shell: /bin/bash
    ssh_authorized_keys:
      - ${PUB_KEY}
ssh_pwauth: false
package_update: false
runcmd:
  - fallocate -l 512M /swapfile
  - chmod 600 /swapfile
  - mkswap /swapfile
  - swapon /swapfile
  - echo '/swapfile none swap sw 0 0' >> /etc/fstab
EOF

rm -f "${SEED_ISO}" "${DIR}/.cloud-init-done"
hdiutil makehybrid -o "${SEED_ISO}" -hfs -joliet -iso -default-volume-name cidata "${SEED_DIR}"

echo ""
echo "VM image ready!"
echo "Next steps:"
echo "  1. Start the VM in a terminal:  ./start-vm.sh"
echo "  2. In another terminal, run:    TV_ADDR=<tv-ip>:5555 ./provision-vm.sh"
