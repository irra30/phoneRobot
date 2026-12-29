# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

RoboLink turns an Android phone (target: Google Pixel 6) into a companion computer for an ArduPilot/PX4 vehicle (currently a copter). The phone mounted on the vehicle streams video, phone GPS/status and the flight controller's MAVLink to a ground station that runs on a computer (`ground-station/`). The user writes in Hebrew. Only the Android app's UI strings are Hebrew; everything else (the computer ground station, README, code comments) is English — keep it that way.

## Build and run

There is **no local Android toolchain** (no Java/SDK on the dev Mac). The APK is built only by GitHub Actions (`.github/workflows/build-apk.yml`) on every push to `github.com/irra30/phoneRobot`; the APK is the `RoboLink-apk` artifact of the run, and builds of `main` signed with the fixed key are also published as GitHub Release `v1.<run>` (always at `releases/latest/download/RoboLink.apk`). The app checks that release itself (`Updater.kt`: tag `v1.<run>` vs `BuildConfig.VERSION_CODE`, download to `cacheDir/updates`, install through a FileProvider + Android's installer, which the user confirms), so the release name, tag format and the `RoboLink.apk` asset name must stay as they are. Pushing works through the git credential stored in the macOS keychain. To check a build or read its log without `gh` (not installed):

```bash
TOKEN=$(printf 'protocol=https\nhost=github.com\n\n' | git credential fill | sed -n 's/^password=//p')
curl -s -H "Authorization: Bearer $TOKEN" "https://api.github.com/repos/irra30/phoneRobot/actions/runs?per_page=1"
# log: GET /actions/runs/<id>/jobs -> job id -> GET /actions/jobs/<job_id>/logs (follow redirect)
```

- The workflow uses the runner's preinstalled Android SDK (the `setup-android` action broke the build; don't re-add it) and Gradle 8.11.1 via `gradle/actions/setup-gradle` — there is no `gradle-wrapper.jar`.
- The AI model `efficientdet_lite0.tflite` is downloaded by the workflow into `app/src/main/assets/` and is gitignored.
- `versionCode` = `GITHUB_RUN_NUMBER`, `versionName` = `1.<run>`; `BuildConfig.GIT_SHA` holds the short commit. The app and the ground station display it.
- Signing: if the repo secrets `ROBOLINK_KEYSTORE_B64` / `ROBOLINK_KEYSTORE_PASSWORD` exist, the APK is signed with that fixed key; otherwise with a random debug key, and Android refuses to install it over a previous build (the user must uninstall first). The key lives only in the local `signing/` folder (gitignored). Never commit a keystore or its password; the repo is public.
- Only `arm64-v8a` native libs are packaged (`abiFilters`), and `tflite` must stay uncompressed (`noCompress`).

Computer ground station (Python 3 stdlib only, no install):

```bash
cd ground-station && python3 gcs.py            # UDP 5600 from the phone, page on http://localhost:8080
python3 gcs.py --udp 5700 --http 8090 --no-browser --qgc 127.0.0.1:14551   # test instance next to the user's own
python3 gcs.py --key "passphrase"              # link key, must match the phone app's
```

Each run writes `ground-station/logs/<date>_<time>/` (gitignored): `events.log`, `flight.tlog` (both MAVLink directions, split into whole packets), `status.csv` — see `sessionlog.py`; the page sends its own messages to it as WebSocket text `{"log": ...}`. `--no-log` / `--log-dir`. `gcs.py` also forwards MAVLink to QGroundControl on UDP `127.0.0.1:14550` (`--qgc`, `--no-qgc`); a test instance should use another port so it doesn't feed the user's QGroundControl.

The page must be opened via `localhost` or HTTPS: WebCodecs (video decoding) needs a secure context. `gcs.py --server` (needs `--password`, `--tls-cert`, `--tls-key`) is the unattended mode: login cookie, HTTPS, one log per phone connection instead of per run; `deploy/proxmox.sh` installs/updates it in a Proxmox container. Chrome is the target browser.

