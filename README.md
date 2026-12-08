# Venture Watch Companion

An Android app that connects Home Assistant to a LilyGO T-Watch 2020 V3 over Bluetooth Low Energy. It forwards notifications from Home Assistant to the watch, and lets you control lights from the watch.

All building and testing happens in Docker. See [docker/README.md](docker/README.md) to get started:

```bash
scripts/host-check.sh
cd docker && docker compose build dev && docker compose up -d dev
```

| Folder | Contents |
|---|---|
| `docker/` | dev container and compose file |
| `scripts/` | host check, emulator and helper scripts |
| `ha-dev/` | config for the throwaway Home Assistant dev instance |
| `android/` | the Android app (from T4) |
| `watch-fw/` | minimal watch firmware stub (T15) |
| `docs/` | protocol and setup docs |

## Emulator

```bash
scripts/emu-create.sh && scripts/emu-start.sh   # headless; boots in about 30 s
scripts/emu-screenshot.sh > shot.png
scripts/app-install.sh                          # build and install the debug APK
scripts/emu-stop.sh
```

Each of these works from the host or inside `dev`; from the host it re-runs itself in the container.

**Home Assistant URL from the emulator: `http://homeassistant:8123`.** The emulator uses the dev container's DNS, so the compose service name resolves to HA's container directly. (Tested with a raw HTTP request; the image has no `curl`.) `http://10.0.2.2:8123` does **not** work: in the emulator, `10.0.2.2` is the dev container's loopback, and nothing listens there. You don't need `adb reverse` or socat.

The emulator has virtual Bluetooth (netsim). See [docs/emulator-bluetooth.md](docs/emulator-bluetooth.md) for what it can and can't do.
