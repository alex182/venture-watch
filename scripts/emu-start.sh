#!/usr/bin/env bash
# Starts venture_phone headless, waits for boot, disables animations.
# Flags checked against emulator 37.3.10 (`emulator -help`, `-help-gpu`):
# "-gpu swiftshader_indirect" no longer exists; swangle is the software
# renderer for headless use (GLES via ANGLE on SwiftShader).
set -euo pipefail
. "$(dirname "$0")/lib.sh"; in_dev "$@"

GPU="${EMU_GPU:-swangle}"
BOOT_TIMEOUT="${BOOT_TIMEOUT:-300}"
LOG=/tmp/emulator.log

if adb devices | grep -q '^emulator-5554\s*device'; then
  log "emulator-5554 already running"; exit 0
fi
avdmanager list avd -c 2>/dev/null | grep -qx "$AVD_NAME" || "$(dirname "$0")/emu-create.sh"

log "starting $AVD_NAME (gpu=$GPU), log: $LOG"
setsid nohup emulator -avd "$AVD_NAME" -no-window -no-audio -no-boot-anim -no-metrics \
  -no-snapshot -gpu "$GPU" -accel on -port 5554 >"$LOG" 2>&1 < /dev/null &

adb start-server >/dev/null 2>&1
start=$(date +%s)
until [ "$(adb -s emulator-5554 shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do
  if ! pgrep -f "qemu-system.*$AVD_NAME" >/dev/null && ! pgrep -f "emulator.*-avd $AVD_NAME" >/dev/null; then
    tail -20 "$LOG" >&2; die "emulator exited during boot"
  fi
  [ $(( $(date +%s) - start )) -lt "$BOOT_TIMEOUT" ] || { tail -20 "$LOG" >&2; die "boot timed out after ${BOOT_TIMEOUT}s"; }
  sleep 3
done
for s in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb -s emulator-5554 shell settings put global "$s" 0
done
adb -s emulator-5554 shell input keyevent 82 >/dev/null 2>&1 || true   # dismiss keyguard
log "booted in $(( $(date +%s) - start ))s"
adb devices
