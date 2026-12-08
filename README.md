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
