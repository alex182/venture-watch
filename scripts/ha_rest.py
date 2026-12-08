#!/usr/bin/env python3
"""Tiny Home Assistant REST client for scripts (T16).

The token is read from ha-dev/.token. It is never printed and never put on a command line.
  ha_rest.py GET  /api/states/light.kitchen
  ha_rest.py POST /api/services/light/toggle '{"entity_id": "light.kitchen"}'
Prints the JSON response. Exits 1 on an HTTP or connection error.
"""
import json, os, sys, urllib.error, urllib.request

HA = os.environ.get("HA_URL", "http://homeassistant:8123").rstrip("/")
TOKEN_FILE = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "ha-dev", ".token")

def main():
    method, path = sys.argv[1], sys.argv[2]
    body = sys.argv[3].encode() if len(sys.argv) > 3 else None
    token = open(TOKEN_FILE).read().strip()
    req = urllib.request.Request(HA + path, data=body, method=method,
                                 headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            print(json.dumps(json.loads(r.read() or b"null")))
    except (urllib.error.URLError, OSError, ValueError) as e:
        print(f"ha_rest: {method} {path} failed: {e.__class__.__name__}", file=sys.stderr)
        sys.exit(1)

if __name__ == "__main__":
    main()
