# raspberry: Frigate NVR for the reloj-android camera

The phone only captures and encodes (H.264, hardware). A Raspberry Pi 4/5 records it to a
USB disk and detects people locally with [Frigate](https://frigate.video), with no paid AI.

```
phone (reloj-android) --RTSP/H.264--> Raspberry Pi (Frigate in Docker) --> USB SSD/HDD
```

Recordings are copied from the phone's stream without re-encoding. Detection runs on the Pi's
CPU with Frigate's bundled TFLite model (people only, 5 fps).

## Requirements

- Raspberry Pi 4 or 5, 64-bit Raspberry Pi OS (Bookworm) or Debian, wired Ethernet recommended.
- A USB SSD/HDD **already formatted** (ext4). Do not record to the microSD card: it wears out.
  Roughly 5 GB/day at 640x480 if recorded continuously; only people/motion clips are kept here.
- The phone on the same network with the clock app in the foreground (the camera only runs
  then). In its panel (`http://<phone>:8080`): enable the camera, then **Enable RTSP server**
  with a username and password.

## Install

```bash
cd raspberry
cp .env.example .env     # optional: install.sh asks for anything missing
sudo ./install.sh
```

It installs Docker if needed, mounts the disk (`STORAGE_DEVICE` in `.env`, by UUID or
`/dev/sdX1`; it never formats), checks the phone with `tools/phone_check.py`, writes
`config/config.yml` using the phone's real resolution, and starts Frigate. Then open
`https://<pi-ip>:8971` (self-signed certificate). Frigate prints a generated admin password in
its logs the first time: `docker compose logs frigate | grep -i password`.

Options: `--yes` (never prompt), `--skip-check` (do not contact the phone).

## Files

| File | Purpose |
|------|---------|
| `install.sh` | Idempotent installer (Docker, disk, config, start) |
| `docker-compose.yml` | Frigate container; UI on 8971, unauthenticated API only on localhost |
| `config/frigate.yml.tmpl` | Config template; credentials stay as `{FRIGATE_*}` placeholders read from the container environment |
| `.env.example` | Phone address, RTSP credentials, storage path, retention, Frigate version |
| `tools/phone_check.py` | Standard-library checker: panel status + authenticated RTSP `DESCRIBE` |

## Check the phone by hand

```bash
python3 tools/phone_check.py --host 192.168.1.50 --user reloj --password '...'
ffplay -rtsp_transport tcp rtsp://reloj:...@192.168.1.50:8554/live
```

## Notes

- Retention is `RETENTION_DAYS` for clips and snapshots. Edit `config/frigate.yml.tmpl` and rerun
  `install.sh` for zones, masks or other objects (cars, pets).
- Usernames and passwords may not contain spaces, quotes, `$`, backtick, `\`, `@`, `:`, `/` or `#`
  because they go into an RTSP URL.
- `FRIGATE_VERSION` is pinned because Frigate's config format changes between releases; if you
  change it, read that release's notes first.
- A Coral USB or Hailo accelerator is optional and not needed for one camera.
- The phone's panel and MJPEG feed are unauthenticated; keep both devices on a trusted LAN.
