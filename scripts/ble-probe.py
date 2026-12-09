#!/usr/bin/env python3
"""BLE probe for the real watch (T15). Runs on the dev host's own Bluetooth
adapter: bleak inside the `fw` container talks to the host's BlueZ over the
D-Bus socket that docker-compose mounts.

    scripts/ble-probe.py [--no-serial] [--shots DIR]

Steps: scan for the service UUID, connect, read INFO, hello handshake, the
docs/protocol.md §8 notify sent frame for frame at the default MTU, a large
UTF-8 notify split at the negotiated MTU, time/entities/state, a repeated id,
an unknown type, ping, and finally a serial `t` that must arrive as a `cmd`.
With serial (the default), every message sent must show up on the watch's
serial log byte for byte as "RX <json>". --shots saves a watch screenshot
(read over serial) after each visible step.
"""
import argparse
import asyncio
import contextlib
import json
import os
import queue
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)

if not os.path.exists("/.dockerenv"):
    # Re-run inside a fresh fw container (watch serial + host BlueZ), in a venv.
    args = []
    for a in sys.argv[1:]:
        if os.path.exists(a) or a.startswith("/") or a.startswith("."):
            rel = os.path.relpath(os.path.abspath(a), REPO)
            if rel.startswith(".."):
                sys.exit(f"{a}: paths must be inside the repo")
            a = f"/workspace/{rel}"
        args.append(a)
    venv = "/workspace/.cache/probe-venv"
    inner = (f"[ -x {venv}/bin/python ] || python3 -m venv {venv}; "
             f"{venv}/bin/pip install -q -r /workspace/tools/ble-probe-requirements.txt && "
             f'exec {venv}/bin/python -u /workspace/scripts/ble-probe.py "$@"')
    sys.exit(subprocess.call(
        ["docker", "compose", "-f", f"{REPO}/docker/docker-compose.yml", "--profile", "watch", "run", "--rm", "-T",
         "--no-deps", "fw", "bash", "-c", inner, "probe", *args]))

sys.path.insert(0, HERE)
import watch_serial  # noqa: E402
from bleak import BleakClient, BleakScanner  # noqa: E402

SERVICE = "a21117bd-efce-4b9b-a732-12914049b42f"
RX = "a21117be-efce-4b9b-a732-12914049b42f"
TX = "a21117bf-efce-4b9b-a732-12914049b42f"
INFO = "a21117c0-efce-4b9b-a732-12914049b42f"
FIRST, LAST, SEQ = 0x80, 0x40, 0x3F

# docs/protocol.md §8, the same fixed case as core-protocol FramingTest.
SPEC_JSON = ('{"t":"notify","id":7,"title":"Front door","body":"Front door opened",'
             '"prio":1,"tag":"door","ts":1765200000}')
SPEC_FRAMES = [bytes.fromhex(h) for h in (
    "80 7b 22 74 22 3a 22 6e 6f 74 69 66 79 22 2c 22 69 64 22 3a",
    "01 37 2c 22 74 69 74 6c 65 22 3a 22 46 72 6f 6e 74 20 64 6f",
    "02 6f 72 22 2c 22 62 6f 64 79 22 3a 22 46 72 6f 6e 74 20 64",
    "03 6f 6f 72 20 6f 70 65 6e 65 64 22 2c 22 70 72 69 6f 22 3a",
    "04 31 2c 22 74 61 67 22 3a 22 64 6f 6f 72 22 2c 22 74 73 22",
    "45 3a 31 37 36 35 32 30 30 30 30 30 7d",
)]

failures = []


def step(msg):
    print(f"\n== {msg}", flush=True)


def check(ok, msg):
    print(("  PASS " if ok else "  FAIL ") + msg, flush=True)
    if not ok:
        failures.append(msg)
    return ok


def dumps(msg):
    """Compact JSON in field order, like kotlinx.serialization in core-protocol."""
    return json.dumps(msg, separators=(",", ":"), ensure_ascii=False)


def split(data, payload):
    frames = []
    for i, off in enumerate(range(0, len(data), payload)):
        chunk = data[off:off + payload]
        header = i & SEQ
        if off == 0:
            header |= FIRST
        if off + payload >= len(data):
            header |= LAST
        frames.append(bytes([header]) + chunk)
    return frames


