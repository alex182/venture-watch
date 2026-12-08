#!/usr/bin/env bash
# Writes a PNG of the emulator screen to stdout:  scripts/emu-screenshot.sh > shot.png
set -euo pipefail
. "$(dirname "$0")/lib.sh"; in_dev "$@"
adb ${ANDROID_SERIAL:+-s "$ANDROID_SERIAL"} exec-out screencap -p
