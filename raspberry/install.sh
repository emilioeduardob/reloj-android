#!/usr/bin/env bash
# Installs Frigate NVR on a Raspberry Pi 4/5 (64-bit Raspberry Pi OS / Debian) and points it at
# the reloj-android RTSP stream. Safe to run again: it only changes what is out of date.
#
#   sudo ./install.sh                 # asks for anything missing from .env
#   sudo ./install.sh --yes           # never ask; fail if .env is incomplete
#   sudo ./install.sh --skip-check    # do not test the phone before starting Frigate
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$HERE"

ASSUME_YES=0
SKIP_CHECK=0
for arg in "$@"; do
  case "$arg" in
    -y|--yes) ASSUME_YES=1 ;;
    --skip-check) SKIP_CHECK=1 ;;
    -h|--help) sed -n '2,8p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown option: $arg" >&2; exit 64 ;;
  esac
done

log()  { printf '\033[1;32m==>\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33mWARNING:\033[0m %s\n' "$*" >&2; }
die()  { printf '\033[1;31mERROR:\033[0m %s\n' "$*" >&2; exit 1; }

[ "$(id -u)" -eq 0 ] || die "Run as root: sudo ./install.sh"

# --- Hardware sanity checks -------------------------------------------------------------
[ "$(uname -m)" = "aarch64" ] || warn "Not a 64-bit ARM system ($(uname -m)); Frigate needs 64-bit Raspberry Pi OS."
MODEL="$(tr -d '\0' < /proc/device-tree/model 2>/dev/null || echo unknown)"
case "$MODEL" in
  *"Raspberry Pi 5"*|*"Raspberry Pi 4"*) log "Detected: $MODEL" ;;
  *) warn "Detected '$MODEL'. Frigate's CPU detector is only comfortable on a Pi 4/5." ;;
esac

# --- Docker -----------------------------------------------------------------------------
if ! command -v docker >/dev/null 2>&1; then
  log "Installing Docker with the official convenience script (get.docker.com)"
  command -v curl >/dev/null 2>&1 || { apt-get update -qq && apt-get install -y -qq curl ca-certificates; }
  curl -fsSL https://get.docker.com | sh
fi
docker compose version >/dev/null 2>&1 || die "'docker compose' plugin is missing. Install docker-compose-plugin and retry."
systemctl enable --now docker >/dev/null 2>&1 || true

# --- .env -------------------------------------------------------------------------------
[ -f .env ] || { cp .env.example .env; log "Created .env from .env.example"; }
chmod 600 .env

get_env() { grep -E "^$1=" .env | tail -n1 | cut -d= -f2- || true; }
set_env() {
  if grep -qE "^$1=" .env; then
    local tmp; tmp="$(mktemp)"
    KEY="$1" VAL="$2" awk 'BEGIN{FS=OFS="="} $1==ENVIRON["KEY"] {print ENVIRON["KEY"] "=" ENVIRON["VAL"]; next} {print}' .env > "$tmp"
    cat "$tmp" > .env; rm -f "$tmp"
  else
    printf '%s=%s\n' "$1" "$2" >> .env
  fi
}
ask() { # ask VAR "Prompt" [secret]
  local current; current="$(get_env "$1")"
  if [ -n "$current" ] && [ "$current" != "change-me" ] && [ "$current" != "192.168.1.50" ]; then return; fi
  [ "$ASSUME_YES" -eq 0 ] || die "$1 is not set in .env"
  local value
  if [ "${3:-}" = secret ]; then read -r -s -p "$2: " value; echo; else read -r -p "$2: " value; fi
  [ -n "$value" ] || die "$1 cannot be empty"
  set_env "$1" "$value"
}
ask PHONE_IP "IP address of the phone running reloj-android"
ask RTSP_PASSWORD "RTSP password (the one set in the phone's panel)" secret

