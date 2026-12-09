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
TV_A=media_player.living_room  # demo players in ha-dev (stand-ins for the Shields)
TV_B=media_player.lounge_room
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
python3 "$S/ha_test_camera.py" >/dev/null || fail "test camera (camera.test_camera) in Home Assistant"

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
r=$(e2e setup --es transport virtual --es favorites "$FAVORITES" --es weather "${E2E_WEATHER:-weather.dev_weather}" \
  --es tv "$TV_A,$TV_B")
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
  # 7 days, and hours for the days the hourly forecast covers (the dev entity: 36 hours).
  has_hours() { r=$(e2e dump); [[ $r == *"days=7 "* && $r =~ hours=[1-9][0-9]*,[1-9] ]]; }
  if [ "$WEATHER" = weather.dev_weather ]; then
    wait_until 20 has_hours || fail "7 days and hourly forecast on the virtual watch ($r)"
    pass "weather: 7 days and the hourly forecast reach the watch"
  fi
fi

# 10. Cameras: the list reaches the watch, and a picture it asks for arrives as a JPEG of that size
CAMERA=camera.test_camera
has_camera() { r=$(e2e dump); [[ $r == *"cameras=["*"$CAMERA"* ]]; }
wait_until 20 has_camera || fail "$CAMERA in the virtual watch's camera list ($r)"
for size in 112x63 240x240; do
  e2e watch_snap --es eid "$CAMERA" --es size "$size" >/dev/null
  has_picture() { r=$(e2e dump); [[ $r == *"$CAMERA $size:"*":jpeg"* ]]; }
  wait_until 20 has_picture || fail "a $size picture of $CAMERA on the virtual watch ($r)"
done
pass "cameras: $CAMERA listed, and its pictures (list and full screen) reach the watch"

# 11. Find my phone: the watch rings the phone and stops it; Stop on the phone tells the watch
ringing_is() { r=$(e2e dump); [[ $r == *"phone_ringing=$1 watch_says_ringing=$1"* ]]; }
e2e watch_find --es on true >/dev/null
wait_until 10 ringing_is true || fail "the watch's Find phone rings the phone ($r)"
e2e watch_find --es on false >/dev/null
wait_until 10 ringing_is false || fail "the watch stops the ringing ($r)"
e2e watch_find --es on true >/dev/null
wait_until 10 ringing_is true || fail "rings again ($r)"
e2e phone_find_stop >/dev/null
wait_until 10 ringing_is false || fail "Stop on the phone reaches the watch ($r)"
pass "find phone: the watch rings and stops the phone; Stop on the phone reaches the watch"

# 12. Music: what plays on the phone (a pretend player in the debug app) reaches the watch, with
#     its album art; the watch's buttons reach the player and the media volume.
listener=$pkg/$pkg.media.MediaListenerService
media_has() { r=$(e2e dump); for want in "$@"; do [[ $r == *"$want"* ]] || return 1; done; }
adb shell cmd notification disallow_listener "$listener" >/dev/null 2>&1 || true
wait_until 15 media_has "media=active:false|access:false" || fail "no notification access: the watch is told ($r)"
adb shell cmd notification allow_listener "$listener"
e2e media_session_start >/dev/null
wait_until 15 media_has "access:true" "title:Test song number 1" "artist:Test artist" "playing:true" \
  "dur:180000" || fail "the playing song on the virtual watch ($r)"
