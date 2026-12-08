#!/usr/bin/env python3
"""T2 acceptance: check the dev Home Assistant end to end.

Runs inside the dev container:  python3 /workspace/scripts/ha_smoke_test.py
  1. REST lists >= 3 lights, >= 1 dimmable
  2. script.notify_watch (REST) -> venture_watch_notify arrives over WebSocket
  3. pressing input_button.test_watch_notify -> automation -> event arrives
  4. light.turn_on brightness_pct=50 -> state_changed shows brightness 128 (rounded 0-255)
  5. light.toggle on the on/off light -> state_changed shows the flip
Exits non-zero on the first failure.
"""
import asyncio, json, os, sys, time, urllib.request
import websockets

HA = os.environ.get("HA_URL", "http://homeassistant:8123").rstrip("/")
TOKEN = open(os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "ha-dev", ".token")).read().strip()


def rest(method, path, body=None):
    req = urllib.request.Request(HA + path, method=method,
                                 data=json.dumps(body).encode() if body is not None else None,
                                 headers={"Authorization": f"Bearer {TOKEN}", "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=15) as r:
        return json.loads(r.read() or b"null")


def check(ok, label):
    print(("PASS " if ok else "FAIL ") + label, flush=True)
    if not ok:
        sys.exit(1)


async def wait_for(queue, pred, timeout=5.0):
    end = time.monotonic() + timeout
    while (left := end - time.monotonic()) > 0:
        try:
            ev = await asyncio.wait_for(queue.get(), left)
        except asyncio.TimeoutError:
            break
        if pred(ev):
            return ev
    return None


async def main():
    lights = [s for s in rest("GET", "/api/states") if s["entity_id"].startswith("light.")]
    dimmable = [l for l in lights if "brightness" in (l["attributes"].get("supported_color_modes") or [])]
    onoff = [l for l in lights if l not in dimmable]
    check(len(lights) >= 3 and dimmable, f"REST lists {len(lights)} lights, {len(dimmable)} dimmable: "
          + ", ".join(l["entity_id"] for l in lights))

    async with websockets.connect(HA.replace("http", "ws", 1) + "/api/websocket") as ws:
        await ws.recv()
        await ws.send(json.dumps({"type": "auth", "access_token": TOKEN}))
        check(json.loads(await ws.recv())["type"] == "auth_ok", "WebSocket auth_ok")
        for i, et in ((1, "venture_watch_notify"), (2, "state_changed")):
            await ws.send(json.dumps({"id": i, "type": "subscribe_events", "event_type": et}))
            check(json.loads(await ws.recv()).get("success"), f"subscribe_events {et}")

        notify_q, state_q = asyncio.Queue(), asyncio.Queue()

        async def pump():
            async for raw in ws:
                m = json.loads(raw)
                if m.get("type") == "event":
                    (notify_q if m["id"] == 1 else state_q).put_nowait(m["event"])
        pump_task = asyncio.create_task(pump())

        t0 = time.monotonic()
        rest("POST", "/api/services/script/notify_watch",
             {"title": "Smoke test", "message": "Hello from REST", "priority": "high", "tag": "smoke"})
        ev = await wait_for(notify_q, lambda e: e["data"].get("title") == "Smoke test")
        check(ev is not None and ev["data"] == {"title": "Smoke test", "message": "Hello from REST",
                                                 "priority": "high", "tag": "smoke"},
              f"script.notify_watch -> venture_watch_notify in {time.monotonic() - t0:.2f}s: {ev and ev['data']}")

        t0 = time.monotonic()
        rest("POST", "/api/services/input_button/press", {"entity_id": "input_button.test_watch_notify"})
        ev = await wait_for(notify_q, lambda e: e["data"].get("tag") == "test")
        check(ev is not None, f"input_button press -> automation -> event in {time.monotonic() - t0:.2f}s: {ev and ev['data']}")

        eid = dimmable[0]["entity_id"]
        rest("POST", "/api/services/light/turn_on", {"entity_id": eid, "brightness_pct": 50})
        ev = await wait_for(state_q, lambda e: e["data"]["entity_id"] == eid
                            and e["data"]["new_state"]["attributes"].get("brightness") in (127, 128))
        check(ev is not None, f"{eid} brightness_pct=50 -> state_changed brightness="
              f"{ev and ev['data']['new_state']['attributes'].get('brightness')}")

        if onoff:
            eid = onoff[0]["entity_id"]
            before = rest("GET", f"/api/states/{eid}")["state"]
            want = "off" if before == "on" else "on"
            rest("POST", "/api/services/light/toggle", {"entity_id": eid})
            ev = await wait_for(state_q, lambda e: e["data"]["entity_id"] == eid and e["data"]["new_state"]["state"] == want)
            check(ev is not None, f"{eid} toggle {before} -> {want} seen in state_changed")
            rest("POST", "/api/services/light/toggle", {"entity_id": eid})  # put it back

        pump_task.cancel()
    print("All T2 checks passed.")


asyncio.run(main())
