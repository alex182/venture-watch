# Venture Watch BLE protocol, version 1

This document defines how the phone (Android app, BLE **central**/GATT client) and the watch (T-Watch 2020 V3, ESP32 + NimBLE, BLE **peripheral**/GATT server) talk. It is written so the watch firmware can be built from it alone. The Kotlin reference implementation is `android/core-protocol` (`WatchGatt`, `WatchMessage`, `MessageCodec`, `FrameEncoder`, `FrameDecoder`). Its unit tests check the example in §8 byte for byte.

The keywords MUST, SHOULD and MAY are used as in RFC 2119.

## 1. Overview

- One custom GATT service with three characteristics: phone→watch (`RX`), watch→phone (`TX`), and a read-only `INFO`.
- Every message is one UTF-8 JSON object. A message is split into **frames** so each frame fits in one ATT write or notification. Each frame starts with a 1-byte header.
- Messages that change state are **acknowledged** with an `ack` and retried if no ack arrives.
- After every (re)connect, the phone resends everything the watch needs: hello, time, entity list, all states, then queued notifications.

## 2. Advertising and GATT layout

The watch advertises:
- a complete local name for people to recognise, for example `Venture Watch` or `VentureWatch-8CFE` (the T15 firmware: `VentureWatch-` plus the last 2 bytes of its MAC). The phone finds watches by the service UUID, never by name;
- the 128-bit service UUID below in the advertising data or the scan response, so the phone can scan with a UUID filter.

| Item | UUID | Properties |
|---|---|---|
| Service | `a21117bd-efce-4b9b-a732-12914049b42f` | primary |
| `RX` (phone → watch) | `a21117be-efce-4b9b-a732-12914049b42f` | Write, Write Without Response |
| `TX` (watch → phone) | `a21117bf-efce-4b9b-a732-12914049b42f` | Notify (has a CCCD, 0x2902) |
| `INFO` | `a21117c0-efce-4b9b-a732-12914049b42f` | Read |

`INFO` returns a JSON object of at most 64 bytes, for example:

```json
{"v":1,"fw":"0.1.0","bat":87}
```

`v` is the protocol version (this document is `1`), `fw` is the firmware version string, and `bat` is the battery level in percent (0–100, or `-1` if unknown). The phone reads `INFO` once per connection, before `hello`, and again whenever it wants a fresh battery value. Unknown keys MUST be ignored.

**Security.** Notifications can contain private household information. The watch SHOULD require an encrypted link for `RX`, `TX` and the CCCD (NimBLE: `BLE_GATT_CHR_F_WRITE_ENC` / `READ_ENC`, Just Works bonding, bonds stored in NVS). Android then bonds the first time these are used. The phone MUST work whether or not the watch requires encryption.

## 3. MTU and framing

### MTU

