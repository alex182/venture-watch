#!/usr/bin/env bash
# Checks the Linux host before the first build, and writes docker/.env with the
# host's user/group ids if it doesn't exist yet. Safe to run repeatedly.
set -u

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="$REPO_ROOT/docker/.env"
DEFAULT_WATCH_SERIAL="/dev/serial/by-id/usb-1a86_USB_Single_Serial_5B32044323-if00"
MIN_FREE_GB=20

fails=0
ok()   { printf '  \033[32mOK\033[0m    %s\n' "$*"; }
info() { printf '  \033[36mINFO\033[0m  %s\n' "$*"; }
bad()  { printf '  \033[31mFAIL\033[0m  %s\n' "$*"; fails=$((fails + 1)); }
fix()  { printf '        fix: %s\n' "$*"; }

echo "Venture Watch host check"

# 1. CPU virtualization
vt=$(grep -cE 'vmx|svm' /proc/cpuinfo || true)
if [ "${vt:-0}" -gt 0 ]; then ok "CPU virtualization available ($vt threads report vmx/svm)"
else bad "CPU virtualization not available"; fix "enable VT-x (Intel) or AMD-V/SVM in the BIOS/UEFI settings"; fi

# 2. /dev/kvm
if [ ! -e /dev/kvm ]; then
  bad "/dev/kvm does not exist"; fix "load the module: sudo modprobe kvm_intel  (or kvm_amd)"
elif [ -r /dev/kvm ] && [ -w /dev/kvm ]; then ok "/dev/kvm is readable and writable by $(id -un)"
else
  bad "/dev/kvm exists but $(id -un) cannot read/write it"
  fix "sudo usermod -aG kvm $(id -un), then log out and back in (or add a udev rule: KERNEL==\"kvm\", GROUP=\"kvm\", MODE=\"0660\")"
fi
KVM_GID=$(getent group kvm | cut -d: -f3)
[ -n "$KVM_GID" ] || { bad "no 'kvm' group on this host"; fix "sudo groupadd -r kvm && sudo chgrp kvm /dev/kvm"; }

# 3. Docker + Compose v2 or newer
if command -v docker >/dev/null 2>&1; then
  if docker info >/dev/null 2>&1; then ok "Docker $(docker version --format '{{.Server.Version}}' 2>/dev/null) is running and usable"
  else bad "Docker is installed but not usable by $(id -un)"; fix "sudo usermod -aG docker $(id -un), then log out and back in; or start the daemon"; fi
  cv=$(docker compose version --short 2>/dev/null | sed 's/^v//')
  if [ -n "$cv" ] && [ "${cv%%.*}" -ge 2 ] 2>/dev/null; then ok "Docker Compose $cv"
  else bad "Docker Compose v2+ plugin not found"; fix "install the docker-compose-plugin package"; fi
else
  bad "Docker is not installed"; fix "https://docs.docker.com/engine/install/"
fi

# 4. Free disk space where Docker stores images and volumes
docker_root=$(docker info --format '{{.DockerRootDir}}' 2>/dev/null || echo /var/lib/docker)
[ -d "$docker_root" ] || docker_root=/
free_gb=$(df -BG --output=avail "$docker_root" 2>/dev/null | tail -1 | tr -dc '0-9')
if [ "${free_gb:-0}" -ge "$MIN_FREE_GB" ]; then ok "${free_gb} GB free for Docker data (need ${MIN_FREE_GB})"
else bad "only ${free_gb:-?} GB free for Docker data (need ${MIN_FREE_GB})"; fix "free up space on the filesystem holding $docker_root"; fi

# 5. Watch over USB (information only)
watch_serial="$DEFAULT_WATCH_SERIAL"
[ -f "$ENV_FILE" ] && grep -q '^WATCH_SERIAL=' "$ENV_FILE" && watch_serial=$(grep '^WATCH_SERIAL=' "$ENV_FILE" | cut -d= -f2-)
if [ -e "$watch_serial" ]; then info "watch is plugged in: $watch_serial -> $(readlink -f "$watch_serial")"
else info "watch not plugged in (looked for $watch_serial); only needed for firmware work"; fi
DIALOUT_GID=$(getent group dialout | cut -d: -f3)

# Write docker/.env once; never overwrite the user's edits.
if [ ! -f "$ENV_FILE" ]; then
  cat > "$ENV_FILE" <<EOF
# Created by scripts/host-check.sh. Host-specific; not committed.
HOST_UID=$(id -u)
HOST_GID=$(id -g)
KVM_GID=${KVM_GID:-}
DIALOUT_GID=${DIALOUT_GID:-20}
WATCH_SERIAL=$watch_serial
TZ=$(cat /etc/timezone 2>/dev/null || timedatectl show -p Timezone --value 2>/dev/null || echo UTC)
EOF
  info "wrote $ENV_FILE"
else
  info "$ENV_FILE already exists; left unchanged"
fi

echo
if [ "$fails" -eq 0 ]; then echo "All checks passed."; exit 0
else echo "$fails check(s) failed. Fix them and run this again."; exit 1; fi
