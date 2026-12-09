# Bluetooth watch connection (T10)

The app is the BLE central and the watch is the peripheral. The protocol is in [protocol.md](protocol.md).

## How it is built

| Piece | Where | Notes |
|---|---|---|
| `GattClient` / `GattEvent` | `core-transport/…/ble/GattClient.kt` | The parts of `BluetoothGatt` the transport needs, so everything above it can be unit-tested. |
| `GattQueue` | `…/ble/GattQueue.kt` | Runs one GATT operation at a time (Android drops overlapping ones), each with a timeout. |
| `BleWatchTransport` | `…/ble/BleWatchTransport.kt` | Connect, request MTU 247, discover services, turn on TX notifications, read INFO, hello. Then frames over RX (Write Without Response) and TX. Reconnects with backoff (1 s doubling to 60 s, with jitter) until you tap Disconnect. Pings every 30 s; after 3 missed pongs it treats the link as lost. |
| `AndroidGattClient` | `…/ble/AndroidGattClient.kt` | Android 17 (API 37) and later use `connectGatt(BluetoothGattConnectionSettings, …)`; older versions use `connectGatt(context, false, cb, TRANSPORT_LE)`, which API 37 deprecates. |
| `BleScanner` | `…/ble/BleScanner.kt` | Scans with a filter on the service UUID, in low-latency mode. The Watch tab stops after 15 s. |
| `PhoneSession` | `core-transport/…/PhoneSession.kt` | The message channel and hello handshake. The BLE and virtual transports share it. |

The phone remembers the last watch's address (DataStore) and reconnects to it when you tap Connect. "Forget this watch" clears it.

## Permissions (checked against developer.android.com, December 2026)

| Android | Declared | Asked at runtime |
|---|---|---|
| 12 and later | `BLUETOOTH_SCAN` (`neverForLocation`), `BLUETOOTH_CONNECT` | both, from the Watch tab, after a short explanation |
| 11 and older | `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_FINE_LOCATION` (all `maxSdkVersion 30`) | location (Android requires it to scan) |
| 13 and later | `POST_NOTIFICATIONS` | in T11, for the service notification |

If you refuse, the tab explains why the permission is needed and offers "Open app settings". If Bluetooth is off, it offers "Turn on Bluetooth".

## Pairing (bonding)

If the watch requires an encrypted link, Android starts "Just Works" pairing by itself. It shows a **Pairing request** notification ("Pair & connect"), and the GATT operation waits until you answer. The app shows *"Confirm pairing: Android is showing a Bluetooth "Pairing request". Tap it and choose Pair."* and waits up to 60 s. Then it carries on over the encrypted link. If nobody confirms, it reconnects later and Android asks again.

**Security note (future work):** "Just Works" pairing encrypts the link but does not authenticate it, so an attacker nearby during pairing could intercept it (a man-in-the-middle attack). The watch has a screen, so a later firmware version should use passkey or numeric-comparison pairing (LE Secure Connections with MITM protection).

## Trying it in the emulator (no hardware)

The emulator's Bluetooth is simulated by netsim (see [emulator-bluetooth.md](emulator-bluetooth.md)). `tools/watch-sim/watch_sim.py` is a simulated watch: a separate Python implementation of protocol v1, using Bumble, that joins netsim's radio.

```bash
scripts/emu-start.sh && scripts/app-install.sh
scripts/watch-sim.sh                            # advertises "Venture Watch SIM"; type "toggle light.kitchen", "show", ...
scripts/watch-sim.sh --encrypt                  # the same, but requires a bonded, encrypted link
scripts/watch-sim.sh --cmd-after-hello light.kitchen --log /workspace/.cache/sim.jsonl
```

Then, in the app's debug build: **Watch → Testing → Bluetooth watch → Allow Bluetooth → Search for watches → Connect to Venture Watch SIM**.

What was checked this way on 2026-12-08 (emulator, API 37):

- The scan finds the watch by service UUID.
- MTU 247 is negotiated (Android asks for 517; the watch caps it at 247).
- INFO is read: `sim-0.1.0`, battery 73%.
- The hello, time, entities and states sequence matches protocol.md §6.
- A 256-byte test notification ("Send a test notification" on the Watch tab) arrives in 2 frames, is put back together and acked.
- The watch's `cmd toggle light.kitchen` reaches the app and is answered. Until T13 the answer is `busy`.
- With the app build that didn't yet answer commands, the watch retried the same `cmd` id 4 times, as protocol.md §5 requires.
- When the simulated watch is stopped and restarted, the app reconnects on its own (about 3 s after the watch is back).
- `--encrypt` brings up Android's pairing notification. After "Pair & connect", the device shows as bonded and the link is encrypted.