Checks (both run in CI before the APK build):

```bash
python3 tools/check_protocol.py       # packet types, magic bytes and link-key signing agree across Protocol.kt/LinkAuth.kt, gcs.py, index.html
gradle :app:testDebugUnitTest         # JVM unit tests in app/src/test (CI only: no local toolchain)
```

The signing test vectors live in `LinkAuthTest.kt`; `check_protocol.py` reads them and checks `gcs.py` produces the same bytes. It also rebuilds the `LANDING_TARGET` vector of `MavOutTest.kt` in Python and derives MAVLink CRC extras from the message definitions (for messages the phone writes and new `CRC_EXTRA` entries). The web ground station is verified by driving it with a throwaway Python "fake robot" that sends the app's UDP packets (signed when testing a key) to the test port and logs what it receives. For video, the page encodes a clip with the browser's `VideoEncoder` (`avc: {format: 'annexb'}`) and POSTs it to the fake robot, which streams it back as VIDEO chunks with FRAME_TS (exercises reassembly, decoding, loss stats, Auto bitrate and latency). Android code can only be verified by a successful CI build plus the user testing on the phone; to test it in CI without touching `main`, push to a temporary branch.

## Architecture

- **Android app** (robot side only; the phone ground mode was removed): one Compose screen, `ui/AirScreen`. `air/AirService` is a foreground service (camera|location|connectedDevice) that owns everything: `FcSerial` (usb-serial-for-android; Pixhawk CDC-ACM or USB-UART adapters), `VideoStreamer` (Camera2 → MediaCodec H.264 surface encoder), `Recorder` (MediaMuxer MP4 of the same stream, MediaStore Movies/RoboLink), `PhoneLocation`, `Detector` (MediaPipe object detection, GPU delegate with CPU fallback) and a `UdpLink`. It **does not parse MAVLink**: bytes from the FC are forwarded raw to the ground and vice versa. The one exception is `MarkerLander` (precision landing): it finds an ArUco marker (OpenCV, DICT_4X4_50) in the analysis frames and itself writes MAVLink v2 `LANDING_TARGET` (`link/MavOut.kt`, sysid from the ground, compid 191) to the FC for ArduPilot `PLND_TYPE=1`; settings arrive in PLAND_CMD and are persisted so it works after the link drops. UI reads its state from the `AirService.status` StateFlow.
- **`UdpLink`** has two send queues: everything except video goes first, and video is dropped (whole frames, in `AirService.sendVideo`) when its queue backs up, so video can never delay MAVLink.
- **Ground station** (`ground-station/`): `gcs.py` is a UDP↔WebSocket bridge (it learns the robot's address from accepted incoming packets), checks/creates link-key signatures, forwards MAVLink to QGroundControl, and rejects WebSocket connections from other origins. All logic is in the single file `index.html` (MAVLink parser/encoder, video reassembly + WebCodecs, Leaflet map with fly-to, HUD, joystick, takeoff/land, camera, video quality/Auto bitrate/recording, latency, AI overlay).

### UDP protocol (`link/Protocol.kt`)

Every datagram is `[0x52][type][body]`; the app's own bodies are **big-endian** (Java `ByteBuffer` default / JS `DataView` default), while MAVLink payloads inside are little-endian. The air side sends to the configured ground IP:port (default 5600); the ground replies to the source address. Types: 1 MAV, 2 VIDEO, 3 STATUS, 4 PING, 5 PONG, 6 KEYFRAME, 7 CAMERA_CMD, 8 CAMERA_INFO, 9 DETECTIONS, 10 AI_CMD, 11 VIDEO_CMD, 12 FRAME_TS, 13 PLAND_CMD, 14 MARKER — byte layouts are documented next to the constants.

**Link key** (`link/LinkAuth.kt` = `LinkAuth` in `gcs.py`): with a key set, datagrams become `[0x53][type][body][counter u64][8-byte HMAC-SHA256 tag]`, direction-bound ('A' air→ground, 'G' ground→air), with a 5 s replay window. Signing happens in `UdpLink` (phone) and `gcs.py` (computer); `index.html` always sees plain 0x52 packets. A side without a key drops 0x53 packets and reports it, so a mismatch is visible on both ends.

**Latency**: PONG carries the phone's `elapsedRealtime` (µs) and FRAME_TS the camera capture time of each frame in the same clock (only when the camera's timestamp source is REALTIME); the page estimates the clock offset from the lowest-RTT ping and uses the frame id as the `EncodedVideoChunk` timestamp to match decoded frames.

