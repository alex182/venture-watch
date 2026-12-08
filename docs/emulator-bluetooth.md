# Bluetooth in the Android emulator

Tested on 2026-12-08 with emulator 37.3.10 and the `android-37.0` Google APIs x86_64 image, headless in the dev container.

## Short answer

| Question | Answer |
|---|---|
| Does the emulator have virtual Bluetooth? | **Yes.** Each emulator starts `netsimd` (Android's network simulator) automatically. Bluetooth is on in the guest (`settings get global bluetooth_on` = 1), and the BLE controller appears in netsim as `BB:BB:BB:00:00:01`. |
| Can two emulators talk BLE to each other? | **Probably yes, but not tested.** All emulators on one machine attach to the same `netsimd` instance, which is one shared radio. We didn't run two emulators, because the approach below is more useful. |
| Can a non-Android program join the virtual radio? | **Yes, tested.** netsim exposes a raw HCI socket (`hci.port` in `/tmp/netsim.ini`, 6402 here). A [Bumble](https://github.com/google/bumble) device connected with `tcp-client:127.0.0.1:6402` joined the radio and advertised. netsim's `/v1/devices` showed the Bumble device with `tx_count: 3` and the emulator's controller with `rx_count: 3`. |
| Can the emulator use the host's real Bluetooth adapter (to reach the real watch)? | **No.** `netsimd --help` has no option to attach a real controller; netsim simulates the radio. Testing the app against the real watch needs a physical Android phone over `adb` (see T10/T15). |

## What this means for the plan

- **T10 in the emulator:** build a small Bumble-based **simulated watch peripheral** in Python that implements the T8 GATT service and connects to netsim's HCI port. The app's real `BleWatchTransport` can then scan, connect, change MTU and exchange protocol v1 messages entirely inside the dev container. This replaces the original T15 idea of a second emulator running a `watch-sim` app: it's lighter, scriptable from tests, and doesn't need a second Android instance.
- **The real watch:** the T15 firmware stub, tested from the dev host's own adapter (`ble-probe.py`), plus a physical phone for the app.

We haven't yet seen the emulator's Android stack, rather than just its controller, report the Bumble device in a scan, because that needs an app. T10 confirms it.

## How to reproduce

Inside the dev container, with the emulator running (`scripts/emu-start.sh`):

```bash
cat /tmp/netsim.ini                        # hci.port, http.port, grpc.port
curl -s localhost:$(grep http.port /tmp/netsim.ini | cut -d= -f2)/v1/devices | jq '.devices[] | {id, name}'
python3 -m venv /tmp/bumble && /tmp/bumble/bin/pip install bumble
```

A minimal advertiser:

```python
import asyncio
from bumble.device import Device
from bumble.hci import Address
from bumble.transport import open_transport

async def main():
    async with await open_transport("tcp-client:127.0.0.1:6402") as (src, sink):
        dev = Device.with_hci("VentureWatch-TEST", Address("F0:F1:F2:F3:F4:F5"), src, sink)
        await dev.power_on()
        await dev.start_advertising(auto_restart=True)
        await asyncio.sleep(30)

asyncio.run(main())
```

The ports in `/tmp/netsim.ini` are chosen when the emulator starts and can change, so always read them from the file.
