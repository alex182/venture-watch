"""Simulated Venture Watch: a BLE peripheral on the Android emulator's virtual radio.

It implements docs/protocol.md (v1) from the spec, independently of the Kotlin code, and
joins netsim's HCI socket with Bumble, so the app's real BleWatchTransport can scan,
connect and exchange messages inside the dev container.

    scripts/watch-sim.sh [--name NAME] [--encrypt] [--cmd-after-hello EID]

Type commands on stdin while it runs:
    toggle <eid>          send cmd toggle
    bri <eid> <0-100>     send cmd set bri
    off <eid>             send cmd set on:false
    show                  print what the watch holds
    quit
Every received or sent message is also written as one JSON line to --log (if given).
"""

import argparse
import asyncio
import json
import sys
import time

from bumble.core import AdvertisingData, UUID
from bumble.device import Device
from bumble.gatt import Characteristic, CharacteristicValue, Service
from bumble.hci import Address
from bumble.pairing import PairingConfig, PairingDelegate
from bumble.transport import open_transport

SERVICE = "a21117bd-efce-4b9b-a732-12914049b42f"
RX = "a21117be-efce-4b9b-a732-12914049b42f"
TX = "a21117bf-efce-4b9b-a732-12914049b42f"
INFO = "a21117c0-efce-4b9b-a732-12914049b42f"
PREFERRED_MTU = 247
FIRST, LAST, SEQ = 0x80, 0x40, 0x3F
MAX_MESSAGE = 4096
ACK_TIMEOUT, RETRIES = 2.0, 3


class Reassembler:
    """docs/protocol.md §3: one buffer per direction, reject anything out of order."""

    def __init__(self):
        self.buf = None
        self.expected = 0

    def accept(self, frame: bytes):
        if not frame:
            return self._reject("empty")
        header, payload = frame[0], frame[1:]
        seq = header & SEQ
        if header & FIRST:
            if seq != 0:
                return self._reject("first frame seq != 0")
            self.buf = bytearray()
        elif self.buf is None:
            return self._reject("no first frame")
        elif seq != self.expected:
            return self._reject(f"seq {seq}, expected {self.expected}")
        if len(self.buf) + len(payload) > MAX_MESSAGE:
            return self._reject("too large")
        self.buf += payload
        self.expected = (seq + 1) & SEQ
        if header & LAST:
            done, self.buf = bytes(self.buf), None
            return done
        return None

    def _reject(self, why):
        print(f"[frame] rejected: {why}", flush=True)
        self.buf = None
        return None


def frames(message: bytes, mtu: int):
    size = mtu - 4
    chunks = [message[i:i + size] for i in range(0, len(message), size)]
    for i, chunk in enumerate(chunks):
        header = i & SEQ
        if i == 0:
            header |= FIRST
        if i == len(chunks) - 1:
            header |= LAST
        yield bytes([header]) + chunk


