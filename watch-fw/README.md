# Watch firmware stub (T15)

A small test firmware for the **LilyGO T-Watch 2020 V3**. It speaks the BLE protocol in [docs/protocol.md](../docs/protocol.md), so the app's real BLE path can be tested on real hardware. This is not the Phase 2 firmware: one screen, the side button, and a serial console.

## What it does

- Advertises the service UUID as `VentureWatch-XXXX`, where XXXX is the last 2 bytes of the Bluetooth MAC. The name is in the scan response. The preferred MTU is 247. It advertises every 30–60 ms for 30 s after boot or a disconnect, then every 0.5–1 s to save battery while the phone is away (docs/ble.md).
- `RX` (write and write without response), `TX` (notify) and `INFO` (read, `{"v":1,"fw":"0.1.0","bat":N}`, battery from the AXP202) work as the spec says. That includes frame reassembly, the hello handshake, acks, memory of the last 16 ids, `ping`/`pong`, and the 2 s timeout with 3 retries for its own `hello` and `cmd`.
- Logs every reassembled message to serial at 115200 baud as `RX <json>`, every sent one as `TX <json>`, and everything else as `EV …`.
- **Lights, switches and locks:** the `entities` list can mix all three. The Venture screen shows one item at a time, the *selected* one, with its position (`2/3`).
- **Battery:** every screen shows the battery charge as a percentage, for example `87%`, in the top-right corner. It is bold, white, and turns yellow at 20% or less. It updates every 30 s. With weather on the clock screen, the time uses the smaller 18 pt face so it fits between the battery and the date. On the Venture screen, the notification count (`3 new`) sits between the time and the battery.
- **Side button** (through the AXP202 interrupt on GPIO 35):
  - **Single press:** sends `cmd toggle` for the selected item. It acts 0.5 s after the press, once it's clear that no second press is coming. If the item is a **locked lock**, the first press only shows "Press again" and sends nothing. A second single press within 5 s unlocks it. Locking takes one press. Serial `t` acts on the selected item at once, and serial `b` acts like one press.
  - **Long press** (about 1.5 s, the AXP202's long-press interrupt): **locks** the watch. The screen turns off (the panel sleeps, its backlight PWM on GPIO 15 is off, and so is the backlight's power rail, AXP202 LDO2, as in LilyGO's `closeBL()`), and touch and single presses are ignored. While locked, the touch chip is in deep sleep (`EV touch: deep sleep`; about 0.1 mA instead of 3–4 mA) and the Bluetooth link runs slower settings (docs/ble.md), to save battery. Unlocking resets the touch chip, which answers again about 0.3 s later (`EV touch: reset, ready in 300 ms`). Another long press unlocks it and turns the screen back on where it was. Serial `n` does the same.
  - **Auto-lock:** after `settings` `lock_s` seconds (10 by default; 0 means never) with no touch, button press or serial command, the watch locks itself as if long-pressed (`EV idle: locked, screen off`). A finger resting on the screen keeps it awake.
  - **Double press while locked:** shows the clock (with weather and "Locked: hold button") for the phone's `settings` `wake_s` seconds (10 by default), then turns the screen off again. Input stays locked. Another double press keeps it on longer.
  - **Double press** (two presses within 0.5 s): switches between the clock screen and the Venture screen. From the Weather and Alerts apps it goes to the clock, and from a light, a day's hours or one notification it goes back. It also closes the drawer. Serial `d` does the same.
- **Light screen:** hold a finger still on a light in the list for 0.6 s. It opens while your finger is still down. Switches and locks have no light screen.
  - **Top:** a back arrow and the name. Tap there, swipe sideways, double-press or long-press the button to go back to the list.
  - **Brightness** (dimmable lights): a big percentage between **-** and **+** boxes. Each tap is 10%. The target shows in yellow and is sent 0.4 s after the last tap, so a run of taps sends one command. 0% turns the light off.
  - **Power:** a wide button that says what a tap will do ("Turn on", "Turn off"), or "Sending...".
  - **Colours:** one swatch per colour the light can show, with a letter in each so colour isn't the only cue: W (warm white), C (cool white), R, G, B. Which swatches appear comes from the `ct` and `rgb` flags in `entities`.
  - Serial: `H x y` is a long touch at x,y, and `T x y` is a tap at x,y. Rows on the list start at y 60 and are 60 px high.
- **Touchscreen** (FT6336 at I2C 0x38 on its own bus, polled every 15 ms; a gesture counts when the finger lifts):
  - **Swipe up / swipe down** on the Venture screen: the next / previous item, wrapping around. Serial `u` and `v`.
  - **Tap the item** (the bottom part of the Venture screen, below the second line): the same as a single press, including "Press again" for a locked lock. Taps higher up do nothing. Serial `p` taps the selected item.
  - **Swipe left or right:** switches between the clock and Venture screens. From the Weather and Alerts apps it goes to the clock; from a light, a day's hours or one notification it goes back. On a camera full screen it goes to the next or previous camera instead. On the clock screen a tap opens the Venture screen too. Serial `w`.
  - A tap moves under 24 px in under 0.7 s. A swipe moves at least 40 px, mostly along one axis, within 1 s. Anything else, such as a slow drag, a diagonal, or a sleeve resting on the screen, does nothing (`vw::classifyGesture`, unit-tested). Every gesture is logged, for example `EV swipe up (touch) at 118,190`. Each touch logs `EV touch down at x,y`, and serial `r` prints the chip's registers (chip id 0x64 is an FT6336U). At boot the chip needs about 300 ms after its reset pulse. Read earlier, it acknowledges but returns only zeros.
- **Screens:** white and yellow on black, at most 4 items each.
  - **Menu and app drawer:** every app has a menu button (three bars) in the top-left corner. Tap it to open the drawer, which fills the screen with a 3 × 3 grid of 80 px tiles, one per app, so each is easy to hit: **Clock**, **Controls** (the Venture screen), **Weather**, **Steps**, **Music**, **TV**, **Cameras**, **Alerts** and **Find phone**. The open app's tile is yellow with a thick frame. Tap a tile to open that app. Swipe in any direction (or double press) to close the drawer. Serial `m` opens and closes it. Screens opened from an app (a light, a day's hours, one notification) have a back arrow there instead: tap the header to go back.
  - **Clock** (the default): the time in bold at about 68 px, the date, and, when the phone sends `weather`, the temperature and conditions now plus 2 forecast days ("Today Rain 24/15"). Below that, "New: <title>" while a notification is unseen. Without weather it shows "Tap for more" instead. Tap the weather to open the Weather app, tap the "New:" line to read that notification, tap anywhere else to open the Venture screen.
  - **Weather** (tap the weather on the clock, or from the drawer): up to 7 days, 4 at a time, each with its high/low, conditions and the chance of rain with a drop sign ("80%"). Swipe up and down for more; a bar on the right shows where you are. Tap a day for its **hours**: each hour's temperature, conditions and chance of rain, 4 at a time, from the phone's `hourly` messages. Days without hours say "No hourly forecast".
  - **Cameras** (from the drawer): the phone's `cameras` list, 2 cameras a screen; swipe up and down for more. Each row has the camera's name, a small picture (112 × 63), and a **Refresh** button that shows when the picture was taken, or "Loading", "Failed" (the phone had no picture) or "No phone". Opening the app fetches the pictures that are missing or more than 5 minutes old, one at a time, the ones on screen first. Tap a camera's name or picture to see it **full screen** (240 × 240, cropped to fill): back top left, the name next to it, **Refresh** bottom right, and the time or state bottom left. Swipe left for the next camera and right for the previous one (up and down do the same), wrapping around; the name shows where you are ("2/3 Driveway"). Back is the back button or a double press. Pictures come from the phone as JPEG (`snap`, `img`) and are decoded with TJpg_Decoder into PSRAM.
  - **Find phone** (from the drawer; the header says "Find"): one big button. **Ring phone** sends `find on`, and the phone rings at full volume. While it rings the button is yellow and says **Stop ringing**; tap it to stop. Stopping on the phone (the app or its notification) or the phone's 5-minute limit changes the button back, because the phone sends `find` when its state changes. Below the button: "Asking the phone...", "Phone is ringing", or "Not sent: ..." ("update the app" when the phone's app doesn't know `find`).
  - **Steps** (from the drawer): today's steps in large type, "N to go" (or "Goal reached!" in yellow), a bar towards the goal (from the phone's `settings`, 10,000 at first), and today's steps by hour as 24 bars, the current hour in yellow. Steps come from the BMA423's step counter (SensorLib), read every second and added to the current local hour once the phone has sent the time. The last 7 days are kept in flash (NVS, saved every 5 minutes while walking and at each new hour) and sent to the phone as `steps` (see docs/protocol.md). Serial `i` also prints the counter, today's steps and the goal.
  - **Music** (from the drawer): what plays on the phone (`media`). Album art (96 × 96, asked for as `snap` of `media` when the phone's `art` key changes and the app is open), the title (2 lines), the artist in yellow and the app in grey, beside it. Below: a progress bar with the elapsed and total time, moved on by the watch every second while playing. Four buttons at the bottom: previous, play/pause, next, and a speaker. The speaker swaps the row to volume down, mute/unmute and volume up, plus back, and the bar shows the volume ("Volume 40%", "Muted"). Buttons send `media_cmd`. Play/pause and mute change on the screen at once, and go back if the phone refuses, which shows "Not sent: ..." for 3 s ("update the app" when the phone's app doesn't know `media_cmd`). Without the phone it says "Waiting for the phone"; without notification access on the phone, "Allow notification access in the app". Tap the song (art or text) or swipe up for the **Queue**.
  - **Queue** (from Music): asks the phone each time (`media_cmd queue`) and lists its `queue` answer, 4 songs a screen: the title, and the artist in grey; the song playing now in yellow with a bar on its left, second from the top. Swipe up and down for more. Tap a song to play it (`media_cmd play_item`); the watch goes back to Music. While waiting it says "Asking the phone...", and "No queue from <app>" when the player shares none. Back is the header or a double press.
  - **TV** (from the drawer): the phone's `players` (Home Assistant media players, such as Shields), 2 a screen; swipe up and down for more. Each has its name, its state and app in yellow ("Playing - Netflix", grey when off), the title, the artist or episode in grey, and a thin progress bar. Tap one for the **player** screen, laid out like Music: the picture of what it plays (96 × 96, `snap` of the player's `eid`), the title, the episode or artist in yellow and the state and app in grey, the time bar, and the same four buttons (previous, play/pause, next, speaker → volume down, mute, volume up, back). The header has back on the left, "1/2 Living room" (where you are), and **power** on the right (yellow while on). Buttons send `player_cmd`; play/pause and mute change at once and go back if the phone refuses ("Not sent: ..." for 3 s). Swipe left for the next player and right for the previous one (up and down do the same), wrapping around. Back is the header or a double press. Without the phone it says "Waiting for the phone"; without players, to pick them in the phone app.
  - **Brightness** (swipe down on the clock): the level in large type, "Automatic: the phone's light" or "Set by hand", and a bar. **−** and **+** change it in 10% steps (5% to 100%) and turn automatic off. **Auto** (yellow while on) switches automatic on and off. The backlight changes at once, and the setting goes to the phone 0.4 s after the last tap (`brightness`). The phone answers with the level to use, from its light sensor while automatic. The level and mode are kept in flash (NVS "screen"). The backlight is PWM on GPIO 15 (LEDC channel 7, 5 kHz), with the duty growing as the square of the percent, so the low end has fine steps. Swipe up or tap back to return to the clock.
  - **Alerts** (from the drawer): the last 5 notifications, newest first, each with its title and then the time and the start of its text. Tap one to read it.
  - **Notification:** the whole notification, word-wrapped: the title in yellow, then the text in white, with the time ("14:05", or "Mon 14:05" for another day) in the header. Swipe up and down to scroll (a swipe keeps 2 lines of the last page). Open it by tapping a notification in Alerts, the notification line on the Venture screen, or "New:" on the clock. Back returns there. Leaving the screen (back, a sideways swipe or a double press) clears that notification from the watch (`EV notification read, cleared: <title>`); locking the watch doesn't.
  - **Venture** (a tap, a sideways swipe or a double press on the clock; **Controls** in the drawer): the menu button and the time, then the newest notification's title (tap it to read it all), then a list of 3 controls, each with its name and state in words ("On 40%", "Off", "Locked", "Jammed"...) and a filled (on or locked) or hollow circle. The selected control has a yellow frame. Arrows show when more are above or below. Swipe up or down to scroll, and tap a control to toggle it. A long press no longer selects: it locks. A control changes on screen only when a `state` arrives. Until then it shows "Sending...", or "Not sent" if the phone refused or never answered. "Unlock off" means the phone has unlocking from the watch turned off.
