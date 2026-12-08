#!/usr/bin/env python3
"""Saves the watch's screen as a PNG, read over USB serial (T15 firmware 's').
Run from the host:  scripts/watch-screenshot.py OUT.png   (re-runs itself in the fw container)
The firmware draws into a buffer and pushes it to the panel, so this is the
exact image on the display (RGB332, scaled 2x)."""
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)

if not os.path.exists("/dev/watch") and not os.path.exists("/.dockerenv"):
    out = os.path.abspath(sys.argv[1] if len(sys.argv) > 1 else "watch.png")
    rel = os.path.relpath(out, REPO)
    if rel.startswith(".."):
        sys.exit("OUT must be inside the repo (the container only sees the repo)")
    sys.exit(subprocess.call(
        ["docker", "compose", "-f", f"{REPO}/docker/docker-compose.yml", "--profile", "watch", "run", "--rm", "-T",
         "fw", "/opt/pio/bin/python", "/workspace/scripts/watch-screenshot.py", f"/workspace/{rel}"]))

sys.path.insert(0, HERE)
import watch_serial  # noqa: E402

out = sys.argv[1] if len(sys.argv) > 1 else "watch.png"
with watch_serial.open_port() as s:
    print(watch_serial.screenshot(s, out))
