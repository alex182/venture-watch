# Venture Watch Companion

An Android app that connects Home Assistant to a LilyGO T-Watch 2020 V3 over Bluetooth Low Energy. It forwards notifications from Home Assistant to the watch, and lets you control lights from the watch.

All building and testing happens in Docker. See [docker/README.md](docker/README.md) to get started:

```bash
scripts/host-check.sh
cd docker && docker compose build dev && docker compose up -d dev
```

| Folder | Contents |
|---|---|
| `docker/` | dev container and compose file |
| `scripts/` | host check, emulator and helper scripts |
| `ha-dev/` | config for the throwaway Home Assistant dev instance |
| `android/` | the Android app (from T4) |
| `watch-fw/` | minimal watch firmware stub (T15): `scripts/watch-backup.sh`, `watch-flash.sh`, `watch-monitor.sh`, `watch-screenshot.py`, `ble-probe.py` (see watch-fw/README.md) |
| `docs/` | protocol and setup docs ([ha-setup.md](docs/ha-setup.md): Home Assistant scripts and automations) |

## End-to-end check

```bash
scripts/e2e.sh        # from the host; about 30 s from a clean `docker compose down`
```

It starts Home Assistant and the emulator, installs the debug APK, and configures it. The token is pushed as a file, never put on a command line. The app is set to the virtual watch with `light.kitchen` and `light.bedroom` as favorites, and `BridgeService` is started. Then it checks both directions:
- `script.notify_watch` called over REST must reach the virtual watch.
- A toggle pressed on the virtual watch must flip `light.kitchen` in Home Assistant and come back to the watch as its new state.

It prints a PASS/FAIL summary and exits non-zero on the first failure. `scripts/e2e.sh <light> <favorites>` checks other lights. The hooks it uses (`DEBUG_CONFIGURE`, `DEBUG_E2E`) are in `src/debug` only. Their receiver needs `android.permission.DUMP`, which only the adb shell holds, so they never ship in a release build.

## Android app

```bash
cd docker
docker compose exec -w /workspace/android dev ./gradlew build                        # compile, unit tests, ktlint
docker compose exec -w /workspace/android dev ./gradlew :app:connectedDebugAndroidTest # UI + accessibility tests on the emulator
docker compose exec -w /workspace/android dev ./gradlew ktlintFormat                 # fix formatting
docker compose exec -w /workspace/android dev ./gradlew :core-ha:integrationTest     # live tests against the dev Home Assistant
```

The UI is dark-only and built for low vision. The rules are in the tickets' section 0: 7:1 text contrast, text at least 18sp, touch targets at least 56dp, TalkBack labels, and working at 200% font size. A unit test checks every color pair (`ContrastTest`). The emulator UI tests run with Compose accessibility checks on, at normal and 200% font size. When the font scale is above 1.3, the bottom bar becomes a single **Menu** button.

**Lights** lists every `light.*` entity in Home Assistant. Each light has an on/off switch, and dimmable lights also get a brightness slider (10–100% in 10% steps) with − and + buttons. A **Show on watch** checkbox picks up to 8 favorites for the watch. You reorder them with Move up/Move down, which are also TalkBack actions, or by dragging. Drag is hidden at large text sizes. The screen only shows state that Home Assistant reports, with no optimistic updates. Favorites are stored in DataStore, and Home Assistant brightness (0–255) is converted to percent in `core-ha`'s `Brightness`.

The phone↔watch BLE protocol is specified in [docs/protocol.md](docs/protocol.md) and implemented in `android/core-protocol`. That module is pure Kotlin/JVM; its unit tests check the spec's worked example byte for byte.

