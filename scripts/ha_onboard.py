#!/usr/bin/env python3
"""Onboard the dev Home Assistant and create a long-lived access token.

Runs inside the dev container (see scripts/ha-create-token.sh). Idempotent:
  - onboarding not done  -> create the dev user with a random password,
                            finish all onboarding steps
  - onboarding done      -> log in with ha-dev/.credentials
  - ha-dev/.token valid  -> nothing to do
Writes ha-dev/.credentials and ha-dev/.token (both git-ignored, mode 0600).
API shapes checked against HA 2026.12.1 source (components/onboarding/views.py,
components/auth/__init__.py).
"""
import asyncio, json, os, secrets, sys, time, urllib.error, urllib.parse, urllib.request
import websockets

HA = os.environ.get("HA_URL", "http://homeassistant:8123").rstrip("/")
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CRED_FILE = os.path.join(ROOT, "ha-dev", ".credentials")
TOKEN_FILE = os.path.join(ROOT, "ha-dev", ".token")
CLIENT_ID = HA + "/"
USERNAME = "dev"


def http(method, path, body=None, token=None, form=False):
    data, headers = None, {}
    if body is not None:
        if form:
            data = urllib.parse.urlencode(body).encode()
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        else:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(HA + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            raw = r.read()
            return r.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, raw.decode(errors="replace")


def write_secret(path, text):
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        f.write(text)


def wait_for_ha(timeout=180):
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            status, _ = http("GET", "/api/onboarding")
            if status == 200:
                return
        except OSError:
            pass
        time.sleep(2)
    sys.exit(f"Home Assistant did not answer at {HA} within {timeout}s")


def exchange_code(code):
    status, body = http("POST", "/auth/token",
                        {"grant_type": "authorization_code", "code": code, "client_id": CLIENT_ID}, form=True)
    if status != 200:
        sys.exit(f"token exchange failed: HTTP {status}")
    return body["access_token"]


def onboard():
    password = secrets.token_urlsafe(18)
    status, body = http("POST", "/api/onboarding/users", {
        "client_id": CLIENT_ID, "name": "Venture Dev", "username": USERNAME,
        "password": password, "language": "en"})
    if status != 200:
        sys.exit(f"creating onboarding user failed: HTTP {status} {body}")
    write_secret(CRED_FILE, f"username={USERNAME}\npassword={password}\n")
    access = exchange_code(body["auth_code"])
    for step, payload in (("core_config", None), ("analytics", None),
                          ("integration", {"client_id": CLIENT_ID, "redirect_uri": CLIENT_ID + "?auth_callback=1"})):
        status, body = http("POST", f"/api/onboarding/{step}", payload if payload is not None else {}, token=access)
        if status != 200:
            sys.exit(f"onboarding step {step} failed: HTTP {status} {body}")
    print("onboarding: done (user 'dev', password in ha-dev/.credentials)")
    return access


def login():
    if not os.path.exists(CRED_FILE):
        sys.exit("HA is already onboarded but ha-dev/.credentials is missing.\n"
                 "Create a token in the UI (Profile > Security > Long-lived access tokens) and save it to ha-dev/.token,\n"
                 "or reset the dev instance: docker compose down; git clean -fdX ha-dev/config; docker compose up -d homeassistant")
    creds = dict(line.split("=", 1) for line in open(CRED_FILE).read().split())
    status, flow = http("POST", "/auth/login_flow", {
        "client_id": CLIENT_ID, "handler": ["homeassistant", None], "redirect_uri": CLIENT_ID + "?auth_callback=1"})
    if status != 200:
        sys.exit(f"login flow failed: HTTP {status}")
    status, res = http("POST", f"/auth/login_flow/{flow['flow_id']}", {
        "client_id": CLIENT_ID, "username": creds["username"], "password": creds["password"]})
    if status != 200 or res.get("type") != "create_entry":
        sys.exit(f"login failed: HTTP {status} {res.get('errors') if isinstance(res, dict) else ''}")
    return exchange_code(res["result"])


async def create_long_lived(access):
    async with websockets.connect(HA.replace("http", "ws", 1) + "/api/websocket") as ws:
        assert json.loads(await ws.recv())["type"] == "auth_required"
        await ws.send(json.dumps({"type": "auth", "access_token": access}))
        msg = json.loads(await ws.recv())
        if msg["type"] != "auth_ok":
            sys.exit(f"websocket auth failed: {msg['type']}")
        await ws.send(json.dumps({"id": 1, "type": "auth/long_lived_access_token",
                                  "client_name": f"venture-watch-dev {time.strftime('%Y-%m-%d %H:%M:%S')}",
                                  "lifespan": 3650}))
        msg = json.loads(await ws.recv())
        if not msg.get("success"):
            sys.exit(f"creating long-lived token failed: {msg.get('error')}")
        return msg["result"]


def main():
    wait_for_ha()
    if os.path.exists(TOKEN_FILE):
        status, _ = http("GET", "/api/", token=open(TOKEN_FILE).read().strip())
        if status == 200:
            print("ha-dev/.token already exists and works; nothing to do")
            return
        print(f"ha-dev/.token exists but HA answered HTTP {status}; creating a new one")
    _, steps = http("GET", "/api/onboarding")
    user_done = any(s["step"] == "user" and s["done"] for s in steps)
    access = login() if user_done else onboard()
    write_secret(TOKEN_FILE, asyncio.run(create_long_lived(access)) + "\n")
    print("wrote ha-dev/.token")


if __name__ == "__main__":
    main()
