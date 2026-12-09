# Watch firmware stub (T15)

A small test firmware for the **LilyGO T-Watch 2020 V3**. It speaks the BLE protocol in [docs/protocol.md](../docs/protocol.md), so the app's real BLE path can be tested on real hardware. This is not the Phase 2 firmware: one screen, the side button, and a serial console.

## What it does

- Advertises the service UUID as `VentureWatch-XXXX`, where XXXX is the last 2 bytes of the Bluetooth MAC. The name is in the scan response. The preferred MTU is 247.
- `RX` (write and write without response), `TX` (notify) and `INFO` (read, `{"v":1,"fw":"0.1.0","bat":N}`, battery from the AXP202) work as the spec says. That includes frame reassembly, the hello handshake, acks, memory of the last 16 ids, `ping`/`pong`, and the 2 s timeout with 3 retries for its own `hello` and `cmd`.
- Logs every reassembled message to serial at 115200 baud as `RX <json>`, every sent one as `TX <json>`, and everything else as `EV …`.
- **Lights, switches and locks:** the `entities` list can mix all three. The Venture screen shows one item at a time, the *selected* one, with its position (`2/3`).
- **Battery:** every screen shows the battery charge as a percentage, for example `87%`, in the top-right corner. It is bold, white, and turns yellow at 20% or less. It updates every 30 s. With weather on the clock screen, the time uses the smaller 18 pt face so it fits between the battery and the date. On the Venture screen, the notification count (`3 new`) sits between the time and the battery.
- **Side button** (through the AXP202 interrupt on GPIO 35):
  - **Single press:** sends `cmd toggle` for the selected item. It acts 0.5 s after the press, once it's clear that no second press is coming. If the item is a **locked lock**, the first press only shows "Press again" and sends nothing. A second single press within 5 s unlocks it. Locking takes one press. Serial `t` acts on the selected item at once, and serial `b` acts like one press.
  - **Long press** (about 1.5 s, the AXP202's long-press interrupt): **locks** the watch. The screen turns off (the panel sleeps and its backlight, GPIO 15, is off), and touch and single presses are ignored. Another long press unlocks it and turns the screen back on where it was. Serial `n` does the same.
  - **Auto-lock:** after `settings` `lock_s` seconds (10 by default; 0 means never) with no touch, button press or serial command, the watch locks itself as if long-pressed (`EV idle: locked, screen off`). A finger resting on the screen keeps it awake.
  - **Double press while locked:** shows the clock (with weather and "Locked: hold button") for the phone's `settings` `wake_s` seconds (10 by default), then turns the screen off again. Input stays locked. Another double press keeps it on longer.
  - **Double press** (two presses within 0.5 s): switches between the clock screen and the Venture screen. Serial `d` does the same.
- **Light screen:** hold a finger still on a light in the list for 0.6 s. It opens while your finger is still down. Switches and locks have no light screen.
  - **Top:** a back arrow and the name. Tap there, swipe sideways, double-press or long-press the button to go back to the list.
  - **Brightness** (dimmable lights): a big percentage between **-** and **+** boxes. Each tap is 10%. The target shows in yellow and is sent 0.4 s after the last tap, so a run of taps sends one command. 0% turns the light off.
  - **Power:** a wide button that says what a tap will do ("Turn on", "Turn off"), or "Sending...".
  - **Colours:** one swatch per colour the light can show, with a letter in each so colour isn't the only cue: W (warm white), C (cool white), R, G, B. Which swatches appear comes from the `ct` and `rgb` flags in `entities`.
  - Serial: `H x y` is a long touch at x,y, and `T x y` is a tap at x,y. Rows on the list start at y 60 and are 60 px high.
- **Touchscreen** (FT6336 at I2C 0x38 on its own bus, polled every 15 ms; a gesture counts when the finger lifts):
  - **Swipe up / swipe down** on the Venture screen: the next / previous item, wrapping around. Serial `u` and `v`.
  - **Tap the item** (the bottom part of the Venture screen, below the second line): the same as a single press, including "Press again" for a locked lock. Taps higher up do nothing. Serial `p` taps the selected item.
  - **Swipe left or right:** switches between the clock and Venture screens. On the clock screen a tap opens the Venture screen too. Serial `w`.
  - A tap moves under 24 px in under 0.7 s. A swipe moves at least 40 px, mostly along one axis, within 1 s. Anything else, such as a slow drag, a diagonal, or a sleeve resting on the screen, does nothing (`vw::classifyGesture`, unit-tested). Every gesture is logged, for example `EV swipe up (touch) at 118,190`. Each touch logs `EV touch down at x,y`, and serial `r` prints the chip's registers (chip id 0x64 is an FT6336U). At boot the chip needs about 300 ms after its reset pulse. Read earlier, it acknowledges but returns only zeros.
- **Screens:** white and yellow on black, at most 4 items each.
  - **Clock** (the default): the time in bold at about 68 px, the date, and, when the phone sends `weather`, the temperature and conditions now plus 2 forecast days ("Today Rain 24/15"). Below that, "New: <title>" while a notification is unseen. Without weather it shows "Tap for more" instead.
  - **Venture** (a tap, a sideways swipe or a double press on the clock): the time and the newest notification's title on two short lines, then a list of 3 controls, each with its name and state in words ("On 40%", "Off", "Locked", "Jammed"...) and a filled (on or locked) or hollow circle. The selected control has a yellow frame. Arrows show when more are above or below. Swipe up or down to scroll, and tap a control to toggle it. A long press no longer selects: it locks. A control changes on screen only when a `state` arrives. Until then it shows "Sending...", or "Not sent" if the phone refused or never answered. "Unlock off" means the phone has unlocking from the watch turned off.
- **Vibration:** one 250 ms buzz for `prio` 1, and three 400 ms buzzes for `prio` 2.
- **Serial `s`:** prints the screen buffer (base64 of run-length-encoded RGB332, under 1 s). `scripts/watch-screenshot.py` turns it into a PNG. The firmware draws into this buffer and copies it to the panel, so the PNG is exactly what the display shows.
- **Disconnect reasons:** every disconnect is logged with its reason, for example `EV disconnect reason 0x213 (the phone disconnected)`. After connecting, the watch asks for a 4 s supervision timeout. See docs/ble.md, "When the host's Bluetooth is flaky".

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
- Touch, the notification list, light brightness, deep sleep, the RTC chip.