When changing a packet, update every encoder/decoder: `Protocol.kt` / `AirService.kt` (air), the `decode*` functions and `T` table in `index.html`, and `gcs.py` if it touches framing; then run `tools/check_protocol.py`. Keep changes **append-only** so an older phone app and a newer ground station still work (e.g. `PhoneStatus.appVersion` and the AI fields at the end of CAMERA_INFO are read only if bytes remain; the web ground station shows an "outdated app" warning when CAMERA_INFO never arrives).

### Video path

The encoder runs continuously and its input surface outlives camera switches; switching cameras only recreates the Camera2 session. Each H.264 access unit (SPS/PPS prepended to keyframes) is split into ≤1180-byte chunks with header `frameId(i32) idx(u16) count(u16) flags(u8, bit0 = keyframe)`. Receivers drop a frame unless all chunks arrive, and after any gap discard delta frames and send KEYFRAME requests (rate-limited) until a keyframe arrives. Frames are in camera-sensor orientation; rotation is applied only at display time on the ground, stored per camera id (`localStorage rot_<id>` in the web ground station).

The analysis path adds a second YUV `ImageReader` output (~960-1280 px wide, for the landing marker; `Detector` downsamples it 2x) to the same capture session (same aspect ratio and zoom as the video, so normalized boxes line up). The session falls back to video-only if the device refuses the extra stream. `Detector` runs at most ~8 Hz only while enabled and sends normalized boxes; the web ground station draws them through the same canvas transform as the video. `MarkerLander` (≤15 Hz) gets the analysis stream's pinhole intrinsics from `VideoStreamer` (sensor focal length, active array, zoom, output crop) and converts the marker to LANDING_TARGET angles in `MarkerGeometry`, after rotating by the ground's display rotation (nose = image top; camera images are never mirrored, so a rotation is enough).

### MAVLink handling (ground side)

A minimal hand-written parser/encoder lives only in `index.html`. Only message ids listed in `CRC_EXTRA` are CRC-checked and decoded; others are skipped. To use a new message, add its CRC extra and its payload offsets (MAVLink wire order: fields sorted by size). The ground identifies as sysid 255 / compid 190 (matches ArduPilot `SYSID_MYGCS`), sends a GCS heartbeat at 1 Hz, locks onto the first heartbeat whose autopilot ≠ INVALID and type ≠ GCS, and re-sends `REQUEST_DATA_STREAM` when attitude stops arriving. Commands use `COMMAND_LONG` (400 arm/disarm, 176 `DO_SET_MODE` with custom mode; PX4 uses main/sub mode in param2/param3). The joystick sends `MANUAL_CONTROL` (id 69) at 20 Hz: copter/PX4 x=pitch, y=roll, z=throttle 0..1000 (centre 500), r=yaw; ArduPilot Rover y=steering, z=throttle -1000..1000. Takeoff = GUIDED → arm → `MAV_CMD_NAV_TAKEOFF` (22); fly-to = `SET_POSITION_TARGET_GLOBAL_INT` (86, position-only type mask, relative-alt frame) in GUIDED (ArduPilot only). `findMode()` takes names in order of preference.
