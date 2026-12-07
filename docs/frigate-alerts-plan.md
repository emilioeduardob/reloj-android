# Plan: Frigate → MQTT → "persona detectada" alert on the clock

Goal: know when a **person** (optionally a **pet**) is detected on any camera, ignore bugs,
and choose per camera when alerts are active. No face recognition.

```
cameras (phone RTSP + any IP cam) → Frigate (Pi) → Mosquitto (Pi) → reloj-android (MQTT client)
                                                                      └─ AlertFace + per-camera rules
```

## Why bugs won't trigger it

Frigate only raises an event when its object detector labels something `person` (or `cat`/`dog`)
with a score above threshold and a minimum size. A moth in front of an IR lens is motion, not an
object, so it never produces a `person` event. Residual false positives are handled in Frigate:

- `objects.filters.person`: `min_score: 0.6`, `threshold: 0.75`, `min_area` (px) to drop tiny blobs.
- `motion.mask` / `objects.mask` over spots that cause trouble (lamp, tree, lens edge).
- Optional `required_zones` per camera (e.g. only the yard, not the street).
- On the clock, drop events with `stationary: true` and `false_positive: true`.

## Phase 1: Pi side (`raspberry/`)

1. Add a `mosquitto` service to `docker-compose.yml` (port 1883 on LAN, password file, no anonymous).
   `install.sh` generates `MQTT_USER` / `MQTT_PASSWORD` into `.env` (same character rules as RTSP).
2. In `frigate.yml.tmpl`: `mqtt: {enabled: true, host: mosquitto, user/password via {FRIGATE_MQTT_*}}`.
3. Track `person`, `cat`, `dog` (all in the bundled COCO model; on a Pi 4B 4 GB see the hardware notes under Risks). Add the
   `filters` above. Keep person as the only one the clock alerts on by default.
4. Make the camera list multi-camera: `.env` gets extra cameras (`CAMERA_<NAME>_URL`) and
   `install.sh` renders one `cameras:` block per entry. The phone stays one of them.
5. Verify: `mosquitto_sub -h <pi> -u … -P … -t 'frigate/events' -v` while walking past a camera.

## Phase 2: Phone side

### MQTT client
- Dependency: `com.hivemq:hivemq-mqtt-client` (pure Java, async, auto-reconnect, works on API 34;
  avoids the abandoned Paho Android Service). Fallback if size matters: Paho `mqttv3` without the service.
- `data/MqttAlertClient.kt`: connects with settings, subscribes to `frigate/events` and
  `frigate/available`, exposes `SharedFlow<DetectionEvent>`. Reconnect with backoff; handles
  broker down without affecting faces. Started from `RelojApplication` next to the web server.
- Frigate event payload fields used: `type` (`new`/`update`/`end`), `after.camera`,
  `after.label`, `after.top_score`, `after.stationary`, `after.false_positive`,
  `after.current_zones`, `after.id`.
- Fire on `type == "new"` (first sighting) and dedupe per `(camera, label)` with a cooldown
  (default 60 s) so one person walking around does not retrigger.

### Settings (`Settings.kt`, persisted in `SettingsRepository`)
```kotlin
mqttEnabled, mqttHost, mqttPort = 1883, mqttUser, mqttPassword, mqttTopicPrefix = "frigate"
alertCooldownSeconds = 60, alertDisplaySeconds = 15, alertMinScore = 0.7f
cameraAlertRules: List<CameraAlertRule>

CameraAlertRule(
  camera: String,                 // Frigate camera name
  label: String,                  // display name on the clock
  enabled: Boolean,
  labels: Set<String>,            // "person", plus "cat"/"dog" if wanted
  schedule: List<TimeWindow>,     // empty = always
  zones: Set<String>              // empty = any zone
)
TimeWindow(days: Set<DayOfWeek>, start: LocalTime, end: LocalTime)  // end < start wraps midnight
```
Schedule is evaluated on the phone at event time in the phone's timezone, so Frigate stays
simple and changing hours needs no Pi restart. Example: "front door: person, Mon-Sun 22:00-06:00;
yard: person + dog, weekdays 08:00-18:00".

### Alert face
- `faces/AlertFace.kt`, registered in `AppModule.provideFaces()`, with a small `AlertState`
  holder (latest active alert + expiry).
- `FaceEngine` gets `showAlert(face)`: a priority interrupt that renders the alert for
  `alertDisplaySeconds` immediately, then resumes the rotation where it left off. Today the engine
  only rotates, so this is the one engine change; `Face` interface stays untouched.
