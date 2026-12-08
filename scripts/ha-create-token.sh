#!/usr/bin/env bash
# Onboards the dev Home Assistant (if needed) and writes a long-lived token to
# ha-dev/.token. Runs inside the dev container. Safe to re-run.
set -euo pipefail
cd "$(dirname "$0")/../docker"
docker compose up -d homeassistant dev >/dev/null
docker compose exec -T dev python3 /workspace/scripts/ha_onboard.py