[[ $r =~ \|art:([0-9a-f]+) ]] || fail "album art key ($r)"
art1=${BASH_REMATCH[1]}
e2e watch_snap --es eid media --es size 96x96 >/dev/null
wait_until 15 media_has "media 96x96:" || fail "album art on the virtual watch ($r)"
[[ $r =~ media\ 96x96:[0-9]+:jpeg ]] || fail "album art is a JPEG ($r)"
e2e watch_media --es cmd toggle >/dev/null
wait_until 10 media_has "player_ops=pause" "playing:false" || fail "pause from the watch ($r)"
e2e watch_media --es cmd toggle >/dev/null
wait_until 10 media_has "player_ops=pause,play" "playing:true" || fail "play from the watch ($r)"
e2e watch_media --es cmd next >/dev/null
wait_until 10 media_has "play,next" "title:Test song number 2" || fail "next from the watch ($r)"
[[ $r =~ \|art:([0-9a-f]+) && ${BASH_REMATCH[1]} != "$art1" ]] || fail "new album art key for the next song ($r)"
e2e watch_media --es cmd prev >/dev/null
wait_until 10 media_has "next,prev" "title:Test song number 1" || fail "previous from the watch ($r)"
e2e watch_media --es cmd queue >/dev/null
wait_until 10 media_has "queue=1:Test song number 1,2:Test song number 2," "|cur:1" || fail "the queue on the virtual watch ($r)"
e2e watch_media --es cmd play_item --es qid 4 >/dev/null
wait_until 10 media_has "prev,item4" "title:Test song number 4" || fail "a song from the queue, from the watch ($r)"
[[ $r =~ \|vol:([0-9]+)\| ]] || fail "volume ($r)"
vol0=${BASH_REMATCH[1]}
step=down; [ "$vol0" -lt 50 ] && step=up
e2e watch_media --es cmd "vol_$step" >/dev/null
vol_moved() { media_has "|vol:" && [[ $r =~ \|vol:([0-9]+)\| && ${BASH_REMATCH[1]} != "$vol0" ]]; }
wait_until 10 vol_moved || fail "volume $step from the watch ($r)"
vol1=${BASH_REMATCH[1]}
e2e watch_media --es cmd mute >/dev/null
wait_until 10 media_has "muted:true" || fail "mute from the watch ($r)"
e2e watch_media --es cmd mute >/dev/null
wait_until 10 media_has "|vol:$vol1|muted:false" || fail "unmute from the watch ($r)"
e2e watch_media --es cmd "vol_$([ $step = up ] && echo down || echo up)" >/dev/null
wait_until 10 media_has "|vol:$vol0|" || fail "volume back to $vol0% ($r)"
e2e media_session_stop >/dev/null
wait_until 10 media_has "media=active:false|access:true" || fail "the player stopped: nothing playing ($r)"
pass "music: song, album art, play/pause, next/previous, queue and a song from it, volume $vol0% -> $vol1% -> $vol0%, mute"

# 12b. TV: two Home Assistant media players (demo stand-ins for the Shields) reach the watch's TV
#      app with what they play and their pictures; the watch's buttons control each of them.
ha_call() { python3 "$S/ha_rest.py" POST "/api/services/media_player/$1" "{\"entity_id\": \"$2\"${3:+, $3}}" >/dev/null; }
for tv in "$TV_A" "$TV_B"; do ha_call turn_on "$tv"; ha_call media_play "$tv"; done
ha_call volume_set "$TV_A" '"volume_level": 0.5'  # the demo TV (TV_B) has no volume
ha_call volume_mute "$TV_A" '"is_volume_muted": false'
ha_call media_previous_track "$TV_B" 2>/dev/null || true  # back to episode 1 if an earlier run moved on
tv_has() { r=$(e2e dump); for want in "$@"; do [[ $r == *"$want"* ]] || return 1; done; }
wait_until 15 tv_has "tvs=[$TV_A|Living Room|playing|app:YouTube" ",$TV_B|Lounge room|playing|app:Netflix|title:Chapter 1|sub:House of Cards S1 E1" \
  || fail "both TVs on the virtual watch, with what they play ($r)"
