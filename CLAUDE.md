# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

RoboLink turns an Android phone (target: Google Pixel 6) into a companion computer for an ArduPilot/PX4 vehicle (currently a copter). The phone mounted on the vehicle streams video, phone GPS/status and the flight controller's MAVLink to a ground station. The user writes in Hebrew. Only the Android app's UI strings are Hebrew; everything else (the computer ground station, README, code comments) is English — keep it that way.

## Build and run

There is **no local Android toolchain** (no Java/SDK on the dev Mac). The APK is built only by GitHub Actions (`.github/workflows/build-apk.yml`) on every push to `github.com/irra30/phoneRobot`; the APK is the `RoboLink-apk` artifact of the run. Pushing works through the git credential stored in the macOS keychain. To check a build or read its log without `gh` (not installed):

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
python3 gcs.py --udp 5700 --http 8090 --no-browser   # separate instance for testing while the user's own is running
```

The page must be opened via `localhost`: WebCodecs (video decoding) needs a secure context. Chrome is the target browser.

There are no unit tests or linters. Verification is done by driving the web ground station with a throwaway Python "fake robot" that sends the app's UDP packets (STATUS, MAVLink frames, CAMERA_INFO, DETECTIONS) to the test port and logs what it receives, and by encoding synthetic H.264 in the page with the browser's `VideoEncoder` (`avc: {format: 'annexb'}`) and feeding it through `onPacket`. Android code can only be verified by a successful CI build plus the user testing on the phone.

## Architecture

One APK, two modes chosen on the home screen (`MainActivity` → `HomeScreen` / `AirScreen` / `GroundScreen`, Jetpack Compose):

- **Air (robot) mode**: `air/AirService` is a foreground service (camera|location|connectedDevice) that owns everything: `FcSerial` (usb-serial-for-android; Pixhawk CDC-ACM or USB-UART adapters), `VideoStreamer` (Camera2 → MediaCodec H.264 surface encoder), `PhoneLocation`, `Detector` (MediaPipe object detection) and a `UdpLink`. It **does not parse MAVLink**: bytes from the FC are forwarded raw to the ground and vice versa. UI reads its state from the `AirService.status` StateFlow.
- **Ground**: two implementations of the same protocol:
  - `ground-station/` (the one actually in use): `gcs.py` is a dumb UDP↔WebSocket bridge (it learns the robot's address from incoming packets); all logic is in the single file `index.html` (MAVLink parser/encoder, video reassembly + WebCodecs, Leaflet map, HUD, joystick, camera and AI controls).
  - Android ground mode (`ground/GroundViewModel`, `ground/VideoReceiver`, `ui/GroundScreen`): has telemetry, video, map and commands but **not** the joystick, camera control or AI overlay added later.

### UDP protocol (`link/Protocol.kt`)

Every datagram is `[0x52][type][body]`; the app's own bodies are **big-endian** (Java `ByteBuffer` default / JS `DataView` default), while MAVLink payloads inside are little-endian. The air side sends to the configured ground IP:port (default 5600); the ground replies to the source address. Types: 1 MAV, 2 VIDEO, 3 STATUS, 4 PING, 5 PONG, 6 KEYFRAME, 7 CAMERA_CMD, 8 CAMERA_INFO, 9 DETECTIONS, 10 AI_CMD — byte layouts are documented next to the constants.

When changing a packet, update every encoder/decoder: `Protocol.kt` / `AirService.kt` (air), `GroundViewModel.kt` (Android ground) and the `decode*` functions in `index.html`. Keep changes **append-only** so an older phone app and a newer ground station still work (e.g. `PhoneStatus.appVersion` and the AI fields at the end of CAMERA_INFO are read only if bytes remain; the web ground station shows an "outdated app" warning when CAMERA_INFO never arrives).

### Video path

The encoder runs continuously and its input surface outlives camera switches; switching cameras only recreates the Camera2 session. Each H.264 access unit (SPS/PPS prepended to keyframes) is split into ≤1180-byte chunks with header `frameId(i32) idx(u16) count(u16) flags(u8, bit0 = keyframe)`. Receivers drop a frame unless all chunks arrive, and after any gap discard delta frames and send KEYFRAME requests (rate-limited) until a keyframe arrives. Frames are in camera-sensor orientation; rotation is applied only at display time on the ground, stored per camera id (`localStorage rot_<id>` in the web ground station).

The AI path adds a second small YUV `ImageReader` output to the same capture session (same aspect ratio and zoom as the video, so normalized boxes line up). The session falls back to video-only if the device refuses the extra stream. `Detector` runs at most ~8 Hz only while enabled and sends normalized boxes; the web ground station draws them through the same canvas transform as the video.

### MAVLink handling (ground side)

A minimal hand-written parser/encoder exists twice (`mavlink/Mavlink.kt` and in `index.html`). Only message ids listed in `CRC_EXTRA` are CRC-checked and decoded; others are skipped. To use a new message, add its CRC extra and its payload offsets (MAVLink wire order: fields sorted by size) in both places. The ground identifies as sysid 255 / compid 190 (matches ArduPilot `SYSID_MYGCS`), sends a GCS heartbeat at 1 Hz, locks onto the first heartbeat whose autopilot ≠ INVALID and type ≠ GCS, and re-sends `REQUEST_DATA_STREAM` when attitude stops arriving. Commands use `COMMAND_LONG` (400 arm/disarm, 176 `DO_SET_MODE` with custom mode; PX4 uses main/sub mode in param2/param3). The joystick sends `MANUAL_CONTROL` (id 69) at 20 Hz: copter/PX4 x=pitch, y=roll, z=throttle 0..1000 (centre 500), r=yaw; ArduPilot Rover y=steering, z=throttle -1000..1000.
