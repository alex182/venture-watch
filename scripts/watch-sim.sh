#!/usr/bin/env bash
# Simulated BLE watch on the emulator's virtual radio (T10). Needs a running emulator.
#   scripts/watch-sim.sh [--encrypt] [--cmd-after-hello light.kitchen] [--log file] ...
# See tools/watch-sim/watch_sim.py for the stdin commands.
set -euo pipefail
. "$(dirname "$0")/lib.sh"; in_dev "$@"
venv=$REPO_ROOT/.cache/watch-sim-venv
req=$REPO_ROOT/tools/watch-sim/requirements.txt
if [ ! -x "$venv/bin/python" ] || ! cmp -s "$req" "$venv/requirements.txt"; then
  log "creating $venv"
  python3 -m venv "$venv"
  "$venv/bin/pip" install -q -r "$req"
  cp "$req" "$venv/requirements.txt"
fi
exec "$venv/bin/python" -u "$REPO_ROOT/tools/watch-sim/watch_sim.py" "$@"
