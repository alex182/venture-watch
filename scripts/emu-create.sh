#!/usr/bin/env bash
# Creates the AVD "venture_phone" from the installed system image, if missing.
set -euo pipefail
. "$(dirname "$0")/lib.sh"; in_dev "$@"

if avdmanager list avd -c 2>/dev/null | grep -qx "$AVD_NAME"; then
  log "AVD $AVD_NAME already exists"; exit 0
fi
log "creating AVD $AVD_NAME from $SYSTEM_IMAGE"
echo no | avdmanager create avd -n "$AVD_NAME" -k "$SYSTEM_IMAGE" -d pixel_7 >/dev/null
cfg="$ANDROID_AVD_HOME/$AVD_NAME.avd/config.ini"
# Headless-friendly settings: enough RAM, no camera, keep data small.
cat >> "$cfg" <<CFG
hw.ramSize=4096
disk.dataPartition.size=6G
hw.camera.back=none
hw.camera.front=none
hw.audioInput=no
hw.keyboard=yes
CFG
log "created $cfg"