e2e watch_snap --es eid "$TV_B" --es size 96x96 >/dev/null
wait_until 20 tv_has "$TV_B 96x96:" || fail "the picture of what $TV_B plays on the virtual watch ($r)"
[[ $r =~ $TV_B\ 96x96:[0-9]+:jpeg ]] || fail "the TV picture is a JPEG ($r)"
e2e watch_tv --es eid "$TV_A" --es cmd toggle >/dev/null
wait_until 10 tv_has "$TV_A|Living Room|paused" "tv_result=ok" || fail "pause $TV_A from the watch ($r)"
[ "$(state_of "$TV_A")" = paused ] || fail "$TV_A paused in Home Assistant"
e2e watch_tv --es eid "$TV_A" --es cmd toggle >/dev/null
wait_until 10 tv_has "$TV_A|Living Room|playing" || fail "play $TV_A from the watch ($r)"
e2e watch_tv --es eid "$TV_B" --es cmd next >/dev/null
wait_until 10 tv_has "title:Chapter 2" || fail "next episode on $TV_B from the watch ($r)"
e2e watch_tv --es eid "$TV_B" --es cmd prev >/dev/null
wait_until 10 tv_has "title:Chapter 1" || fail "previous episode on $TV_B from the watch ($r)"
e2e watch_tv --es eid "$TV_A" --es cmd vol_up >/dev/null
wait_until 10 tv_has "$TV_A|Living Room|playing|" "|vol:60|" || fail "volume up on $TV_A from the watch ($r)"
e2e watch_tv --es eid "$TV_A" --es cmd vol_down >/dev/null
wait_until 10 tv_has "|vol:50|muted:false" || fail "volume down on $TV_A from the watch ($r)"
e2e watch_tv --es eid "$TV_A" --es cmd mute >/dev/null
wait_until 10 tv_has "|vol:50|muted:true" || fail "mute $TV_A from the watch ($r)"
e2e watch_tv --es eid "$TV_A" --es cmd mute >/dev/null
wait_until 10 tv_has "|vol:50|muted:false" || fail "unmute $TV_A from the watch ($r)"
e2e watch_tv --es eid "$TV_B" --es cmd power >/dev/null
wait_until 10 tv_has "$TV_B|Lounge room|off|app:null|title:null" || fail "turn $TV_B off from the watch ($r)"
e2e watch_tv --es eid "$TV_B" --es cmd power >/dev/null
wait_until 10 tv_has "$TV_B|Lounge room|playing" || fail "turn $TV_B on from the watch ($r)"
e2e watch_tv --es eid media_player.walkman --es cmd toggle >/dev/null
wait_until 10 tv_has "tv_result=unknown_entity" || fail "a player the watch doesn't show is refused ($r)"
[ "$(state_of media_player.walkman)" = playing ] || fail "media_player.walkman untouched"
pass "TV: both players with what they play and a picture; play/pause, next/previous, volume, mute, power from the watch"

# 13. Steps: the goal reaches the watch; the watch's steps by hour reach the phone, which keeps
#     the larger count per hour; a reminder tells the watch how many are left.
today=$(adb shell date +%F | tr -d '\r')
wait_until 10 media_has "step_goal=10000" || fail "the step goal (10,000 by default) on the virtual watch ($r)"
hours=$(python3 -c "print(','.join(str(500 if h in (8, 9) else 0) for h in range(24)))")
e2e watch_steps --es date "$today" --es hours "$hours" >/dev/null
wait_until 10 media_has "phone_steps=" "$today:1000" || fail "the watch's steps for today on the phone ($r)"
less=$(python3 -c "print(','.join(str(100 if h == 9 else 0) for h in range(24)))")
e2e watch_steps --es date "$today" --es hours "$less" >/dev/null
sleep 1
media_has "$today:1000" || fail "a smaller count from the watch doesn't lower the phone's ($r)"
r=$(e2e steps_remind_now)
[[ $r == *"steps reminder: 1,000 steps (Ok)"* ]] || fail "the steps reminder is sent ($r)"
wait_until 10 media_has "notifications=[1,000 steps" || fail "the steps reminder on the virtual watch ($r)"
pass "steps: goal to the watch, steps by hour to the phone, reminder \"1,000 steps, 9,000 to go\""

# 13b. Brightness: automatic follows the phone's light (a pretend reading here), by hand from the
#      app or from the watch, and back to automatic from the watch.
e2e brightness --es set auto >/dev/null
e2e ambient_lux --es lux 0 >/dev/null
wait_until 10 tv_has "brightness=10:auto" || fail "dark around the phone: the watch at 10% ($r)"
e2e ambient_lux --es lux 1000 >/dev/null
wait_until 10 tv_has "brightness=100:auto" || fail "daylight around the phone: the watch at 100% ($r)"
e2e brightness --es set 40 >/dev/null
wait_until 10 tv_has "brightness=40:manual" || fail "40% by hand from the app ($r)"
e2e watch_brightness --es set 70 >/dev/null
wait_until 10 tv_has "brightness=70:manual" || fail "70% by hand from the watch, kept by the phone ($r)"
e2e watch_brightness --es set auto >/dev/null
wait_until 10 tv_has "brightness=100:auto" || fail "back to automatic from the watch ($r)"
e2e ambient_lux --es lux sensor >/dev/null
pass "brightness: follows the phone's light (10% dark, 100% daylight), by hand from the app and the watch, automatic again"

# 14. Watch screen lock: the double-press wake time from Settings reaches the watch
r=$(e2e dump); [[ $r == *"wake=10 lock=10 "* ]] || fail "wake and auto-lock (10 s defaults) on the virtual watch ($r)"
pass "watch settings: wake time and auto-lock reach the watch"

trap - ERR
summary
echo "E2E PASSED"