class Serial:
    """Reads the watch's serial log on a thread, so the BLE loop never blocks."""

    def __init__(self, log_path=None):
        self.port = watch_serial.open_port()
        self.lines = queue.Queue()
        self.log = open(log_path, "w", encoding="utf-8") if log_path else None
        threading.Thread(target=self._run, daemon=True).start()

    def _run(self):
        # Keep partial lines across reads (a timed-out read_line would drop them).
        buf = b""
        while True:
            buf += self.port.read(4096)
            *lines, buf = buf.split(b"\n")
            for raw in lines:
                line = raw.decode("utf-8", "replace").rstrip("\r")
                self.lines.put(line)
                if self.log and not (line.startswith("#") or (len(line) == 76 and " " not in line)):
                    self.log.write(f"{time.strftime('%H:%M:%S')} {line}\n")
                    self.log.flush()

    def next_line(self, deadline):
        try:
            return self.lines.get(timeout=max(0.0, deadline - time.monotonic()))
        except queue.Empty:
            return None

    def drain(self):
        while not self.lines.empty():
            self.lines.get_nowait()

    async def expect(self, wanted, timeout=5):
        """Waits for an exact log line. Returns True if it arrived."""
        deadline = time.monotonic() + timeout
        while True:
            line = await asyncio.to_thread(self.next_line, deadline)
            if line is None:
                return False
            if line == wanted:
                return True

    async def expect_any(self, wanted, timeout=5):
        """Waits for any of the exact log lines. Returns the line, or None."""
        deadline = time.monotonic() + timeout
        while True:
            line = await asyncio.to_thread(self.next_line, deadline)
            if line is None or line in wanted:
                return line

    def write(self, data):
        self.port.write(data)


@contextlib.asynccontextmanager
async def connected(dev, on_disconnect, attempts=5):
    """Connects with retries: on a busy host adapter (see docs/ble.md) BlueZ
    connection setup often fails before the link exists."""
    for i in range(1, attempts + 1):
        client = BleakClient(dev, disconnected_callback=on_disconnect)
        try:
            await client.connect(timeout=15)
            break
        except Exception as e:  # noqa: BLE001
            print(f"  connect attempt {i} of {attempts} failed: {e or type(e).__name__}", flush=True)
            if i == attempts:
                raise
            await asyncio.sleep(2)
    try:
        yield client
    finally:
        await client.disconnect()