- **Vibration:** one 250 ms buzz for `prio` 1, and three 400 ms buzzes for `prio` 2.
- **Serial `s`:** prints the screen buffer (base64 of run-length-encoded RGB332, under 1 s). `scripts/watch-screenshot.py` turns it into a PNG. The firmware draws into this buffer and copies it to the panel, so the PNG shows exactly the layout. The buffer is 16-bit color in PSRAM (for camera pictures), so the PNG has fewer colors than the display.
- **Serial `D [epoch tz]`:** loads demo data as if the phone had sent it: lights, 2 notifications, 7 days of weather with hours, a playing song with made-up album art, made-up steps for today (shown on the Steps screen only: not saved or sent), and 3 cameras. Two have test patterns, and the first gets a real JPEG of the dev test camera through the `img` path. Screenshots without a phone.
- **Serial `c` / `C`:** battery drain per state, from the AXP202's charge counter (sampled at 100 Hz, ~0.09 mAh per count). `c` prints, for each state the watch spent time in (screen on or off, phone connected or away), the mAh used, the hours and the average current, for example `EV drain screen off, phone connected: 4.21 mAh in 0.50 h = 8.4 mA`. It also prints the CPU clock and, while connected, the link interval, latency and timeout. `C` resets the counters. Time with USB plugged in isn't counted, because the watch then runs from USB. See [docs/power.md](../docs/power.md).
- **Disconnect reasons:** every disconnect is logged with its reason, for example `EV disconnect reason 0x213 (the phone disconnected)`. After connecting and while unlocked, the watch asks for a 15–30 ms interval with no latency and a 4 s supervision timeout. While locked it asks for slower settings (30–50 ms, slave latency 9, 6 s), so messages from the phone wait at most 0.5 s longer; see docs/ble.md, "When the host's Bluetooth is flaky".