# .env values are used by docker compose as-is, so refuse characters that would break them.
for key in PHONE_IP RTSP_USER RTSP_PASSWORD; do
  case "$(get_env "$key")" in *[\ \"\'\$\`\\@:/#]*) die "$key contains a character that is unsafe in an RTSP URL (space, quotes, \$, backtick, backslash, @ : / #). Pick another." ;; esac
done

set -a
# shellcheck disable=SC1091
. ./.env
set +a
STORAGE_PATH="${STORAGE_PATH:-/mnt/frigate}"
RTSP_PORT="${RTSP_PORT:-8554}"
PHONE_HTTP_PORT="${PHONE_HTTP_PORT:-8080}"
RETENTION_DAYS="${RETENTION_DAYS:-14}"

# --- Storage ----------------------------------------------------------------------------
if [ -n "${STORAGE_DEVICE:-}" ]; then
  DEV="$STORAGE_DEVICE"
  case "$DEV" in /dev/*) ;; *) DEV="$(blkid -U "$DEV" 2>/dev/null || true)" ;; esac
  [ -b "${DEV:-}" ] || die "Disk $STORAGE_DEVICE not found (plug it in and check 'lsblk -f')."
  FSTYPE="$(blkid -o value -s TYPE "$DEV" 2>/dev/null || true)"
  [ -n "$FSTYPE" ] || die "$DEV has no filesystem. This script never formats disks: create one yourself (e.g. mkfs.ext4) first."
  DISK_UUID="$(blkid -o value -s UUID "$DEV")"
  mkdir -p "$STORAGE_PATH"
  if ! grep -qsF " $STORAGE_PATH " /etc/fstab; then
    echo "UUID=$DISK_UUID $STORAGE_PATH $FSTYPE defaults,noatime,nofail 0 2" >> /etc/fstab
    log "Added $STORAGE_PATH ($FSTYPE) to /etc/fstab"
  fi
  mountpoint -q "$STORAGE_PATH" || mount "$STORAGE_PATH"
fi
mkdir -p "$STORAGE_PATH"
if ! mountpoint -q "$STORAGE_PATH"; then
  warn "$STORAGE_PATH is not a separate disk, so recordings will wear out the SD card. Set STORAGE_DEVICE in .env (a USB SSD/HDD) or point STORAGE_PATH at one."
fi
AVAIL_GB="$(df -BG --output=avail "$STORAGE_PATH" | tail -n1 | tr -dc '0-9')"
[ "${AVAIL_GB:-0}" -ge 20 ] || warn "Only ${AVAIL_GB:-0} GB free in $STORAGE_PATH; 640x480 needs roughly 5 GB per day of footage."

# --- Phone check ------------------------------------------------------------------------
DETECT_WIDTH=640; DETECT_HEIGHT=480
if [ "$SKIP_CHECK" -eq 0 ]; then
  command -v python3 >/dev/null 2>&1 || die "python3 is required for the phone check (or use --skip-check)."
  log "Checking the phone at $PHONE_IP"
  python3 -I tools/phone_check.py --host "$PHONE_IP" --user "$RTSP_USER" --password "$RTSP_PASSWORD" \
    --rtsp-port "$RTSP_PORT" --http-port "$PHONE_HTTP_PORT" \
    || die "The phone is not ready. Enable the camera and RTSP in its panel (http://$PHONE_IP:$PHONE_HTTP_PORT) and retry."
  RES="$(python3 -I tools/phone_check.py --host "$PHONE_IP" --http-port "$PHONE_HTTP_PORT" --print-resolution)"
  DETECT_WIDTH="${RES%x*}"; DETECT_HEIGHT="${RES#*x}"
fi

# --- Frigate config + start -------------------------------------------------------------
log "Writing config/config.yml (${DETECT_WIDTH}x${DETECT_HEIGHT}, keep ${RETENTION_DAYS} days)"
export DETECT_WIDTH DETECT_HEIGHT RETENTION_DAYS
if ! command -v envsubst >/dev/null 2>&1; then apt-get update -qq && apt-get install -y -qq gettext-base; fi
# shellcheck disable=SC2016
envsubst '${DETECT_WIDTH} ${DETECT_HEIGHT} ${RETENTION_DAYS}' < config/frigate.yml.tmpl > config/config.yml

log "Starting Frigate"
docker compose pull
docker compose up -d

IP="$(hostname -I 2>/dev/null | awk '{print $1}')"
log "Done. Open https://${IP:-<pi-ip>}:8971 (self-signed certificate)."
log "The admin password is printed once in the logs:  docker compose logs frigate | grep -i password"
