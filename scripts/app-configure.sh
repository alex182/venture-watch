#!/usr/bin/env bash
# Debug builds only: point the installed app at Home Assistant without typing the token.
# The token goes over `adb push` as a file (never on an adb command line, see
# docs/decisions.md D4); the app imports it and deletes the file.
#   scripts/app-configure.sh [url] [token-file]
# Defaults: http://homeassistant:8123 (the dev HA, so plain HTTP is allowed) and ha-dev/.token.
set -euo pipefail
. "$(dirname "$0")/lib.sh"; in_dev "$@"
url=${1:-http://homeassistant:8123}
token_file=${2:-$REPO_ROOT/ha-dev/.token}
[ -s "$token_file" ] || die "token file $token_file is missing (run scripts/ha-create-token.sh)"
pkg=com.venturewatch.companion
adb_() { adb ${ANDROID_SERIAL:+-s "$ANDROID_SERIAL"} "$@"; }
allow_http=false; [[ $url == http://* ]] && allow_http=true
dir=/sdcard/Android/data/$pkg/files
adb_ shell mkdir -p "$dir"
adb_ push "$token_file" "$dir/ha-token.txt" >/dev/null
adb_ shell am broadcast -a $pkg.DEBUG_CONFIGURE -n $pkg/.debug.DebugConfigureReceiver \
  --es url "$url" --ez allow_http $allow_http >/dev/null
sleep 2
if adb_ shell ls "$dir/ha-token.txt" >/dev/null 2>&1; then
  adb_ shell rm -f "$dir/ha-token.txt"; die "app did not pick up the token (is the debug build installed?)"
fi
log "configured app for $url"