- **CPU at 80 MHz** (`board_build.f_cpu` in `platformio.ini`; logged at boot as `EV cpu 80 MHz`). That is the lowest clock with the radio on, and this build never light-sleeps, so the clock sets the idle current. See docs/decisions.md D5 and D6.

**Why Arduino and not ESP-IDF:** NimBLE-Arduino, TFT_eSPI and the AXP202 library cover everything in a few hundred lines. The pinned versions are on Arduino core 2.x (PlatformIO `espressif32@6.9.0`), where all three are stable.

## Pins (verified)

These are taken from LilyGO's `TTGO_TWatch_Library`, `src/board/twatch2020_v3.h` and `src/TTGO.h`. They were checked on 2026-12-08.

| Function | Pin |
|---|---|
| Touch FT6336 (I2C 0x38): SDA, SCL, INT, RST | 23, 32, 38 (unused, polled), 14. With rotation 2 the touch axes match the screen |
| ST7789 240×240: MOSI, SCLK, CS, DC | 19, 18, 5, 27 (no MISO, no RST). Rotation 2, no inversion |
| Backlight | GPIO 15 **and** AXP202 LDO2 at 3.3 V |
| AXP202 (I2C SDA, SCL; IRQ) | 21, 22; GPIO 35, active low |
| Vibration motor | GPIO 4 |
| Touch FT6336 (not used) | SDA 23, SCL 32, INT 38, RST 14 |