class Link:
    def __init__(self, client):
        self.client = client
        self.buf = bytearray()
        self.expected = None
        self.inbox = asyncio.Queue()
        self.next_id = 0
        self.loop = asyncio.get_running_loop()

    def on_notify(self, _chr, data: bytearray):
        header, payload = data[0], bytes(data[1:])
        if header & FIRST:
            self.buf, self.expected = bytearray(), 0
        if self.expected is None or (header & SEQ) != self.expected:
            print(f"  ! dropped frame {data.hex()}")
            self.expected = None
            return
        self.buf += payload
        self.expected = (self.expected + 1) & SEQ
        if header & LAST:
            text = self.buf.decode()
            self.expected = None
            print(f"  <- {text}", flush=True)
            self.loop.call_soon_threadsafe(self.inbox.put_nowait, json.loads(text))

    async def write_frames(self, frames):
        for f in frames:
            await self.client.write_gatt_char(RX, f, response=False)

    async def send(self, msg, payload):
        if "id" not in msg:
            msg = {"t": msg["t"], "id": self.next_id, **{k: v for k, v in msg.items() if k != "t"}}
            self.next_id += 1
        text = dumps(msg)
        print(f"  -> {text}  ({len(text.encode())} bytes, {payload} per frame)", flush=True)
        await self.write_frames(split(text.encode(), payload))
        return msg, text

    async def recv(self, pred, timeout=5):
        deadline = time.monotonic() + timeout
        while True:
            try:
                m = await asyncio.wait_for(self.inbox.get(), max(0.01, deadline - time.monotonic()))
            except asyncio.TimeoutError:
                return None
            if pred(m):
                return m

    async def ack(self, msg_id, timeout=5):
        return await self.recv(lambda m: m.get("t") == "ack" and m.get("ack") == msg_id, timeout)


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--no-serial", action="store_true", help="don't check the serial log (watch not on USB)")
    ap.add_argument("--shots", help="directory for watch screenshots after each step")
    ap.add_argument("--timeout", type=float, default=20, help="scan timeout in seconds")
    args = ap.parse_args()

    log_path = os.path.join(args.shots, "watch-serial.log") if args.shots else None
    if log_path:
        os.makedirs(args.shots, exist_ok=True)
    ser = None if args.no_serial else Serial(log_path)
    shot_n = 0

    def shot(name):
        nonlocal shot_n
        if not (ser and args.shots):
            return
        shot_n += 1
        os.makedirs(args.shots, exist_ok=True)
        path = os.path.join(args.shots, f"{shot_n:02d}-{name}.png")
        watch_serial.capture_screenshot(ser.write, ser.next_line, path)
        print(f"  screenshot {path}")

    async def on_serial(text, what):
        if ser:
            check(await ser.expect("RX " + text), f"watch serial logged the reassembled {what} exactly")

    step(f"scan for service {SERVICE}")
    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: SERVICE in [u.lower() for u in ad.service_uuids], timeout=args.timeout)
    if not check(dev is not None, "found a watch advertising the service"):
        return 1
    print(f"  {dev.name} {dev.address}")
    check((dev.name or "").startswith("VentureWatch-"), f"name is VentureWatch-XXXX ({dev.name})")

    def on_disconnect(_client):
        print(f"  !! BLE link dropped at {time.strftime('%H:%M:%S')}", flush=True)

    async with connected(dev, on_disconnect) as client:
        step("connect and read INFO")
        try:
            await client._backend._acquire_mtu()  # BlueZ: learn the negotiated MTU
        except Exception as e:  # noqa: BLE001
            print(f"  (could not read the MTU: {e})")
        mtu = client.mtu_size
        print(f"  ATT MTU {mtu}")
        info_raw = bytes(await client.read_gatt_char(INFO))
        info = json.loads(info_raw)
        print(f"  INFO {info_raw.decode()}")
        check(len(info_raw) <= 64 and info.get("v") == 1 and "fw" in info and -1 <= info.get("bat", -2) <= 100,
              "INFO is ≤ 64 bytes with v=1, fw and bat")

        link = Link(client)
        await client.start_notify(TX, link.on_notify)
        if ser:
            ser.drain()

        step("hello handshake (frames of 19 bytes, as at the default MTU 23)")
        hello, text = await link.send({"t": "hello", "v": 1, "name": "ble-probe", "caps": ["notify", "lights"]}, 19)
        a = await link.ack(hello["id"])
        check(a is not None and a.get("ok") is True, "watch acked our hello")
        wh = await link.recv(lambda m: m.get("t") == "hello")
        check(wh is not None and wh.get("v") == 1 and "lights" in wh.get("caps", []), "watch sent its hello, v=1")
        if wh:
            await link.send({"t": "ack", "ack": wh["id"], "ok": True}, 19)
        await on_serial(text, "hello")
        shot("hello")

        step("§8 worked example: notify id 7, the exact 6 frames from the spec")
        await link.write_frames(SPEC_FRAMES)
        a = await link.ack(7)
        check(a is not None and a.get("ok") is True, "watch acked notify id 7")
        await on_serial(SPEC_JSON, "§8 notify")
        link.next_id = max(link.next_id, 8)
        shot("notify-spec")

        step("time, entities and states")
        # Auto-lock off for the run: the watch must not lock itself between steps.
        m, _ = await link.send({"t": "settings", "wake_s": 10, "lock_s": 0}, mtu - 4)
        check((await link.ack(m["id"]) or {}).get("ok") is True, "settings lock_s 0 (auto-lock off) acked")
        if ser:
            # It may have locked itself before the settings arrived: unlock it.
            ser.write(b"i\n")
            deadline = time.monotonic() + 3
            status = None
            while status is None or not status.startswith("EV status"):
                status = await asyncio.to_thread(ser.next_line, deadline)
                if status is None:
                    break
            if status and "locked=1" in status:
                ser.write(b"n\n")
                check(await ser.expect("EV long press (serial): unlocked, screen on"), "unlocked the watch first")
        now = int(time.time())
        m, text = await link.send({"t": "time", "epoch": now, "tz_offset_min": 0}, mtu - 4)
        check((await link.ack(m["id"]) or {}).get("ok") is True, "time acked")
        m, text = await link.send({"t": "entities", "items": [
            {"eid": "light.kitchen", "name": "Kitchen", "kind": "light", "dim": True},
            {"eid": "light.porch", "name": "Porch", "kind": "light", "dim": False},
            {"eid": "fan.attic", "name": "Attic fan", "kind": "fan", "dim": False}]}, mtu - 4)
        check((await link.ack(m["id"]) or {}).get("ok") is True, "entities acked (unknown kind skipped)")
        await on_serial(text, "entities")
        for st in ({"eid": "light.kitchen", "on": True, "bri": 40}, {"eid": "light.porch", "on": False},
                   {"eid": "light.unknown", "on": True}):
            m, text = await link.send({"t": "state", **st}, mtu - 4)
            check((await link.ack(m["id"]) or {}).get("ok") is True, f"state {st['eid']} acked")
        shot("clock")  # default screen: big clock, link, "New: <title>"
        if ser:
            # Double press of the side button. A previous run may have left the watch
            # on the Venture screen, so a first double press can land on the clock.
            on_venture = False
            for _ in range(2):
                ser.write(b"d\n")
                line = await ser.expect_any(["EV double press: venture screen", "EV double press: clock screen"])
                on_venture = line == "EV double press: venture screen"
                if on_venture or line is None:
                    break
                await asyncio.sleep(0.6)
            check(on_venture, "double press switches to the Venture screen")
        shot("lights")

        step(f"large notify split at the negotiated MTU ({mtu} → {mtu - 4} bytes per frame)")
        body = "Wäsche fertig: " + "ü" * 144 + "…"
        m, text = await link.send({"t": "notify", "title": "Waschmaschine – fertig", "body": body, "prio": 2,
                                   "tag": "washer", "ts": now}, mtu - 4)
        n_frames = len(split(text.encode(), mtu - 4))
        check(n_frames > 1, f"message needed {n_frames} frames at this MTU")
        check((await link.ack(m["id"]) or {}).get("ok") is True, "large notify acked")
        await on_serial(text, "large UTF-8 notify")
        shot("notify-large")

        step("repeat an id, unknown type, ping")
        _, text = await link.send(m, mtu - 4)  # same id again
        a = await link.ack(m["id"])
        check(a is not None and a.get("ok") is True, "repeated id acked again")
        if ser:
            check(await ser.expect(f"EV repeat of id {m['id']}: acked again, not applied"), "watch did not apply it twice")
        m, _ = await link.send({"t": "bogus"}, mtu - 4)
        a = await link.ack(m["id"])
        check(a is not None and a.get("ok") is False and a.get("err") == "unknown_type", "unknown type → unknown_type")
        m, _ = await link.send({"t": "ping"}, mtu - 4)
        p = await link.recv(lambda x: x.get("t") == "pong" and x.get("id") == m["id"], 2)
        check(p is not None, "ping answered with pong (same id) within 2 s")

        if ser:
            step("single button press (serial `b`) → after 0.5 s, cmd toggle for the first light")
            ser.write(b"b\n")
            cmd = await link.recv(lambda x: x.get("t") == "cmd")
            check(cmd is not None and cmd.get("eid") == "light.kitchen" and cmd.get("op") == "toggle",
                  "probe received cmd toggle light.kitchen")
            if cmd:
                await link.send({"t": "ack", "ack": cmd["id"], "ok": True}, mtu - 4)
            shot("cmd-sending")  # acked, but no state yet: the watch must still say "Sending..."
            if cmd:
                m, _ = await link.send({"t": "state", "eid": "light.kitchen", "on": False}, mtu - 4)
                check((await link.ack(m["id"]) or {}).get("ok") is True, "new state acked")
            shot("cmd-done")

            step("serial `t` with no ack → watch retries 3 times with the same id, then shows Not sent")
            await asyncio.sleep(0.4)  # the watch sends at most one cmd per 300 ms
            ser.write(b"t\n")
            seen = []
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                c = await link.recv(lambda x: x.get("t") == "cmd", deadline - time.monotonic())
                if c is None:
                    break
                seen.append(c["id"])
            check(len(seen) == 4 and len(set(seen)) == 1, f"4 attempts with one id: {seen}")
            await asyncio.sleep(2.5)
            shot("cmd-not-sent")

            step("lights, switches and locks: swipe selects, a locked lock needs a second press")
            m, text = await link.send({"t": "entities", "items": [
                {"eid": "light.kitchen", "name": "Kitchen", "kind": "light", "dim": True},
                {"eid": "lock.front_door", "name": "Front Door", "kind": "lock", "dim": False},
                {"eid": "switch.coffee", "name": "Coffee Maker", "kind": "switch", "dim": False}]}, mtu - 4)
            check((await link.ack(m["id"]) or {}).get("ok") is True, "entities with a lock and a switch acked")
            for st in ({"eid": "light.kitchen", "on": True, "bri": 40},
                       {"eid": "lock.front_door", "on": True, "st": "locked"},
                       {"eid": "switch.coffee", "on": False}):
                m, _ = await link.send({"t": "state", **st}, mtu - 4)
                check((await link.ack(m["id"]) or {}).get("ok") is True, f"state {st['eid']} acked")

            async def press():
                ser.write(b"b\n")
                await asyncio.sleep(0.7)  # past the double-press window

            async def answer(cmd, ok=True, err=None):
                ack = {"t": "ack", "ack": cmd["id"], "ok": ok}
                if err:
                    ack["err"] = err
                await link.send(ack, mtu - 4)

            ser.write(b"u\n")
            check(await ser.expect("EV swipe up: item 2 of 3 lock.front_door"), "swipe up selects the lock")
            shot("lock-locked")

            await press()
            check(await ser.expect("EV lock.front_door is locked: press again to unlock"), "first press asks to confirm")
            check(await link.recv(lambda x: x.get("t") == "cmd", 1) is None, "nothing sent on the first press")
            shot("lock-press-again")
            await press()
            cmd = await link.recv(lambda x: x.get("t") == "cmd", 3)
            check(cmd is not None and cmd.get("eid") == "lock.front_door" and cmd.get("op") == "set"
                  and cmd.get("on") is False, "second press sends cmd set on:false (unlock) for lock.front_door")
            if cmd:
                await answer(cmd)
                m, _ = await link.send({"t": "state", "eid": "lock.front_door", "on": False, "st": "unlocked"}, mtu - 4)
                await link.ack(m["id"])
            shot("lock-unlocked")

            await press()  # unlocked: one press locks
            cmd = await link.recv(lambda x: x.get("t") == "cmd", 3)
            check(cmd is not None and cmd.get("eid") == "lock.front_door" and cmd.get("op") == "set"
                  and cmd.get("on") is True, "one press sends set on:true (lock) for an unlocked lock")
            if cmd:
                await answer(cmd)
                m, _ = await link.send({"t": "state", "eid": "lock.front_door", "on": True, "st": "locked"}, mtu - 4)
                await link.ack(m["id"])

            await press()
            check(await ser.expect("EV lock.front_door is locked: press again to unlock"), "asks again")
            check(await ser.expect("EV unlock not confirmed", 7), "the confirmation times out after 5 s")
            check(await link.recv(lambda x: x.get("t") == "cmd", 0.5) is None, "nothing sent after the timeout")

            await press()
            await press()
            cmd = await link.recv(lambda x: x.get("t") == "cmd", 3)
            check(cmd is not None, "confirmed unlock sent")
            if cmd:
                await answer(cmd, ok=False, err="not_allowed")
            await asyncio.sleep(0.5)
            shot("lock-unlock-off")  # the phone has unlocking turned off

            ser.write(b"u\n")
            check(await ser.expect("EV swipe up: item 3 of 3 switch.coffee"), "swipe up selects the switch")
            await press()
            cmd = await link.recv(lambda x: x.get("t") == "cmd", 3)
            check(cmd is not None and cmd.get("eid") == "switch.coffee", "one press toggles the switch")
            if cmd:
                await answer(cmd)
                m, _ = await link.send({"t": "state", "eid": "switch.coffee", "on": True}, mtu - 4)
                await link.ack(m["id"])
            shot("switch-on")

            step("touch: swipe up/down moves between items, tap the item toggles it, swipe sideways for the clock")
            ser.write(b"i\n")
            check(await ser.expect("touch=1"), "touch panel found at boot")
            ser.write(b"u\n")  # from item 3: wraps to item 1
            check(await ser.expect("EV swipe up: item 1 of 3 light.kitchen"), "swipe up goes to the next item, wrapping")
            ser.write(b"v\n")
            check(await ser.expect("EV swipe down: item 3 of 3 switch.coffee"), "swipe down goes back, wrapping")
            ser.write(b"v\n")
            check(await ser.expect("EV swipe down: item 2 of 3 lock.front_door"), "swipe down again selects the lock")
            shot("touch-lock-selected")
            ser.write(b"p\n")
            check(await ser.expect("EV lock.front_door is locked: press again to unlock"), "tap on a locked lock asks first")
            await asyncio.sleep(0.4)
            ser.write(b"p\n")
            cmd = await link.recv(lambda x: x.get("t") == "cmd", 3)
            check(cmd is not None and cmd.get("eid") == "lock.front_door", "second tap sends the unlock")
            if cmd:
                await answer(cmd)
                m, _ = await link.send({"t": "state", "eid": "lock.front_door", "on": False, "st": "unlocked"}, mtu - 4)
                await link.ack(m["id"])
            shot("touch-unlocked")
            ser.write(b"w\n")
            check(await ser.expect("EV swipe left: clock screen"), "swipe sideways shows the clock")
            shot("touch-clock")

            step("weather: tap it on the clock for 7 days, tap a day for its hours")
            m, _ = await link.send({"t": "weather", "cond": "Partly cloudy", "temp": 21, "unit": "C", "days": [
                {"d": "Today", "cond": "Rain", "hi": 24, "lo": 15, "pop": 80},
                {"d": "Wed", "cond": "Sunny", "hi": 20, "lo": 12}]}, mtu - 4)
            check((await link.ack(m["id"]) or {}).get("ok") is True, "weather with rain chance acked")
            m, _ = await link.send({"t": "hourly", "day": 0, "hours": [
                {"h": 14, "cond": "Rain", "temp": 20, "pop": 70}, {"h": 15, "cond": "Cloudy", "temp": 19}]}, mtu - 4)
            check((await link.ack(m["id"]) or {}).get("ok") is True, "hourly for today acked")
            check(await ser.expect("EV hourly: day 0, 2 hours"), "watch stored 2 hours for today")
            m, _ = await link.send({"t": "hourly", "day": 7, "hours": []}, mtu - 4)
            a = await link.ack(m["id"]) or {}
            check(a.get("ok") is False and a.get("err") == "bad_field", "hourly for day 7 is bad_field")
            ser.write(b"T 120 160\n")
            check(await ser.expect("EV tap on the weather: weather screen"), "a tap on the weather opens it")
            shot("weather")
            ser.write(b"T 120 70\n")
            check(await ser.expect("EV forecast day: hours screen"), "a tap on Today opens its hours")
            shot("weather-hours")
            ser.write(b"T 120 20\n")
            check(await ser.expect("EV back: weather screen"), "back from the hours")
            ser.write(b"d\n")
            check(await ser.expect("EV double press: clock screen"), "double press goes to the clock")

            step("long press locks: screen off, presses and touch ignored; long press again unlocks")
            ser.write(b"n\n")
            check(await ser.expect("EV long press (serial): locked, screen off"), "long press locks")
            ser.write(b"b\n")
            check(await ser.expect("EV press (serial) ignored: locked"), "a press does nothing while locked")
            check(await link.recv(lambda x: x.get("t") == "cmd", 1) is None, "nothing sent while locked")
            m, _ = await link.send({"t": "settings", "wake_s": 2, "lock_s": 0}, mtu - 4)
            check((await link.ack(m["id"]) or {}).get("ok") is True, "settings wake_s 2 acked")
            ser.write(b"d\n")
            check(await ser.expect("EV double press (serial) while locked: screen on for 2 s"), "double press shows the screen")
            shot("locked-peek")
            check(await ser.expect("EV peek over: screen off", 4), "the screen goes off again after 2 s")
            ser.write(b"n\n")
            check(await ser.expect("EV long press (serial): unlocked, screen on"), "long press unlocks")
            shot("unlocked")

    if ser:
        step("disconnect")
        check(await ser.expect("EV disconnected, advertising again", 10), "watch saw the disconnect and advertises again")
        shot("disconnected")

    print(f"\n{'ALL PASSED' if not failures else f'{len(failures)} FAILED'}")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
