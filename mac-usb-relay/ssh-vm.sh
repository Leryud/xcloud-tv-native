#!/usr/bin/env bash
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
SSH_PORT="${SSH_PORT:-2222}"
exec ssh -i "${DIR}/id_ed25519" \
  -o StrictHostKeyChecking=no \
  -o UserKnownHostsFile=/dev/null \
  -o LogLevel=ERROR \
  -p "${SSH_PORT}" \
  "relay@127.0.0.1" "$@"