**Watch transports.** `core-transport` defines `WatchTransport`. `MessageChannel` implements the protocol's reliability rules (2 s ack timeout, 3 retries reusing the same id, duplicate suppression, ping/pong) over any `FrameLink`, so the virtual and BLE transports behave the same. `FakeWatchTransport` connects to an in-process `SimulatedWatch` through an in-memory pipe, where tests can inject dropped frames and delays. Debug builds show a **Testing** section on the Watch tab: you can choose between the virtual watch and a Bluetooth watch and open the **Virtual Watch** screen. That screen is a scaled 240×240 watch face showing the clock, the latest notification and the favorite lights, with buttons that send real `cmd` messages. On every connect, `WatchSync` sends the time, the favorites and their states.

**Background service (T11).** The Home tab's **Keep the watch connected** switch starts `BridgeService`, a foreground service of type `connectedDevice`. It isn't `dataSync`, because Android 15+ allows that type only 6 hours a day. While the service runs, Home Assistant stays connected and the watch is reconnected. Otherwise Home Assistant is connected only while the app is on screen, and stays connected for 5 s after you leave it (`connectionWanted`). Its silent notification shows both states in words and has a **Stop** button. Stop disconnects the watch at once, and Home Assistant too if the app isn't on screen.
The switch is **on by default**. Each time the app opens, it starts the service, and it asks for Nearby devices and notifications first if those aren't granted. Turning the switch off, or pressing **Stop**, saves `bridge_keep_connected=false`, and then the app stops starting it on its own.

Turning the switch on asks for:
- **Nearby devices** (`BLUETOOTH_CONNECT`). Android 14+ needs it before a `connectedDevice` service may start.
- **Notifications.**
- **Local network** (`ACCESS_LOCAL_NETWORK`, apps targeting Android 17). Without it, a Home Assistant at a LAN address such as 192.168.x.x or `.local` just times out. It's in the same permission group as Bluetooth, so Android usually grants it along with Nearby devices.

The Home tab also explains battery optimization and offers the system's "always run in background" prompt. It shows the HA and watch state live, plus the last notification forwarded and the last watch command. **Start when the phone starts** (off by default) starts the service from `BootReceiver`.

In debug builds, `adb shell am broadcast -a com.venturewatch.companion.DEBUG_TEST_NOTIFY -n com.venturewatch.companion/.debug.DebugConfigureReceiver` sends a test notification to the watch and logs the HA and watch state, for checking the service in the background.

**Notifications (T12).** Home Assistant sends a watch notification by firing the `venture_watch_notify` event, usually through the `notify_watch` script. The `clear_watch_notification` script removes one by tag. [docs/ha-setup.md](docs/ha-setup.md) covers the scripts, an example automation and the event fields. While the watch isn't connected, notifications wait in a queue saved on the phone. The queue holds up to 20, and each waits for the time set in **Settings → Watch notifications** (30 minutes by default). They're sent oldest first when the watch is ready again. A newer notification with the same tag replaces an older one. The same Settings section can also show them as phone notifications (off by default).

**Light control (T13).** `WatchCommandHandler` turns the watch's `cmd` messages into Home Assistant calls. `toggle` calls `light.toggle`. `set` calls `light.turn_off`, `light.turn_on` with `brightness_pct`, or plain `light.turn_on`. Brightness `set`s are coalesced per light in a 250 ms window. A light that isn't a favorite is acked `unknown_entity`, and an offline Home Assistant gives `ha_offline`. The watch shows the result only once HA's `state_changed` comes back as a `state` message. On the emulator, a change made in Home Assistant reached the Virtual Watch in about 0.2 s.

**Locking the watch.** The watch locks itself after 10 seconds without a touch or press. You can also hold the button to lock it: the screen turns off and touches and presses do nothing. Hold it again to unlock. While it is locked, press twice to see the time and weather for a few seconds. Set both times in **Settings → Watch screen lock**: auto-lock (10 s to 2 min, or never) and the double-press time (10 seconds by default).

**Names on the watch.** Long Home Assistant names get cut off on the watch. In the **Lights** tab, each favourite has a **Name on watch** button for a short name (up to 16 characters). It only changes what the watch shows. **Use the Home Assistant name** undoes it.

