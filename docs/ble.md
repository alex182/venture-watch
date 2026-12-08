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

netsim can't use the host's Bluetooth adapter, so the real T-Watch needs the T15 firmware and a physical Android phone connected with `adb`:

1. Flash the T15 firmware (it advertises the same service).
2. `adb install` the debug APK on the phone. In the app, go to **Watch → Bluetooth watch → Search → Connect**.
3. Use "Send a test notification", then press the watch's button to send a `cmd`. Both appear in `adb logcat -s VentureBle VentureWatchSync`.
