# Dev Home Assistant

A throwaway Home Assistant (`ghcr.io/home-assistant/home-assistant:stable`, 2026.12.1 when this was written) for testing the app without real lights. Its config lives in `ha-dev/config/`.

## Start and get a token

```bash
cd docker && docker compose up -d homeassistant
scripts/ha-create-token.sh      # from the repo root
```

`ha-create-token.sh` runs `scripts/ha_onboard.py` inside the `dev` container. It finishes onboarding through HA's onboarding API, so there are no manual UI steps. It creates the admin user `dev` with a random password and writes:

- `ha-dev/.credentials`: the `dev` user's password, for logging in to the UI.
- `ha-dev/.token`: a long-lived access token (10 years) for the app and scripts.

Both files are git-ignored and readable only by you. The script is safe to re-run: it does nothing if the token still works.

| From | URL |
|---|---|
| Host browser | http://localhost:8123 |
| `dev` container | http://homeassistant:8123 |
| Emulator | see T3 / the main README |

### Making a token by hand

If the automation ever breaks, log in to the UI, open your profile, then **Security → Long-lived access tokens → Create token**, and save the token to `ha-dev/.token`.

## What's configured

- **Lights** (`template.yaml`): `light.living_room`, `light.kitchen` and `light.bedroom` are dimmable. `light.porch` is on/off only. Each is a template light backed by an `input_boolean` (power) and, for the dimmable ones, an `input_number` (brightness 0–255). That makes them deterministic. The helpers' `initial` values reset brightness on every restart.
- **`script.notify_watch`** (`scripts.yaml`): fires the event `venture_watch_notify` with the data `{title, message, priority, tag}`. `priority` is `low`, `normal` (the default) or `high`. `tag` is an empty string when not given.
- **Test button**: pressing `input_button.test_watch_notify` runs the automation in `automations.yaml`, which calls `script.notify_watch` with the tag `test`.
- **Integrations** are listed in `configuration.yaml` instead of using `default_config`. This keeps out cloud, discovery and Bluetooth, which aren't needed and slow down startup.

The REST endpoint `GET /api/` returns `{"message": "API running."}`. T5's "Test connection" relies on this.

## Check that it works

```bash
cd docker && docker compose exec dev python3 /workspace/scripts/ha_smoke_test.py
```

The smoke test lists the lights, then subscribes to `venture_watch_notify` and `state_changed` over WebSocket. It then calls the script, presses the test button, dims a light and toggles the porch light, checking that the matching event arrives each time.

## Reset

```bash
cd docker && docker compose stop homeassistant
git clean -fdX ha-dev/config      # deletes HA's runtime state (users, DB); keeps tracked YAML
rm -f ha-dev/.token ha-dev/.credentials
docker compose up -d homeassistant && ../scripts/ha-create-token.sh
```
