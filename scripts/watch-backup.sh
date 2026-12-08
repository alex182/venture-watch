#!/usr/bin/env bash
# Back up the watch's whole 16 MB flash before anything is flashed (T15).
# Writes watch-fw/backup/<label>-<date>.bin plus a .sha256 next to it, then has the
# chip compare the file with its own flash. watch-fw/backup/ is git-ignored.
#   scripts/watch-backup.sh [label]      (default label: factory)
# Restore: see watch-fw/README.md.
set -euo pipefail
. "$(dirname "$0")/lib.sh"
in_fw "$@"

label="${1:-factory}"
size=$((0x1000000))
dir="$REPO_ROOT/watch-fw/backup"
out="$dir/$label-$(date +%Y%m%d-%H%M%S).bin"
mkdir -p "$dir"

log "reading $size bytes of flash into $out"
esptool --port /dev/watch --baud 921600 read-flash 0 "$size" "$out"
actual=$(stat -c %s "$out")
[ "$actual" -eq "$size" ] || die "backup is $actual bytes, expected $size"

log "asking the chip to verify the backup against its flash"
esptool --port /dev/watch --baud 921600 verify-flash 0 "$out"

(cd "$dir" && sha256sum "$(basename "$out")" > "$(basename "$out").sha256")
log "backup OK: $out"
cat "$out.sha256"
