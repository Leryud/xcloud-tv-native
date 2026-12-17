#!/usr/bin/env bash
set -euo pipefail

# Provisions the booted Debian 13 ARM64 VM with:
# - xpad (wired Xbox One Model 1697) + dlundqvist/xone (wireless USB adapter + firmware)
# - adb + latest Genymobile/scrcpy built from source (SDL3, >= 2.7 for --gamepad=uhid)
# - scrcpy-gamepad.service systemd auto-reconnect relay

DIR="$(cd "$(dirname "$0")" && pwd)"
TV_ADDR="${TV_ADDR:?Set TV_ADDR=<android-tv-ip>:5555 before running provision-vm.sh}"

echo "Waiting for VM cloud-init to finish..."
"${DIR}/ssh-vm.sh" "cloud-init status --wait"
touch "${DIR}/.cloud-init-done"

echo "Installing driver and scrcpy build dependencies..."
"${DIR}/ssh-vm.sh" "sudo apt-get update && sudo DEBIAN_FRONTEND=noninteractive apt-get install -y \
  usbutils evtest joystick dkms git curl cabextract libarchive-tools build-essential \
  linux-headers-\$(uname -r) adb ffmpeg libsdl3-dev libavcodec-dev libavdevice-dev \
  libavformat-dev libavutil-dev libswresample-dev libusb-1.0-0-dev pkg-config \
  meson ninja-build gcc"

echo "Installing dlundqvist/xone DKMS driver + wireless dongle firmware..."
"${DIR}/ssh-vm.sh" "if [[ ! -d ~/xone ]]; then git clone --depth=1 https://github.com/dlundqvist/xone.git ~/xone; fi
cd ~/xone && sudo ./install.sh && sudo ./install/firmware.sh --skip-disclaimer
cat <<'EOF' | sudo tee /etc/modprobe.d/xone-blacklist.conf >/dev/null
# Use built-in xpad for wired Xbox One controllers (sends GIP power-on immediately),
# while keeping xone_dongle available for the Microsoft Xbox Wireless USB Adapter.
blacklist xone_wired
EOF
sudo modprobe -r xone_wired 2>/dev/null || true
sudo modprobe xpad"

echo "Building latest scrcpy from source..."
"${DIR}/ssh-vm.sh" "if [[ ! -d ~/scrcpy ]]; then git clone --depth=1 https://github.com/Genymobile/scrcpy ~/scrcpy; fi
cd ~/scrcpy && rm -rf build-auto && ./install_release.sh && scrcpy --version"

echo "Installing scrcpy-gamepad.service and rumble-bridge targeting ${TV_ADDR}..."
cat "${DIR}/rumble-bridge.py" | "${DIR}/ssh-vm.sh" "sudo tee /usr/local/bin/rumble-bridge.py >/dev/null && sudo chmod +x /usr/local/bin/rumble-bridge.py"
"${DIR}/ssh-vm.sh" "cat <<EOF | sudo tee /etc/default/scrcpy-gamepad >/dev/null
TV_ADDR=${TV_ADDR}
EOF
cat <<'EOF' | sudo tee /etc/systemd/system/scrcpy-gamepad.service >/dev/null
[Unit]
Description=Headless scrcpy UHID Xbox Gamepad Relay
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=relay
Group=input
Environment=HOME=/home/relay
Environment=SDL_VIDEO_DRIVER=dummy
Environment=SDL_AUDIO_DRIVER=dummy
Environment=SDL_VIDEODRIVER=dummy
Environment=SDL_AUDIODRIVER=dummy
EnvironmentFile=-/etc/default/scrcpy-gamepad
ExecStartPre=-/usr/bin/adb connect \${TV_ADDR}
ExecStartPre=-/usr/bin/adb -s \${TV_ADDR} reverse tcp:27190 tcp:27190
ExecStart=/usr/local/bin/scrcpy --no-video --no-audio --gamepad=uhid -s \${TV_ADDR}
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF
cat <<'EOF' | sudo tee /etc/systemd/system/scrcpy-rumble.service >/dev/null
[Unit]
Description=Xbox Controller evdev FF_RUMBLE Bridge for xcloud-tv-native
After=network-online.target

[Service]
Type=simple
User=relay
Group=input
ExecStart=/usr/bin/python3 /usr/local/bin/rumble-bridge.py
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
EOF
sudo systemctl daemon-reload
sudo apt-get clean"

echo ""
echo "Provisioning complete!"
echo "Next steps:"
echo "  1. Pair/authorize ADB from inside the VM:"
echo "       ./ssh-vm.sh \"adb pair <tv-ip>:<pair-port> <6-digit-code> && adb connect ${TV_ADDR}\""
echo "  2. Enable the auto-reconnect relay:"
echo "       ./ssh-vm.sh \"sudo systemctl enable --now scrcpy-gamepad.service\""
