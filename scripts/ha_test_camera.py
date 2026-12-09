#!/usr/bin/env python3
"""Adds a test camera to the dev Home Assistant, for the watch's Cameras app.

It is a Local File camera showing ha-dev/config/cameras/test_camera.jpg (1280x720), as
`camera.test_camera`. Local File is set up in the UI only (a config entry in .storage),
so this runs its config flow over REST. Does nothing if the camera is already there.
The token is read from ha-dev/.token and never printed.
"""
import json, os, sys, urllib.error, urllib.request

HA = os.environ.get("HA_URL", "http://homeassistant:8123").rstrip("/")
TOKEN_FILE = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "ha-dev", ".token")
ENTITY = "camera.test_camera"


def call(method, path, body=None):
    token = open(TOKEN_FILE).read().strip()
    req = urllib.request.Request(HA + path, data=json.dumps(body).encode() if body is not None else None,
                                 method=method,
                                 headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            return r.status, json.loads(r.read() or b"null")
    except urllib.error.HTTPError as e:
        return e.code, None


def main():
    status, _ = call("GET", f"/api/states/{ENTITY}")
    if status == 200:
        print(f"{ENTITY} is already there")
        return
    status, flow = call("POST", "/api/config/config_entries/flow", {"handler": "local_file"})
    if status != 200 or not flow:
        sys.exit(f"could not start the Local File setup: HTTP {status}")
    status, result = call("POST", f"/api/config/config_entries/flow/{flow['flow_id']}",
                          {"file_path": "/config/cameras/test_camera.jpg"})
    if status != 200 or (result or {}).get("type") != "create_entry":
        sys.exit(f"Local File setup failed: HTTP {status} {result}")
    print(f"added {ENTITY}")


if __name__ == "__main__":
    main()
