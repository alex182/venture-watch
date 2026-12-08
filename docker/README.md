# Dev container

One container (`dev`) builds the Android app and runs a headless Android emulator. A second, short-lived container (`fw`) talks to the watch over USB. Home Assistant runs next to them (`homeassistant`, set up in T2).

The host must be Linux with KVM. Nothing is built or run directly on the host.

## What's in the image

Versions were checked on 2026-12-08 against Google's SDK index and services.gradle.org.

| Item | Version | Why |
|---|---|---|
| Base | Ubuntu 24.04 | Current LTS with mature packages for the emulator's libraries |
| JDK | OpenJDK 21 | AGP 9.x needs JDK 17 or later, and the AGP 9.3 notes report a lint crash on JDK 17 |
| cmdline-tools | 24.0 (build 17093898, SHA-1 checked) | latest stable |
| platform-tools / emulator | latest stable at build time | |
| Platform / build-tools | `android-37.2` / `37.0.0` | latest stable minor API; Compose 1.13 needs 37.1 or later to compile; 38 is still beta |
| System image | `system-images;android-37.0;google_apis;x86_64` | for T3 |
| Gradle | 9.9.3 (SHA-256 checked) | only for generating the project's wrapper in T4; builds use `./gradlew` |
| PlatformIO, esptool | latest from PyPI, in `/opt/pio` | watch firmware (T15) |
| Extras | git, curl, jq, unzip, socat, python3 + `websockets` | `websocat` isn't packaged for Ubuntu, so use Python `websockets` to test the HA WebSocket |

To change a version, edit the `ARG`s at the top of `Dockerfile`.

`sdkmanager` (cmdline-tools 24) still works but prints a warning that it's deprecated in favor of `android sdk` from the new Android CLI. The scripts use `sdkmanager` for now; switch if it's removed.

## First run

```bash
scripts/host-check.sh          # checks KVM, Docker, disk; writes docker/.env
cd docker
docker compose build dev       # first build downloads several GB
docker compose up -d dev       # also starts homeassistant
docker compose exec dev bash   # shell in /workspace (the repo)
```

`docker/.env` holds host-specific ids: your uid/gid, the `kvm` and `dialout` group ids, and the watch's serial path. It's git-ignored. `host-check.sh` writes it once and never overwrites it.

## How the container gets KVM

`/dev/kvm` is passed in as a device, and the container user is added to the host's `kvm` group id (`group_add: KVM_GID`). The container is **not** privileged.

Check it:

```bash
docker compose exec dev emulator -accel-check
```

## The watch (USB serial)

The watch's USB port is only given to the `fw` service, which belongs to the `watch` profile. That way `dev` starts even when the watch is unplugged. `fw` is created fresh on every `run`, so it finds the watch again after a replug without any restart.

```bash
docker compose --profile watch run --rm fw esptool --port /dev/watch chip-id   # reboots the watch once
docker compose --profile watch run --rm fw                                     # shell with /dev/watch
```

esptool prints `Failed to get VID/PID ... Using standard reset sequence`. That's harmless: the container doesn't see USB details in `/sys`, and the standard reset works on this watch.

The watch appears through its stable path `/dev/serial/by-id/usb-1a86_USB_Single_Serial_5B32044323-if00` (`WATCH_SERIAL` in `.env`). Your host user doesn't need to be in `dialout`; the container adds that group instead.

**Back up the watch's flash before flashing anything** (T15).

## Viewing the emulator screen

Run `scripts/emu-screenshot.sh > shot.png` from the host. There's no live view (VNC/scrcpy) yet; add one if screenshots stop being enough.

## Rebuilding the image

After `docker compose build dev`, the next `docker compose up` (which every script runs) **replaces** the `dev` container. That stops a running emulator; run `scripts/emu-start.sh` again. The AVD, Gradle and PlatformIO caches are volumes, so they survive.

## Caches

The named volumes `gradle-cache`, `platformio-cache` and `android-avd` survive `docker compose down`. To wipe them, run `docker compose down -v`.