- The phone requests an ATT MTU of **247** after connecting. On Android 14 and later the stack requests **517** no matter what value the app passes, and ignores later requests ([Android 14 behavior changes](https://developer.android.com/about/versions/14/behavior-changes-all)). The phone therefore MUST use the MTU that the stack reports (`onMtuChanged`), not the value it asked for.
- The watch MUST set its preferred MTU explicitly to **247** (NimBLE: `ble_att_set_preferred_mtu(247)`, or `NimBLEDevice::setMTU(247)`), so the negotiated value is `min(phone, 247)` = 247 on any recent phone. NimBLE's own default differs between builds, so don't rely on it.
- Both sides MUST also work at the BLE default MTU of **23**, if negotiation fails or hasn't finished.
- Each ATT write or notification carries at most `MTU − 3` bytes. The framing header takes 1 of them, so each frame carries **`MTU − 4` payload bytes**: 19 at MTU 23, and 243 at MTU 247.
- Each side uses the MTU of the current connection. After an `MTU exchange` the new value applies to the next message, never in the middle of one.

### Frame format

```
byte 0         header
  bit 7  FIRST   1 on the first frame of a message
  bit 6  LAST    1 on the last frame of a message
  bits 0-5 seq   0 on the first frame, then +1 per frame, wrapping 63 → 0
bytes 1..n     the next chunk of the message's UTF-8 JSON
```

- A message that fits in one frame has header `0xC0` (FIRST | LAST, seq 0).
- Frames of different messages MUST NOT interleave in one direction. Send all frames of a message before the first frame of the next one.
- The largest message (reassembled JSON) is **4096 bytes**. Senders MUST NOT send more, and receivers MUST accept up to that size.
- Messages are never empty.

### Reassembly rules (receiver)

For each direction, the receiver keeps one buffer and one "next expected seq".

| Frame received | Action |
|---|---|
| empty (0 bytes) | reject |
| FIRST set, seq = 0 | start a new buffer (throw away any unfinished message) |
| FIRST set, seq ≠ 0 | reject |
| FIRST clear, no message in progress | reject |
| FIRST clear, seq ≠ expected | reject (a frame was lost or reordered) |
| buffer would exceed 4096 bytes | reject |
| otherwise | append the payload; if LAST is set, the message is complete |

"Reject" means: throw the frame and any unfinished message away, and wait for a new FIRST frame. The receiver sends nothing back (it can't know the message id). The sender's ack timeout (§5) causes a resend. The receiver also resets its buffer on disconnect.

## 4. Messages

Every message is a JSON object with:
- `t`: the message type (string);
- `id`: an integer 0–65535. Each side counts its own ids, adds 1 per new message, and wraps 65535 → 0. A **retry reuses the same id**.

Unknown keys MUST be ignored (so later versions can add optional fields). Optional fields are left out instead of being sent as `null`. Text lengths below are in Unicode code points. When the phone shortens text, it ends it with `…` (U+2026), which counts toward the limit. A watch font without that glyph SHOULD draw `...` instead.

| `t` | Direction | Fields | Ack? |
|---|---|---|---|
| `hello` | both | `v` int, `name` string, `caps` string[] | yes |
| `notify` | phone → watch | `title` ≤ 32, `body` ≤ 160, `prio` 0/1/2, `tag`? string, `ts` int | yes |
| `notify_clear` | phone → watch | `tag` string | yes |
| `entities` | phone → watch | `items`: up to 8 of `{eid, name ≤ 16, kind, dim}` | yes |
| `state` | phone → watch | `eid` string, `on` bool, `bri`? 0–100 | yes |
| `cmd` | watch → phone | `eid` string, `op` `"toggle"`/`"set"`, `on`? bool, `bri`? 0–100 | yes |
| `ack` | both | `ack` int (the id being acked), `ok` bool, `err`? string | no |
| `time` | phone → watch | `epoch` int, `tz_offset_min` int | yes |
| `weather` | phone → watch | `cond`, `temp`?, `unit`, `days` (≤ 7) | yes |
| `hourly` | phone → watch | `day` 0–6, `hours`: up to 24 of `{h, cond, temp?, pop?}` | yes |
| `settings` | phone → watch | `wake_s` 1–120, `lock_s`? 0–600, `step_goal`? 100–100000 | yes |
| `steps` | watch → phone | `date` "YYYY-MM-DD", `hours`: 24 counts 0–65535, `total` | yes |
| `find` | both | `on` bool | yes |
| `cameras` | phone → watch | `items`: up to 12 of `{eid, name ≤ 20}` | yes |
| `snap` | watch → phone | `eid` string, `w`, `h` 16–240 | yes |
| `img` | phone → watch | `eid`, `w`, `h`, `part`, `parts` 0–24, `ts`?, `data` base64 ≤ 3000, `err`? | yes |
| `media` | phone → watch | `active` bool, `access`, `app`?, `title`?, `artist`?, `album`?, `playing`, `pos`?, `dur`?, `vol` 0–100, `muted`, `art`? | yes |
| `media_cmd` | watch → phone | `op`: `toggle`, `next`, `prev`, `vol_up`, `vol_down`, `mute`, `queue`, `play_item`; `qid`? | yes |
| `queue` | phone → watch | `items`: up to 20 of `{qid, title ≤ 40, artist? ≤ 30}`, `cur`? | yes |
| `players` | phone → watch | `items`: up to 4 of `{eid, name ≤ 20, st, app?, title?, sub?, pos?, dur?, vol? 0–100, muted, art?}` | yes |
| `player_cmd` | watch → phone | `eid` string, `op`: `toggle`, `next`, `prev`, `vol_up`, `vol_down`, `mute`, `power` | yes |
| `brightness` | both | `pct` 1–100, `auto` bool | yes |
| `ping` | both | (none) | no, answered with `pong` |
| `pong` | both | (none; `id` = the ping's id) | no |

### `hello`

```json
{"t":"hello","id":0,"v":1,"name":"Venture Phone","caps":["notify","lights"]}
{"t":"hello","id":0,"v":1,"name":"Venture Watch","caps":["notify","lights","vibrate"]}
```

`v` is the protocol version. `caps` lists the features the sender supports. Known values are `notify`, `lights`, `switches`, `locks`, `weather`, `hourly`, `settings`, `cameras`, `find`, `media`, `steps` and `vibrate` (watch only). The watch answers the phone's hello with an `ack` and then its own `hello`. If the two `v` values differ, the phone sends nothing more, tells the user that the watch firmware needs an update, and disconnects.

### `notify`

```json
{"t":"notify","id":7,"title":"Front door","body":"Front door opened","prio":1,"tag":"door","ts":1765200000}
```

- `prio`: `0` silent, `1` normal, `2` urgent. The watch vibrates for `prio` ≥ 1. It SHOULD vibrate longer or repeat the vibration for `2`.
- `tag` (optional): a notification with the same `tag` as one already on the watch replaces it.
- `ts`: Unix time in seconds when Home Assistant sent it. The watch shows this time, not the arrival time. This matters for queued notifications.
- The watch keeps at least the last 5 notifications. The newest is shown first.

### `notify_clear`

```json
{"t":"notify_clear","id":8,"tag":"door"}
```

Removes every notification with that tag. Ack `ok:true` even if there was none.

### `entities`

```json
{"t":"entities","id":9,"items":[{"eid":"light.porch","name":"Porch","kind":"light","dim":false},{"eid":"light.kitchen","name":"Kitchen","kind":"light","dim":true}]}
```

This is the full, ordered list of favorites to show. It replaces any earlier list. `kind` is `"light"`, `"switch"` (on/off only) or `"lock"` (a door lock). The watch MUST skip items with a kind it doesn't know, so older watches simply don't show switches and locks. `dim: true` means the light supports brightness. It is always `false` for switches and locks. For lights only, `ct: true` means warm and cool white (colour temperature), and `rgb: true` means full colour. Both are left out when false. They decide which colours the watch offers (see `cmd`). `eid` is the Home Assistant entity id and is the key for `state` and `cmd`. The watch shows `name` and never shows `eid`. `name` is the user's "Name on watch" from the app when one is set, otherwise Home Assistant's friendly name. The phone sends `state` for every item right after this message.

### `state`

```json
{"t":"state","id":10,"eid":"light.kitchen","on":true,"bri":40}
{"t":"state","id":11,"eid":"light.porch","on":false}
{"t":"state","id":12,"eid":"lock.front_door","on":true,"st":"locked"}
```

For a lock, `on` means locked, and `st` is the detail: `locked`, `unlocked`, `locking`, `unlocking`, `jammed`, `open` or `unavailable`. Only `locked` sets `on:true`. The watch SHOULD show `st` in words. For a switch, `on` is on, just like a light without `bri`.

The current state reported by Home Assistant. `bri` is brightness in percent and is only sent while a dimmable light is on. The watch shows only these values. After sending a `cmd` it MUST NOT change the light on screen until a `state` arrives (it MAY show a "sending" indicator). A `state` for an `eid` not in the current list is acked `ok:true` and ignored.

### `cmd`

```json
{"t":"cmd","id":3,"eid":"light.kitchen","op":"toggle"}
{"t":"cmd","id":4,"eid":"light.kitchen","op":"set","bri":70}
{"t":"cmd","id":5,"eid":"light.kitchen","op":"set","on":false}
```

- `toggle`: flip on/off. For a lock, `toggle` only ever locks: on a locked lock the phone answers `bad_field`. A watch MUST send locks an explicit `set` that matches what its screen showed: `on:false` (unlock) only for a lock shown as locked, after the confirmation below, and `on:true` (lock) otherwise, including when the state is unknown. Then a stale state on the watch can't unlock the door. While a lock is `locking` or `unlocking`, the phone answers `busy`.
- **Unlocking needs a confirmation on the watch.** When the selected lock is locked, the first press MUST only show "Press again" and send nothing. Only a second press within 5 s sends the `cmd`. Locking takes one press. The phone can refuse unlocking from the watch entirely (a user setting), and then answers `not_allowed`.
- `set` for a lock: `on:true` locks and `on:false` unlocks; `bri` is `bad_field`. For a switch: `on` only; `bri` is `bad_field`.
- `set` with `color` (lights only): one of `warm`, `cool`, `red`, `green`, `blue`. It turns the light on in that colour. `warm` and `cool` need `ct` or `rgb`: the phone uses 2700 K and 5000 K when the light has colour temperature, otherwise an RGB tint. `red`, `green` and `blue` need `rgb`. A colour the light can't show, any other value, or a colour for a switch or lock is `bad_field`. Colour commands are sent at once and never coalesced.
- `set` for a light: needs at least one of `on` and `bri`. `bri` 1–100 turns the light on at that brightness, and `bri: 0` turns it off. `on:false` turns the light off even if `bri` is also given. `on:true` alone turns it on at its last brightness.
- The phone acks when Home Assistant has accepted the service call (`ok:true`), or with `ok:false` and an error (see below). The result shows up later as a `state` message. The watch SHOULD send at most one `cmd` per light every 300 ms.
- The phone also debounces. The first `set` for a light opens a 250 ms window. Later `set`s for that light within the window replace it, and only the last one is sent to Home Assistant. Every command in the window gets the ack of that call. The window doesn't restart, so even a steady stream reaches Home Assistant every 250 ms.

### `ack`

```json
{"t":"ack","id":12,"ack":3,"ok":true}
{"t":"ack","id":13,"ack":4,"ok":false,"err":"unknown_entity"}
```

| `err` | Meaning |
|---|---|
| `bad_json` | the message was not a JSON object (normally not acked: no id) |
| `unknown_type` | `t` not known; the id was readable |
| `bad_field` | a required field is missing or out of range |
| `unknown_entity` | `eid` is not in the current favorites list |
| `busy` | can't handle it now; the sender MAY retry later |
| `ha_offline` | the phone is not connected to Home Assistant |
| `not_allowed` | unlocking from the watch is turned off in the phone app |
| `failed` | anything else |

### `time`

```json
{"t":"time","id":14,"epoch":1765200000,"tz_offset_min":-360}
```

`epoch` is Unix time in seconds (UTC). `tz_offset_min` is local time minus UTC in minutes (US Central standard time = −360). The watch sets its RTC from `epoch` and shows `epoch + tz_offset_min × 60`. The phone sends `time` on every connect, when the phone's time zone changes, and at least every 6 hours.

### `weather` (phone → watch)

```json
{"t":"weather","id":20,"cond":"Partly cloudy","temp":21,"unit":"C","days":[{"d":"Today","cond":"Rain","hi":24,"lo":15,"pop":80},{"d":"Wed","cond":"Sunny","hi":20,"lo":12}]}
```

This message is for the watch's clock screen and its Weather app. The phone sends it only to a watch whose `hello` caps include `weather`, so older watches never see it. It is sent after each connect and whenever the weather changes. `cond` is short ASCII words, at most 14 characters ("Partly cloudy", "Storms, rain"). `temp`, `hi` and `lo` are whole degrees in `unit` (`C` or `F`). Each may be missing. `days` holds at most 7 forecast days, starting with "Today" (or tomorrow, if the integration has no day for today), the rest named by weekday ("Wed"). A watch MAY keep fewer: the first watches kept 3. `pop` (optional, 0–100) is the chance of rain or snow that day in percent. An empty `cond` clears the weather because the user picked none. The source is the Home Assistant `weather.*` entity chosen in the app: current conditions from its state and attributes, and the forecast from `weather.get_forecasts` (daily).

### `hourly` (phone → watch)

```json
{"t":"hourly","id":21,"day":0,"hours":[{"h":14,"cond":"Rain","temp":20,"pop":70},{"h":15,"cond":"Cloudy","temp":19}]}
```

The hourly forecast for one day of the last `weather` message, for the watch's Weather app (tap a day). The phone sends it only to a watch whose `hello` caps include both `weather` and `hourly`. `day` is the index into that message's `days` (0–6). `hours` holds up to 24 entries for that day in local time, oldest first, without the hours that have passed: `h` is the hour (0–23), `cond` is as in `weather`, `temp` is whole degrees in the weather's `unit`, and `pop` (0–100) is the chance of rain or snow. `temp` and `pop` may be missing. An empty `hours` means there is no hourly forecast for that day; integrations usually give about 2 days.

The phone sends one `hourly` per day after each connect, and again for a day whose hours change. It sends them after the `weather` they belong to. The watch keeps the hours of each day until the next `hourly` for it, and drops the hours of days a new `weather` no longer has. `day` outside 0–6, more than 24 hours, `h` outside 0–23 or `pop` outside 0–100 is `bad_field`. The source is `weather.get_forecasts` (hourly) on the same entity.

### `find` (both directions)

```json
{"t":"find","id":9,"on":true}
```

Find my phone. **Watch → phone:** `on:true` makes the phone ring, `on:false` stops it. The phone acks `ok:true` once it rings (or has stopped), or `failed` if it can't make a sound. **Phone → watch** (only to watches whose `hello` caps include `find`): whether the phone is ringing now. The phone sends it after each connect and whenever that changes, including when it was stopped on the phone or stopped by itself (after 5 minutes in the Android app), so the watch never shows a stale "Stop". A watch that loses the connection doesn't know any more, and shows the button as "Ring" until the phone says otherwise.

The Android app rings on the alarm stream at full volume, so it also sounds when the phone is on silent or vibrate, and puts the alarm volume back when it stops. Do Not Disturb set to "Total silence" still mutes it.

### `cameras` (phone → watch)

```json
{"t":"cameras","id":22,"items":[{"eid":"camera.front_door","name":"Front door"},{"eid":"camera.driveway","name":"Driveway"}]}
```

The cameras the watch's Cameras app lists: every `camera.*` entity in Home Assistant, sorted by name, at most 12. The phone sends it only to watches whose `hello` caps include `cameras`, after each connect and when the list changes. It replaces any earlier list. A watch keeps the pictures of cameras that are still in it.

### `snap` (watch → phone)

```json
{"t":"snap","id":5,"eid":"camera.front_door","w":112,"h":63}
```

The watch asks for a picture of a camera from the current `cameras` list, `w` × `h` pixels (16–240 each). The phone crops the camera's picture to that aspect ratio, from the middle, so it fills the size without being squeezed, and scales it. The T15 firmware asks for 112 × 63 for its list and 240 × 240 for a camera on the full screen. The phone acks at once: `ok:true` when it will send a picture (or `img` with `err`), `unknown_entity` for a camera not in the list, `ha_offline`. A watch SHOULD have at most one `snap` waiting for its picture, and give up after 20 s.

### `img` (phone → watch)

```json
{"t":"img","id":23,"eid":"camera.front_door","w":112,"h":63,"part":0,"parts":1,"ts":1765200000,"data":"/9j/4AAQSkZJRgABAQ..."}
{"t":"img","id":24,"eid":"camera.garage","w":240,"h":240,"part":0,"parts":0,"data":"","err":"failed"}
```

A picture for a `snap`: a **baseline JPEG** (not progressive) of exactly `w` × `h`, base64 in `data`, split into `parts` messages of at most 3000 base64 characters each, `part` 0, 1, ... in order. The phone sends all parts of one picture, each after the ack of the one before, before any part of another picture. The watch decodes the picture once the last part arrives. `ts` is when the phone fetched it (Unix seconds). At most 24 parts (about 54 kB); the Android app keeps pictures to about 0.4 bytes per pixel (a 240 × 240 picture is usually 10–15 kB, 5–7 parts). A part out of order, `data` that isn't base64 or a picture too big is `bad_field`, and the watch drops the picture. When the phone has no picture (Home Assistant gave none, or it couldn't be converted), it sends one `img` with `parts` 0 and `err`. The source is Home Assistant's `GET /api/camera_proxy/<entity>`.

Camera pictures are private. Until the link is encrypted (§2 "Security"), anyone close enough with a Bluetooth sniffer could see them, as they could the notifications.

### `media` (phone → watch)

```json
{"t":"media","id":30,"active":true,"access":true,"app":"Spotify","title":"A song","artist":"Someone","album":"An album","playing":true,"pos":61000,"dur":215000,"vol":40,"muted":false,"art":"3f9a1c22"}
{"t":"media","id":31,"active":false,"access":false,"playing":false,"vol":40,"muted":false}
```

What is playing on the phone, for the watch's Music app. The phone sends it only to watches whose `hello` caps include `media`, after each connect and whenever the track, play state, volume or album art changes, or the position jumps (a seek). It doesn't send it as the song plays: `pos` is the position in ms when it was sent, and the watch moves it on by itself while `playing`, up to `dur` (ms; missing for live streams). `active` false means no player has anything loaded; then only `access`, `vol` and `muted` count. `access` false means the phone app can't see the players (on Android it needs notification access); the buttons still work, as media keys. `vol` is the player's volume in percent: the media volume, or the cast device's when the sound plays elsewhere. Text fields are cut to 60 (`title`) and 40 characters (`app` 20). `art` is a short key that changes when the album art changes, missing when there is none. To get the picture the watch sends `snap` with `eid` `"media"` at the size it wants, and the phone answers as for a camera (`img`, crop to fill), from the art the player gave, without Home Assistant.

### `media_cmd` (watch → phone)

```json
{"t":"media_cmd","id":12,"op":"toggle"}
```

A Music button: `toggle` (play/pause), `next`, `prev`, `vol_up`, `vol_down`, `mute` (mutes, or unmutes when muted). The phone acks `ok:true` once it has passed the button on, or `failed`, and then sends a fresh `media` if anything changed. A phone app that doesn't know `media_cmd` answers `unknown_type`, and an older one that doesn't know an `op` answers `bad_field`. The Android app sends play/pause, next and previous as media keys, as a headset does, so they reach the app that played last and it may start playing from the background.

`queue` asks for the player's queue: the phone acks, then sends a `queue` message. `play_item` plays the queue entry `qid` (required, from that message), and then plays if the player was paused.

### `queue` (phone → watch)

```json
{"t":"queue","id":40,"items":[{"qid":41,"title":"Before","artist":"Someone"},{"qid":42,"title":"Now playing","artist":"Someone"}],"cur":42}
```

The answer to `media_cmd` `queue`: up to 20 songs of the player's queue, in order: 2 before the one playing now (`cur`), that one, and what follows. `cur` is missing when the player doesn't say which entry plays. `qid` is the player's id of the entry, a number that fits 64 bits. `items` is empty when the player shares no queue (some don't). It is sent only when asked for; a watch asks again each time it shows the queue.

### `players` (phone → watch)

```json
{"t":"players","id":50,"items":[{"eid":"media_player.living_room_shield","name":"Living room","st":"playing","app":"Netflix","title":"Chapter 3","sub":"House of Cards S1 E3","pos":1260000,"dur":3120000,"vol":35,"muted":false,"art":"5d1e0a7c"},{"eid":"media_player.bedroom_shield","name":"Bedroom","st":"off","vol":20,"muted":false}]}
```

The TVs for the watch's TV app: Home Assistant media players (an NVIDIA Shield through the Android TV Remote or Google Cast integration, a Chromecast, a smart TV), in the order the watch shows them. The user picks them in the phone app; until then, every player with "shield" in its name or entity id. The phone sends the whole list only to watches whose `hello` caps include `players`, after each connect and whenever anything the watch shows changes. It doesn't send it as a show plays: `pos` moves on by itself on the watch, as in `media`, and only a jump of more than 2 s is sent. `st` is Home Assistant's state: `playing`, `paused`, `idle`, `on`, `off`, `standby`, `buffering` or `unavailable` (a player the user picked that Home Assistant doesn't have is `unavailable`). `app` is the app or source, `sub` the artist, or the series and episode ("House of Cards S1 E3"), else the album. While off, standby or unavailable only `vol` and `muted` are sent. `vol` is missing when the player doesn't say. Text fields are cut as in `media` (`name` and `app` 20, `title` 60, `sub` 40). `art` is a short key that changes with the picture of what it plays; the watch asks for that picture with `snap` of the player's `eid`, and the phone answers with `img`, from Home Assistant's `entity_picture` (only from Home Assistant itself).

### `player_cmd` (watch → phone)

```json
{"t":"player_cmd","id":13,"eid":"media_player.living_room_shield","op":"toggle"}
```

A TV button for the player `eid`: `toggle` (play/pause), `next`, `prev`, `vol_up`, `vol_down`, `mute` (mutes, or unmutes when muted), or `power` (turns it on when off or on standby, otherwise off). The phone calls Home Assistant's `media_player` service (`media_play_pause`, `media_next_track`, `media_previous_track`, `volume_up`, `volume_down`, `volume_mute`, `turn_on` / `turn_off`) and acks `ok:true` once Home Assistant has done it, or `failed` (Home Assistant refused or took more than 6 s), `ha_offline`, or `unknown_entity` for a player the watch isn't shown. The new state follows in `players`. `queue` and `play_item` are `bad_field` here, and `power` is `bad_field` in `media_cmd`. A phone app that doesn't know `player_cmd` answers `unknown_type`.

### `brightness` (both directions)

```json
{"t":"brightness","id":60,"pct":70,"auto":true}
{"t":"brightness","id":14,"pct":40,"auto":false}
```

The watch's screen brightness, in percent of full (1–100). Phone → watch, only to watches whose `hello` caps include `brightness`: the level to use now and whether it is automatic. It is sent after each connect and whenever either changes. In automatic mode the phone works the level out from its light sensor (10% in the dark, about 40% at 10 lux, 70% at 100 lux, 100% from 1000 lux) and sends it when it moves by 5 points or more. While the phone's proximity sensor is covered (a pocket), it keeps the last level. Before the first reading, or on a phone without a light sensor, it sends the level set by hand. Watch → phone: the user changed it on the watch: `auto` false sets `pct` by hand, and `auto` true goes back to automatic (`pct` is then what the watch shows). The phone saves it as its setting, acks, and sends the resulting `brightness` back. While its own change is waiting to be sent, or for its ack, the watch ignores the phone's `brightness`, so the user's last tap wins. A change made while the phone is away is sent after the next `hello`. A `pct` outside 1–100 is `bad_field`.

### `settings` (phone → watch)

```json
{"t":"settings","id":5,"wake_s":10,"lock_s":10}
```

These are watch options from the phone app, sent after each connect and whenever one changes, only to watches whose `hello` caps include `settings`. `wake_s` (1–120) is how many seconds a double press of the button shows the screen while the watch is locked. `lock_s` (0–600, optional) is how many seconds without a touch or press before the watch locks itself and turns the screen off. 0 means never; when it's missing, the watch keeps its current value (10 at boot). `step_goal` (100–100000, optional) is the daily step goal the watch's Steps app shows; when it's missing, the watch keeps the one it has (10000 at first). Values outside these ranges are `bad_field`.

### `steps` (watch → phone)

```json
{"t":"steps","id":12,"date":"2026-12-09","hours":[0,0,0,0,0,0,0,350,1200,640,210,0,0,0,0,0,0,0,0,0,0,0,0,0],"total":2400}
```

One local day of steps from the watch's step counter (the BMA423's), by hour: `hours[0]` is 00:00–00:59 in the watch's time zone (from `time`), `total` their sum. The watch sends a day whenever its count changed (today at most once a minute), and, after each connect, every day it keeps (the last 7). A later `steps` for the same `date` replaces the earlier one; the Android app keeps the larger count of each hour, so a watch that lost its memory can't lower a day. The phone acks; a phone app that doesn't know `steps` answers `unknown_type`, and the watch stops sending until the next connect. A bad `date`, not 24 hours, a count out of range or a `total` that isn't the sum is `bad_field`.