## With the real watch (T15)

netsim can't use the host's Bluetooth adapter. So the real T-Watch is tested in two ways: from the dev host's own adapter with `scripts/ble-probe.py`, and with the app on a physical Android phone. Firmware details are in [watch-fw/README.md](../watch-fw/README.md).

**From the dev host (no phone):**

1. `scripts/watch-backup.sh` once, then `scripts/watch-flash.sh`.
2. `scripts/ble-probe.py --shots .cache/probe-shots`. This runs every protocol step against the watch, checks each message on the watch's serial log, and saves a watch screenshot after each step. It needs Bluetooth turned on on the host: no rfkill block, adapter powered.

**With a phone:** connect the phone over USB with USB debugging turned on. Run these commands on the host, not in the container, because the container's `adb` can't see USB phones:

```bash
adb install -r -t ~/Downloads/venture-watch-debug.apk        # or android/app/build/outputs/apk/debug/app-debug.apk
# Optional, debug build only: point the app at the dev HA. The token goes as a file (D4).
pkg=com.venturewatch.companion; dir=/sdcard/Android/data/$pkg/files
adb shell mkdir -p $dir && adb push ha-dev/.token $dir/ha-token.txt
adb shell am broadcast -a $pkg.DEBUG_CONFIGURE -n $pkg/.debug.DebugConfigureReceiver \
  --es url http://<host LAN IP>:8123 --ez allow_http true
```

In the app, go to **Watch → Bluetooth watch → Search**, pick `VentureWatch-XXXX`, then **Connect**. "Send a test notification" shows on the watch. The side button (or serial `t`) sends a `cmd`. Both appear in the **Log** tab (or `adb logcat -s VentureWATCH VentureCMD VentureERROR`) and on the watch's serial log (`scripts/watch-monitor.sh`).

### When the host's Bluetooth is flaky

Tested on 2026-12-08 with the dev host's Intel AC 9260:
- While another program keeps the adapter scanning, connection setup often fails, and open links drop. The watch logs **disconnect reason 0x228** ("instant passed": link-layer packets were lost). The GNOME Settings Bluetooth page counts, because it scans for as long as it is open. Check with `bluetoothctl show`: `Discovering: yes` while nothing of ours is scanning. Close that page before testing. Closing it on 2026-12-08 removed every failed connection attempt: two probe runs in a row connected first time, where earlier 2 runs out of 5 failed.
- Linux asks for a 420 ms supervision timeout by default. The firmware asks for 4 s after connecting (15–30 ms interval, no latency), so short radio gaps don't end the link.
- **Advertising slows down when the phone is away.** After boot and after every disconnect the watch advertises every 30–60 ms (NimBLE's default) for 30 s, then every 0.5–1 s (`EV advertising slowly (0.5-1 s)`). The app's reconnect backoff grows to 60 s anyway, so a reconnect after that takes at most about 1 s longer. A quick disconnect and reconnect within 30 s is as fast as before.
- **Link settings follow the lock state.** For the first 10 s after connecting (the first sync) and while unlocked, the watch asks for the fast settings: 15–30 ms interval, no latency, 4 s timeout. About 10 s after connecting, and at every lock, it asks for the slow settings while locked: 30–50 ms interval, slave latency 9, 6 s timeout. With latency the watch may skip up to 9 connection events, so a message from the phone waits at most (9 + 1) × 50 ms = 0.5 s. The watch sends nothing while locked, and unlocking asks for the fast settings again. Each request and each granted change is logged (`EV link: asking for slow settings (try 1, rc 0)`, `EV link: status 0, interval 48.75 ms, latency 9, timeout 6000 ms`). If the phone grants something else, the watch asks again, up to 3 times. A request made while another is pending is retried 1 s later and doesn't count as a try.
- `ble-probe.py` retries the connection up to 5 times.
- The watch logs the reason for every disconnect, so radio problems (0x208, 0x228) can be told apart from a normal hang-up (0x213).
