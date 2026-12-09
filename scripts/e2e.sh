#!/usr/bin/env bash
# T16: one command proves the Phase 1 path on the emulator with the virtual watch:
#   HA notify script -> app -> watch, and watch button -> app -> HA light.
#   scripts/e2e.sh [light] [favorites]   (from the host or inside the dev container)
#   defaults: light.kitchen  light.kitchen,light.bedroom,switch.coffee_maker,lock.front_door
#   (or E2E_LIGHT / E2E_FAVORITES). The switch and lock checks run when those are favorites.
# Starts Home Assistant and the emulator if needed, installs the debug APK, configures it
# (token pushed as a file, never on a command line: docs/decisions.md D4), starts the bridge
# service, then checks both directions. Prints a summary; exits non-zero on the first failure.
# Debug-only hooks used: DebugConfigureReceiver DEBUG_CONFIGURE and DEBUG_E2E (src/debug only).
set -euo pipefail
. "$(dirname "$0")/lib.sh"
if [ ! -f /.dockerenv ]; then
  log "starting Home Assistant and the dev container"
  "${COMPOSE[@]}" up -d homeassistant dev >/dev/null
fi
LIGHT=${1:-${E2E_LIGHT:-light.kitchen}}
FAVORITES=${2:-${E2E_FAVORITES:-light.kitchen,light.bedroom,switch.coffee_maker,lock.front_door}}
SWITCH=switch.coffee_maker
LOCK=lock.front_door
in_dev "$LIGHT" "$FAVORITES"
pkg=com.venturewatch.companion
export ANDROID_SERIAL=${ANDROID_SERIAL:-emulator-5554}
S="$REPO_ROOT/scripts"
results=()

summary() {
  printf '\n== e2e summary ==\n'
  printf '%s\n' "${results[@]}"
}
pass() { results+=("PASS  $1"); log "PASS $1"; }
trap 'summary; echo "E2E FAILED (unexpected error on line $LINENO)"' ERR
fail() { trap - ERR; results+=("FAIL  $1"); log "FAIL $1"; summary; echo "E2E FAILED"; exit 1; }

# e2e <op> [extra am args...]: runs a DEBUG_E2E op and prints its VentureE2E result line.
seq=0
e2e() {
  local op=$1; shift
  seq=$((seq + 1))
  local tag="op=$op seq=$$-$seq"
  adb shell am broadcast -a $pkg.DEBUG_E2E -n $pkg/.debug.DebugConfigureReceiver \
    --es op "$op" --es seq "$$-$seq" "$@" >/dev/null
  for _ in $(seq 50); do
    local line
    line=$(adb logcat -d -s VentureE2E:I | grep -o "$tag .*" | tail -1 || true)
    [ -n "$line" ] && { echo "$line"; return 0; }
    sleep 0.1
  done
  echo "$tag: no answer"
}

# wait_until <seconds> <command...>: polls every 0.5 s.
wait_until() {
  local end=$((SECONDS + $1)); shift
  until "$@"; do [ $SECONDS -ge $end ] && return 1; sleep 0.5; done
}

state_of() { python3 "$S/ha_rest.py" GET "/api/states/$1" 2>/dev/null | jq -r .state || echo unknown; }
light_state() { state_of "$LIGHT"; }

# 1. Home Assistant
if [ ! -s "$REPO_ROOT/ha-dev/.token" ]; then
  log "no ha-dev/.token yet: onboarding the dev Home Assistant"
  python3 "$S/ha_onboard.py" >/dev/null || fail "Home Assistant onboarding"
fi
wait_until 180 python3 "$S/ha_rest.py" GET /api/ >/dev/null 2>&1 || fail "Home Assistant is up (http://homeassistant:8123)"
pass "Home Assistant is up"

# 2. Emulator, app
"$S/emu-start.sh" >/dev/null || fail "emulator started"
pass "emulator running"
"$S/app-install.sh" >/dev/null || fail "debug APK installed"
pass "debug APK installed"
for p in POST_NOTIFICATIONS BLUETOOTH_CONNECT BLUETOOTH_SCAN ACCESS_LOCAL_NETWORK; do
  adb shell pm grant $pkg android.permission.$p >/dev/null 2>&1 || true
done

# 3. Configure: HA URL + token file, virtual watch, favorites
"$S/app-configure.sh" >/dev/null 2>&1 || fail "app configured with the HA URL and token"
r=$(e2e setup --es transport virtual --es favorites "$FAVORITES" --es weather "${E2E_WEATHER:-weather.dev_weather}")
[[ $r == *"transport=Virtual"* && $r == *"$LIGHT"* ]] || fail "virtual watch and favorites selected ($r)"
pass "app configured: dev HA, virtual watch, favorites $FAVORITES"

