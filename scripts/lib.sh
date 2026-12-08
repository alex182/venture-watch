# Shared helpers for scripts/. Source it:  . "$(dirname "$0")/lib.sh"
# in_dev "$@" re-runs the calling script inside the dev container when called
# from the host, so every script works from either place.
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE=(docker compose -f "$REPO_ROOT/docker/docker-compose.yml")
AVD_NAME="${AVD_NAME:-venture_phone}"
SYSTEM_IMAGE="${SYSTEM_IMAGE:-system-images;android-37.0;google_apis;x86_64}"

in_dev() {
  if [ ! -f /.dockerenv ]; then
    "${COMPOSE[@]}" up -d dev >/dev/null 2>&1
    local rel="${0#"$REPO_ROOT"/}"
    case "$0" in /*) ;; *) rel="$(realpath --relative-to="$REPO_ROOT" "$0")" ;; esac
    exec "${COMPOSE[@]}" exec -T dev "/workspace/$rel" "$@"
  fi
}

log() { printf '[%s] %s\n' "$(basename "$0")" "$*" >&2; }
die() { log "ERROR: $*"; exit 1; }