### `ping` / `pong`

```json
{"t":"ping","id":20}
{"t":"pong","id":20}
```

Either side MAY ping. The receiver answers with `pong` using the same `id`, within 2 s. The phone pings after 30 s with no traffic. If 3 pings in a row go unanswered, it disconnects and reconnects.

## 5. Acks, timeouts and retries

- Every message except `ack`, `ping` and `pong` MUST be answered with an `ack` for its `id`.
- **Timeout 2 s, 3 retries**: if no ack arrives within 2 s, the sender resends the whole message (all frames) with the **same id**, up to 3 times (4 attempts in total). After that the message has failed.
- The receiver MUST remember the ids of at least the last 16 messages it received per connection. A repeated id is acked again, with the same `ok`/`err` as before, but **not applied again** (so a vibration doesn't happen twice). This memory is cleared on disconnect.
- A sender MAY have several messages awaiting an ack at once. Acks can arrive in any order.
- What happens after a failure:
  - phone `notify`: put it back in the notify queue (§6) for the next connection;
  - phone `entities`/`state`/`time`: nothing; they're resent on the next connect anyway;
  - watch `cmd`: show "Not sent" to the user. Don't retry on its own.

## 6. Connection sequence

On every connection (first connect and each reconnect), the phone:

1. connects, requests MTU 247 and waits for `onMtuChanged` (falling back to 23 after 2 s);
2. discovers services and turns on notifications on `TX` (writes `0x0001` to its CCCD);
3. reads `INFO`;
4. sends `hello`, then waits for the watch's ack **and** its `hello` (timeout 5 s; then it disconnects and retries);
5. sends `time`;
6. sends `entities`;
7. sends `state` for every item in the list;
8. sends queued `notify` messages, oldest first.

The phone queues `notify` messages while disconnected. The queue holds at most 20 (the oldest is dropped first) and drops messages queued more than 30 minutes ago; both are app settings (T12). A queued notify with the same `tag` as a newer one is replaced. `notify_clear` for a tag removes it from the queue as well.

After the sequence, the phone sends `entities` and states again when the favorites change, `state` whenever Home Assistant reports a change to a favorite, and `notify` as notifications arrive.

The watch:
- resets its frame buffer and id memory on each connection;
- keeps the last entity list, states and notifications across disconnects, and shows them marked as possibly out of date (for example "Last update 10:42") until the phone reconnects;
- MAY send `cmd` only after it has received the phone's `hello` on this connection.

Reconnect timing is the phone's job (T10): exponential backoff with jitter, from 1 s up to 60 s.

## 7. Versioning

- Additions that older code can safely ignore (new optional fields, new `caps` values) don't change `v`.
- A new message type that the other side must understand, or any change in meaning, increases `v`. A receiver that gets an unknown `t` answers `ack ok:false err:"unknown_type"`.

## 8. Worked example: a `notify` split at MTU 23

Message (107 bytes of UTF-8 JSON):

```json
{"t":"notify","id":7,"title":"Front door","body":"Front door opened","prio":1,"tag":"door","ts":1765200000}
```

At MTU 23 each frame carries 19 payload bytes, so the message takes 6 frames:

| Frame | Header | Hex (header first) | Payload text |
|---|---|---|---|
| 1 | `80` FIRST, seq 0 | `80 7b 22 74 22 3a 22 6e 6f 74 69 66 79 22 2c 22 69 64 22 3a` | `{"t":"notify","id":` |
| 2 | `01` seq 1 | `01 37 2c 22 74 69 74 6c 65 22 3a 22 46 72 6f 6e 74 20 64 6f` | `7,"title":"Front do` |
| 3 | `02` seq 2 | `02 6f 72 22 2c 22 62 6f 64 79 22 3a 22 46 72 6f 6e 74 20 64` | `or","body":"Front d` |
| 4 | `03` seq 3 | `03 6f 6f 72 20 6f 70 65 6e 65 64 22 2c 22 70 72 69 6f 22 3a` | `oor opened","prio":` |
| 5 | `04` seq 4 | `04 31 2c 22 74 61 67 22 3a 22 64 6f 6f 72 22 2c 22 74 73 22` | `1,"tag":"door","ts"` |
| 6 | `45` LAST, seq 5 | `45 3a 31 37 36 35 32 30 30 30 30 30 7d` | `:1765200000}` |

The watch reassembles the 107 bytes, parses them, shows the notification, vibrates (`prio` 1), and answers `{"t":"ack","id":1,"ack":7,"ok":true}` (36 bytes). At MTU 23 that ack is itself 2 frames: `80` + 19 bytes, then `41` + 17 bytes. At MTU 247 the whole notify is one frame: `c0` followed by the 107 bytes.

## 9. Firmware checklist

- [ ] Advertise the name and the service UUID. Set the preferred MTU to 247.
- [ ] `RX` accepts both Write and Write Without Response. `TX` notifies. `INFO` returns at most 64 bytes of JSON.
- [ ] Reassemble frames as in §3. Reject anything out of order and reset on disconnect.
- [ ] Parse JSON with a fixed-size document (ArduinoJson `JsonDocument` with a 4096-byte limit). Ignore unknown keys.
- [ ] Ack everything except `ack`/`ping`/`pong`. Remember the last 16 ids and don't apply repeats twice.
- [ ] Split outgoing messages to the current MTU, with the 2 s ack timeout and 3 retries for `cmd`.
- [ ] Answer `hello` with an ack and then your own `hello`. Answer `ping` with `pong` (same id).
- [ ] Show lights only from `state` messages. Never update one on screen just because a `cmd` was sent.
