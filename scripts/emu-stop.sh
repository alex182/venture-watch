#!/usr/bin/env bash
# Stops the emulator cleanly (falls back to kill after 30s).
set -euo pipefail
. "$(dirname "$0")/lib.sh"; in_dev "$@"
if adb devices | grep -q '^emulator-5554'; then
  adb -s emulator-5554 emu kill >/dev/null 2>&1 || true
fi
for _ in $(seq 30); do pgrep -f "qemu-system" >/dev/null || { log "stopped"; exit 0; }; sleep 1; done
pkill -f qemu-system || true; log "killed"