**Light screen on the watch.** Hold a finger on a light in the watch's list to open its screen. It has brightness - and + (10% a tap), a big on/off button, and colour swatches (warm, cool, red, green, blue) for lights that support them.

**Weather.** The watch's clock screen shows the current weather and the forecast (today and the next day, with highs and lows) from a Home Assistant weather entity. Pick it in **Settings → Weather on the watch**. Tap the weather on the watch for the next 7 days, with the chance of rain, and tap a day for its hours. The phone fetches both the daily and the hourly forecast and sends the hours as `hourly` messages, one per day, to watches with the `hourly` cap. See docs/ha-setup.md.

**Apps on the watch.** The ☰ button in the watch's top-left corner opens a drawer with its apps: **Clock**, **Controls** (the lights, switches and locks), **Weather**, **Steps**, **Music**, **TV**, **Cameras**, **Alerts** (the last 5 notifications) and **Find phone**. Tap a notification, in Alerts, on the Controls screen or the clock's "New:" line, to read all of it. Swipe up and down to scroll. When you leave it, the notification is cleared from the watch (not from the phone or Home Assistant).

**Cameras.** The watch's Cameras app lists every `camera.*` entity in Home Assistant (up to 12), 2 a screen, each with a small picture and a **Refresh** button. Tap a camera to see it full screen; swipe left or right there to go through the rest (up and down work too). The watch asks for one picture at a time (`snap`). The phone fetches it from Home Assistant (`/api/camera_proxy`), crops and scales it to the size asked for, and sends it as a JPEG in base64 parts (`img`). These are snapshots, not video: a picture takes about a second. The dev Home Assistant has a test camera, `camera.test_camera`, added by `scripts/ha_test_camera.py` (e2e.sh runs it).