- Look (37x8): LaMetric person icon (cat/dog icon for pets) + scrolling `PERSONA · <camera label>`
  in red/amber; repeated detections within the window reset the timer. Person alerts use the
  brighter colour so they are distinguishable from pets at a glance.
- After expiry the face reports `isAvailable = false`, so it does not appear in normal rotation.
- Tap dismisses the alert early (`onTap` returns to rotation).
- Optional: raise brightness to 1.0 and wake the screen during an alert (`FLAG_KEEP_SCREEN_ON`
  is already needed for the dashboard).

### Web panel (`index.html` + `WebServer.kt`)
- Section "Alertas Frigate": broker fields, "Probar conexión" button (`POST /api/mqtt/test`),
  connection status in `/api/status`.
- Camera list auto-discovered from MQTT (`frigate/stats`, `frigate/<cam>/…` topics) plus manual add.
  Per camera: enable, labels (persona / gato / perro), 7-day grid with start/end time pickers
  (multiple windows), optional zones.
- "Simular alerta" button (`POST /api/alerts/test`) to see the face without walking in front of a camera.
- Routes: `GET/POST /api/alerts/rules` or reuse `/api/settings` (the UI already sends full settings).

## Phase 3: Tests and rollout

1. Unit tests (JVM): event parsing from real Frigate JSON samples, cooldown dedupe, schedule
   matcher (midnight wrap, days, empty = always), rule filtering by label/score/zone/stationary.
2. Screenshot test for `AlertFace` like the existing weather generator.
3. Manual: `mosquitto_pub` a fake `frigate/events` payload, then a real walk-by.
4. Docs: update `raspberry/README.md` (broker, cameras, filters) and `AGENTS.md` (new files, engine alert API).

## Suggested PR split

1. `raspberry`: Mosquitto + Frigate MQTT + multi-camera + filters.
2. App: MQTT client + settings + rule/schedule engine + tests (no UI).
3. App: `AlertFace` + `FaceEngine.showAlert` + test/simulate endpoint.
4. Web panel UI for rules and schedules.

## Pets

Cat and dog are detected out of the box with the same model, so "pets" is just two more labels
per camera. Telling *which* pet or pet vs. neighbour's animal needs Frigate 0.16+ object
classification (custom model you train from your own snapshots); left out of scope for now.

## Risks / open questions

- **Hardware: Raspberry Pi 4B, 4 GB RAM.** Frigate itself takes ~1 GB, Mosquitto ~10 MB, so RAM is fine
  for 2-4 cameras; the CPU is the limit. CPU TFLite detection on a Pi 4 is realistic for about
  **1 camera at 5 fps** (3 cores busy, ~10-20 fps total budget at best). Consequences for the plan:
  - Phase 1 defaults: `detect` at 640x480 or lower and 5 fps, **no re-encode** (record = copy,
    already the case), `num_threads: 3`, and the motion gate on (detection only runs when there is motion).
  - Use each IP camera's low-res **substream** for `detect` and the main stream only for `record`.
  - Keep `shm_size` at 256 MB for up to 2 cameras (raise to 384-512 MB for 3-4).
  - With 3+ cameras, buy a **Coral USB accelerator** (about 10 ms/inference, Pi CPU nearly idle):
    change `detectors` to `type: edgetpu`, `device: usb`. It is the single most useful addition.
  - Run only `person` (+ `cat`/`dog`) tracking, no extra Frigate features (no 0.16 face/LPR/classification)
    to avoid more CPU load; this also rules out pet-vs-pet identification on this hardware.
  - Store on a USB SSD, not the microSD, and use a decent 3A power supply (USB disk + Coral).
  - Check temperature (`vcgencmd measure_temp`); a heatsink/fan avoids throttling under constant load.
  - Add a Phase 1 step: measure `frigate/stats` (`detection_fps`, `skipped_fps`, CPU) with 1 then
    2 cameras before adding more.
- **Phone is both a camera and the display**: its camera only runs while the app is in the foreground,
  which is already the case for the clock.
- **Unauthenticated LAN services**: keep MQTT credentials per device and the broker LAN-only.
- **Android background limits**: the app is always in the foreground (kiosk), so a plain in-process
  MQTT connection is enough; no foreground service or push needed.
- Decide: should alerts also show outside rotation hours (e.g. screen dimmed at night)? Proposed:
  yes, alerts always override brightness.
