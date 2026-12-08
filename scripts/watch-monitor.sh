#!/usr/bin/env bash
# Serial monitor for the watch at 115200 baud (does not reset the watch).
# Type t + Enter to send a toggle cmd, s for a screen dump, i for status.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
if [ ! -e /dev/watch ] && [ ! -f /.dockerenv ]; then
  exec "${COMPOSE[@]}" --profile watch run --rm fw "/workspace/scripts/watch-monitor.sh" "$@"
fi
cd "$REPO_ROOT/watch-fw"
exec pio device monitor -e twatch "$@"