**Steps.** The watch counts your steps (its accelerometer's step counter) and sends them to the phone by the hour. The app's **Steps** tab shows today against your goal, this week's total and each earlier week's, and every day; tap a day for its steps by hour. In **Settings → Steps** set your daily goal (in steps of 500) and the hours the watch buzzes with today's steps and how many are left ("6,240 steps – 3,760 to go to your goal of 10,000"); 12:00, 15:00, 18:00 and 21:00 at first. A reminder is skipped when the watch isn't connected. On the watch, **Steps** in the drawer shows today's count, what's left, and today's hours. The watch keeps 7 days, so steps walked while the phone is away arrive when it's back.

**Music.** The phone and Bluetooth headphones work together: the watch only sends data, so the music keeps playing in the headphones. Headphones with wear detection pause when they're not on your head, even when you press play on the watch. The watch's **Music** app controls whatever is playing on the phone: previous, play/pause and next, and a speaker button that swaps the row for volume down, mute and volume up. It shows the album art, the song, the artist and the app, and how far into the song you are. Tap the song, or swipe up, for the **queue**: the songs around the one playing (in yellow). Tap one to play it. Some players don't share their queue; then the watch says so. For the song, art and time, Android needs **notification access**: in the app, **Settings → Music on the watch → Allow notification access**, then turn on Venture Watch. The app uses that only to see what is playing; it doesn't read your notifications. Without it the buttons still work, and the watch says to allow access. When the sound plays on a cast device, the volume buttons change that device's volume.

**TV.** The watch's **TV** app controls media players in Home Assistant, such as NVIDIA Shields (add them with the **Android TV Remote** integration, or **Google Cast**, which also gives the title and picture of what plays). It lists them two a screen: the name, whether it's playing and in which app, the title, and how far in. Tap one for its screen: the picture, the title and episode, the time, and the same buttons as Music (previous, play/pause, next, and the speaker for volume down, mute and volume up), with **power** top right. Swipe left and right (or up and down) to go from one player to the next; back is top left. In the app, **Settings → TV on the watch** picks the players and their order (up to 4). Until you pick, the watch shows every player with "Shield" in its name. A Shield added with both integrations shows up twice in that list; pick the one that shows what's playing.

**Brightness.** The watch's screen follows the light around your phone: dim in the dark, full in daylight. While the phone is in a pocket (its proximity sensor is covered), the watch keeps the last brightness. To set it yourself, on the watch swipe down on the clock: **−** and **+** change it in steps of 10%, and **Auto** turns the automatic brightness back on (or off). In the app, **Settings → Watch brightness** has the same: an **Automatic** switch, which shows the light around the phone now, and a slider. Moving the slider turns automatic off. A change on either side shows up on the other.

**Find my phone.** On the watch, open **Find phone** in the drawer and tap **Ring phone**. The phone sets its alarm volume to full, plays the alarm sound on a loop and vibrates, even on silent or vibrate (Do Not Disturb's "Total silence" still mutes it). Stop it from the watch (the same button, now **Stop ringing**), from the **Stop ringing** button at the top of the app's Home tab, or from the **Stop** button on the "Finding your phone" notification. It stops by itself after 5 minutes. When it stops, the alarm volume goes back to what it was.

**Switches and locks.** Besides lights, the watch can control switches (`switch.*`, on/off) and door locks (`lock.*`). Pick them in the **Lights** tab: type part of a name or entity id in the search box (every word must match). Items not on the watch stay hidden until you search or tap **Show all**. On the watch, a locked lock asks "Press again" before it unlocks, and locking takes one press. **Settings → Locks → Allow unlocking from the watch** (on by default) turns watch unlocking off. The protocol stays v1: `entities` gains the kinds `switch` and `lock`, `state` gains an optional `st` for locks, and older watches skip kinds they don't know. On the T-Watch stub, swipe up or down on the screen to move between items and tap the item to toggle it. A long press of the side button also selects the next item.

**Log (T14).** The **Log** tab shows the last 500 events, newest first. They cover Home Assistant connection changes, light events from HA, every message sent to the watch and its result, commands from the watch, notifications (received, queued, delivered) and errors. Events are kept in memory only (`EventLog`). Filter chips show one category at a time. **Share log** sends plain text through the share sheet, with the HA host replaced by `[ha-host]` unless you turn that off. The token is removed from each line before it is stored: the saved token is registered as a secret, and anything shaped like a Bearer token, `access_token` field or JWT is masked too. `EventLogTest` scans every formatted line for it. Lines are also mirrored to logcat under the tags `VentureHA`, `VentureWATCH`, `VentureNOTIFY`, `VentureCMD` and `VentureERROR`.

Versions: AGP 9.5.3 (built-in Kotlin, so no `kotlin-android` plugin), Kotlin 2.5.0, Compose BOM 2026.12.00, compileSdk 37.2 (Compose 1.13 needs 37.1 or later), minSdk 26.

## Emulator

```bash
scripts/emu-create.sh && scripts/emu-start.sh   # headless; boots in about 30 s
scripts/emu-screenshot.sh > shot.png
scripts/app-install.sh                          # build and install the debug APK
scripts/app-configure.sh                        # point the debug app at the dev HA (token pushed as a file)
scripts/watch-sim.sh                            # simulated BLE watch on the emulator's radio (docs/ble.md)
scripts/emu-stop.sh
```

Each of these works from the host or inside `dev`; from the host it re-runs itself in the container.

**Home Assistant URL from the emulator: `http://homeassistant:8123`.** The emulator uses the dev container's DNS, so the compose service name resolves to HA's container directly. (Tested with a raw HTTP request; the image has no `curl`.) `http://10.0.2.2:8123` does **not** work: in the emulator, `10.0.2.2` is the dev container's loopback, and nothing listens there. You don't need `adb reverse` or socat.

The emulator has virtual Bluetooth (netsim). See [docs/emulator-bluetooth.md](docs/emulator-bluetooth.md) for what it can and can't do.