## Use

Everything runs in the `fw` container, which has the watch's USB serial port at `/dev/watch`. Run the commands from the host.

```bash
scripts/watch-backup.sh            # once, before the first flash (see below)
scripts/watch-flash.sh             # build and flash; refuses without a verified backup
scripts/watch-monitor.sh           # serial log; type t / s / i / h + Enter
scripts/watch-screenshot.py .cache/watch.png
scripts/ble-probe.py --shots .cache/probe-shots   # BLE test from the host's adapter
```

Unit tests for the framing code, including the spec's worked example byte for byte, run on the host:

```bash
docker compose -f docker/docker-compose.yml exec -T -w /workspace/watch-fw dev pio test -e native
```

Opening the serial port does not reset the watch: the scripts hold RTS and DTR asserted together (see `scripts/watch_serial.py`).

## Backup and restore

`scripts/watch-backup.sh` reads all 16 MB of flash into `watch-fw/backup/factory-<date>.bin`. It then has the chip compare the file with its own flash, and writes the file's SHA-256 next to it. `watch-fw/backup/` is git-ignored. Also keep a copy somewhere outside the repo, because `git clean -x` would delete it. `scripts/watch-flash.sh` refuses to flash if there is no 16 MB backup or its SHA-256 doesn't match.

The factory firmware that shipped on this watch is LilyGO's LilyGoLib demo. To put it back:

```bash
docker compose -f docker/docker-compose.yml --profile watch run --rm fw \
  esptool --port /dev/watch --baud 921600 write-flash 0 /workspace/watch-fw/backup/factory-<date>.bin
```

## Not done here (Phase 2)

- Encryption: the characteristics don't require an encrypted link yet. The spec says SHOULD, and the phone works either way (see docs/ble.md).
- Deep sleep, the RTC chip.
