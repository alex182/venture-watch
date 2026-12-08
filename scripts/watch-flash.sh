#!/usr/bin/env bash
# Build the watch firmware stub (watch-fw/) and flash it through /dev/watch (T15).
# Refuses to flash unless a verified full-flash factory backup exists
# (scripts/watch-backup.sh). Restore steps: watch-fw/README.md.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
in_fw "$@"

dir="$REPO_ROOT/watch-fw/backup"
backup=$(ls -1 "$dir"/factory-*.bin 2>/dev/null | head -1 || true)
[ -n "$backup" ] || die "no factory backup in watch-fw/backup/: run scripts/watch-backup.sh first"
[ "$(stat -c %s "$backup")" -eq $((0x1000000)) ] || die "$backup is not 16 MB: back up again"
[ -f "$backup.sha256" ] || die "$backup.sha256 is missing: back up again"
(cd "$dir" && sha256sum --quiet -c "$(basename "$backup").sha256") || die "$backup does not match its SHA-256"
log "factory backup OK: $(basename "$backup")"

cd "$REPO_ROOT/watch-fw"
pio run -e twatch -t upload
log "flashed. Serial log: scripts/watch-monitor.sh"