# 4. Bridge service (started from the app on screen, as a user would)
adb shell am start -W -n $pkg/.MainActivity >/dev/null
e2e start_bridge >/dev/null
ready() { r=$(e2e dump); [[ $r == *"ha=Connected"* && $r == *"link=Connected"* && $r == *"bridge=true"* ]]; }
wait_until 45 ready || fail "bridge running, HA and virtual watch connected ($r)"
pass "BridgeService running, HA and virtual watch connected"
adb shell input keyevent KEYCODE_HOME # the rest runs with the app in the background

# 5. HA -> watch: notify_watch over REST reaches the virtual watch
title="E2E $(date +%H:%M:%S)"
t0=$(date +%s%N)
python3 "$S/ha_rest.py" POST /api/services/script/notify_watch \
  "{\"title\": \"$title\", \"message\": \"End-to-end test\", \"tag\": \"e2e\"}" >/dev/null || fail "notify_watch called"
got_notify() { r=$(e2e dump); [[ $r == *"$title"* ]]; }
wait_until 15 got_notify || fail "virtual watch received \"$title\" ($r)"
pass "virtual watch received \"$title\" in $(( ($(date +%s%N) - t0) / 1000000 )) ms"

# 6. watch -> HA: a toggle on the virtual watch flips the light in HA
before=$(light_state)
t0=$(date +%s%N)
e2e watch_toggle --es eid "$LIGHT" >/dev/null
flipped() { now=$(light_state); [ "$now" != "$before" ]; }
wait_until 10 flipped || fail "$LIGHT flipped in HA after the watch toggle (still $before)"
ms=$(( ($(date +%s%N) - t0) / 1000000 ))
shows() { r=$(e2e dump); [[ $r == *"$LIGHT:$now"* ]]; }
wait_until 5 shows || fail "virtual watch shows $LIGHT $now ($r)"
pass "watch toggle: $LIGHT $before -> $now in HA in $ms ms, and the watch shows it"
python3 "$S/ha_rest.py" POST /api/services/light/toggle "{\"entity_id\": \"$LIGHT\"}" >/dev/null || true # put it back

# 7. Switch: one press flips it in HA
if [[ ,$FAVORITES, == *",$SWITCH,"* ]]; then
  before=$(state_of $SWITCH)
  e2e watch_toggle --es eid $SWITCH >/dev/null
  sw_flipped() { now=$(state_of $SWITCH); [ "$now" != "$before" ]; }
  wait_until 10 sw_flipped || fail "$SWITCH flipped in HA after one press (still $before)"
  pass "switch: $SWITCH $before -> $now in HA after one press"
  python3 "$S/ha_rest.py" POST /api/services/switch/toggle "{\"entity_id\": \"$SWITCH\"}" >/dev/null || true
fi

# 8. Lock: one press on a locked lock only asks; a second press unlocks; one press locks again
if [[ ,$FAVORITES, == *",$LOCK,"* ]]; then
  python3 "$S/ha_rest.py" POST /api/services/lock/lock "{\"entity_id\": \"$LOCK\"}" >/dev/null
  shows_locked() { r=$(e2e dump); [[ $r == *"$LOCK:locked"* ]]; }
  wait_until 10 shows_locked || fail "virtual watch shows $LOCK locked ($r)"
  r=$(e2e watch_toggle --es eid $LOCK)
  sleep 1
  [ "$(state_of $LOCK)" = locked ] || fail "$LOCK stayed locked after one press"
  r=$(e2e dump); [[ $r == *"confirm=$LOCK"* ]] || fail "virtual watch asks to press again ($r)"
  e2e watch_toggle --es eid $LOCK >/dev/null
  is_unlocked() { [ "$(state_of $LOCK)" = unlocked ]; }
  wait_until 10 is_unlocked || fail "$LOCK unlocked after the second press (still $(state_of $LOCK))"
  e2e watch_toggle --es eid $LOCK >/dev/null
  is_locked() { [ "$(state_of $LOCK)" = locked ]; }
  wait_until 10 is_locked || fail "$LOCK locked again with one press"
  pass "lock: first press only asks, second press unlocks, one press locks again"
fi

# 9. Weather: the chosen HA weather entity and its daily forecast reach the watch
WEATHER="${E2E_WEATHER:-weather.dev_weather}"
if [ "$WEATHER" != none ]; then
  has_weather() { r=$(e2e dump); [[ $r == *"weather=21C|Partly cloudy|Today:Rain:24/15,"* ]]; }
  wait_until 20 has_weather || fail "weather from $WEATHER on the virtual watch ($r)"
  pass "weather: $WEATHER now and the forecast reach the watch"
fi

# 10. Watch screen lock: the double-press wake time from Settings reaches the watch
r=$(e2e dump); [[ $r == *"wake=10 lock=10 "* ]] || fail "wake and auto-lock (10 s defaults) on the virtual watch ($r)"
pass "watch settings: wake time and auto-lock reach the watch"

trap - ERR
summary
echo "E2E PASSED"