class Watch:
    def __init__(self, args):
        self.args = args
        self.device = None
        self.tx = None
        self.connection = None
        self.reassembler = Reassembler()
        self.next_id = 0
        self.seen = {}  # id -> ack sent (dedup, last 16)
        self.waiting = {}  # our id -> Future[ack]
        self.got_phone_hello = False
        self.notifications = []
        self.entities = []
        self.states = {}
        self.time = None
        self.log = open(args.log, "a") if args.log else None
        self.send_lock = asyncio.Lock()

    # --- output -------------------------------------------------------------
    def record(self, direction, msg):
        line = json.dumps({"dir": direction, "at": round(time.time(), 3), "msg": msg})
        print(line, flush=True)
        if self.log:
            self.log.write(line + "\n")
            self.log.flush()

    def mtu(self):
        return self.connection.att_mtu if self.connection else 23

    def new_id(self):
        i = self.next_id
        self.next_id = (self.next_id + 1) & 0xFFFF
        return i

    async def write_message(self, msg):
        data = json.dumps(msg, separators=(",", ":"), ensure_ascii=False).encode()
        async with self.send_lock:
            for f in frames(data, self.mtu()):
                await self.device.notify_subscribers(self.tx, f)
        self.record("out", msg)

    async def send(self, msg):
        """Send with ack, timeout and retries (docs/protocol.md §5)."""
        msg = dict(msg, id=self.new_id())
        fut = asyncio.get_running_loop().create_future()
        self.waiting[msg["id"]] = fut
        try:
            for attempt in range(1 + RETRIES):
                await self.write_message(msg)
                try:
                    ack = await asyncio.wait_for(asyncio.shield(fut), ACK_TIMEOUT)
                    return ack
                except asyncio.TimeoutError:
                    print(f"[ack] no ack for {msg['id']} (attempt {attempt + 1})", flush=True)
            return None
        finally:
            self.waiting.pop(msg["id"], None)

    async def ack(self, to_id, ok=True, err=None):
        a = {"t": "ack", "id": self.new_id(), "ack": to_id, "ok": ok}
        if err:
            a["err"] = err
        self.seen[to_id] = a
        while len(self.seen) > 16:
            self.seen.pop(next(iter(self.seen)))
        await self.write_message(a)

    # --- input ----------------------------------------------------------------
    def on_rx_write(self, connection, value):
        asyncio.get_running_loop().create_task(self.on_frame(bytes(value)))

    async def on_frame(self, frame):
        message = self.reassembler.accept(frame)
        if message is None:
            return
        try:
            msg = json.loads(message.decode("utf-8"))
            if not isinstance(msg, dict):
                raise ValueError("not an object")
        except Exception:
            print(f"[json] bad message: {message[:60]!r}", flush=True)
            return
        self.record("in", msg)
        t, mid = msg.get("t"), msg.get("id")
        if t == "ack":
            fut = self.waiting.get(msg.get("ack"))
            if fut and not fut.done():
                fut.set_result(msg)
            return
        if t == "ping":
            await self.write_message({"t": "pong", "id": mid})
            return
        if t == "pong":
            return
        if not isinstance(mid, int):
            return
        if mid in self.seen:  # duplicate: same answer, not applied again
            await self.write_message(dict(self.seen[mid], id=self.new_id()))
            return
        handler = getattr(self, f"on_{t}", None)
        if handler is None:
            await self.ack(mid, False, "unknown_type")
            return
        await handler(msg)

    async def on_hello(self, msg):
        await self.ack(msg["id"])
        self.got_phone_hello = True
        asyncio.get_running_loop().create_task(
            self.send({"t": "hello", "v": 1, "name": self.args.name, "caps": ["notify", "lights", "vibrate"]})
        )
        if self.args.cmd_after_hello:
            asyncio.get_running_loop().create_task(self.delayed_cmd(self.args.cmd_after_hello))

    async def delayed_cmd(self, eid):
        await asyncio.sleep(3)
        await self.command({"eid": eid, "op": "toggle"})

    async def on_notify(self, msg):
        tag = msg.get("tag")
        self.notifications = [msg] + [n for n in self.notifications if tag is None or n.get("tag") != tag]
        self.notifications = self.notifications[:5]
        if msg.get("prio", 1) >= 1:
            print(f"*** BZZT ({'urgent' if msg['prio'] >= 2 else 'normal'}) {msg['title']}: {msg['body']}", flush=True)
        await self.ack(msg["id"])

    async def on_notify_clear(self, msg):
        self.notifications = [n for n in self.notifications if n.get("tag") != msg.get("tag")]
        await self.ack(msg["id"])

    async def on_entities(self, msg):
        self.entities = [e for e in msg.get("items", []) if e.get("kind") == "light"]
        ids = {e["eid"] for e in self.entities}
        self.states = {k: v for k, v in self.states.items() if k in ids}
        await self.ack(msg["id"])

    async def on_state(self, msg):
        if any(e["eid"] == msg.get("eid") for e in self.entities):
            self.states[msg["eid"]] = msg
        await self.ack(msg["id"])

    async def on_time(self, msg):
        self.time = msg
        await self.ack(msg["id"])

    async def command(self, body):
        if not self.got_phone_hello:
            print("[cmd] not linked yet", flush=True)
            return
        ack = await self.send(dict({"t": "cmd"}, **body))
        print(f"[cmd] result: {ack}", flush=True)

    # --- BLE --------------------------------------------------------------------
    def info(self, connection):
        return json.dumps({"v": 1, "fw": "sim-0.1.0", "bat": self.args.battery}, separators=(",", ":")).encode()

    async def run(self):
        hci = self.args.hci or f"tcp-client:127.0.0.1:{netsim_hci_port()}"
        async with await open_transport(hci) as (source, sink):
            self.device = Device.with_hci(self.args.name, Address(self.args.address), source, sink)
            self.device.gatt_server.max_mtu = PREFERRED_MTU
            enc = self.args.encrypt
            perm_w = Characteristic.WRITE_REQUIRES_ENCRYPTION if enc else Characteristic.WRITEABLE
            perm_r = Characteristic.READ_REQUIRES_ENCRYPTION if enc else Characteristic.READABLE
            rx = Characteristic(
                RX,
                Characteristic.Properties.WRITE | Characteristic.Properties.WRITE_WITHOUT_RESPONSE,
                perm_w,
                CharacteristicValue(write=self.on_rx_write),
            )
            self.tx = Characteristic(TX, Characteristic.Properties.NOTIFY, perm_r, b"")
            info = Characteristic(INFO, Characteristic.Properties.READ, perm_r, CharacteristicValue(read=self.info))
            self.device.add_service(Service(SERVICE, [rx, self.tx, info]))
            if enc:
                self.device.pairing_config_factory = lambda conn: PairingConfig(
                    sc=True, mitm=False, bonding=True,
                    delegate=PairingDelegate(io_capability=PairingDelegate.IoCapability.NO_OUTPUT_NO_INPUT),
                )
            self.device.advertising_data = bytes(AdvertisingData([
                (AdvertisingData.FLAGS, bytes([AdvertisingData.LE_GENERAL_DISCOVERABLE_MODE_FLAG | AdvertisingData.BR_EDR_NOT_SUPPORTED_FLAG])),
                (AdvertisingData.COMPLETE_LIST_OF_128_BIT_SERVICE_CLASS_UUIDS, UUID(SERVICE).to_bytes()),
            ]))
            self.device.scan_response_data = bytes(AdvertisingData([
                (AdvertisingData.COMPLETE_LOCAL_NAME, self.args.name.encode()),
            ]))
            self.device.on("connection", self.on_connection)
            await self.device.power_on()
            await self.device.start_advertising(auto_restart=True)
            print(f"[ble] advertising as '{self.args.name}' ({self.args.address}), encryption {'required' if enc else 'off'}", flush=True)
            await self.stdin_loop()

    def on_connection(self, connection):
        print(f"[ble] connected: {connection.peer_address}", flush=True)
        self.connection = connection
        self.reassembler = Reassembler()
        self.seen.clear()
        self.got_phone_hello = False
        connection.on("disconnection", lambda reason: self.on_disconnection(reason))
        connection.on("connection_att_mtu_update", lambda: print(f"[ble] MTU {connection.att_mtu}", flush=True))
        connection.on("connection_encryption_change", lambda: print("[ble] link encrypted", flush=True))

    def on_disconnection(self, reason):
        print(f"[ble] disconnected (reason {reason})", flush=True)
        self.connection = None
        self.got_phone_hello = False

    async def stdin_loop(self):
        loop = asyncio.get_running_loop()
        while True:
            line = await loop.run_in_executor(None, sys.stdin.readline)
            if not line:  # stdin closed: keep running (scripts use --duration)
                await asyncio.sleep(self.args.duration or 10 ** 9)
                return
            parts = line.split()
            if not parts:
                continue
            match parts:
                case ["quit"]:
                    return
                case ["toggle", eid]:
                    await self.command({"eid": eid, "op": "toggle"})
                case ["bri", eid, value]:
                    await self.command({"eid": eid, "op": "set", "bri": int(value)})
                case ["off", eid]:
                    await self.command({"eid": eid, "op": "set", "on": False})
                case ["show"]:
                    print(json.dumps({"time": self.time, "entities": self.entities, "states": self.states,
                                      "notifications": self.notifications}, indent=1), flush=True)
                case _:
                    print("commands: toggle EID | bri EID N | off EID | show | quit", flush=True)


def netsim_hci_port():
    with open("/tmp/netsim.ini") as f:
        for line in f:
            if line.startswith("hci.port="):
                return int(line.split("=", 1)[1])
    raise SystemExit("netsim is not running (start the emulator: scripts/emu-start.sh)")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--name", default="Venture Watch SIM")
    p.add_argument("--address", default="F0:F1:F2:F3:F4:F5")
    p.add_argument("--battery", type=int, default=73)
    p.add_argument("--encrypt", action="store_true", help="require an encrypted (bonded) link")
    p.add_argument("--cmd-after-hello", metavar="EID", help="toggle EID 3 s after the phone says hello")
    p.add_argument("--log", help="append every message as a JSON line to this file")
    p.add_argument("--duration", type=float, help="when stdin is closed, run this many seconds")
    p.add_argument("--hci", help="Bumble transport (default: netsim's HCI port)")
    asyncio.run(Watch(p.parse_args()).run())


if __name__ == "__main__":
    main()
