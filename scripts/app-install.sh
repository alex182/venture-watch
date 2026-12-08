#!/usr/bin/env bash
# Builds the debug APK and installs it on the running emulator (or $ANDROID_SERIAL).
set -euo pipefail
. "$(dirname "$0")/lib.sh"; in_dev "$@"
[ -x "$REPO_ROOT/android/gradlew" ] || die "android/gradlew not found (the Android project arrives in T4)"
cd "$REPO_ROOT/android"
./gradlew --quiet :app:assembleDebug
apk=$(ls -t app/build/outputs/apk/debug/*.apk | head -1)
adb ${ANDROID_SERIAL:+-s "$ANDROID_SERIAL"} install -r -t "$apk"
log "installed $apk"
