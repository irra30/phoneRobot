# RoboLink – an Android phone as a companion computer for a drone / ground robot

Two parts:

| Part | Where | What it does |
|---|---|---|
| **Android app** (UI in Hebrew) | Pixel 6 on the vehicle, connected to the flight controller over USB-C | Relays MAVLink to and from the controller, streams H.264 video from the camera, sends the phone's GPS position, battery and temperature, records video, and runs optional on-phone object detection |
| **Ground station** (`ground-station/`) | A computer, in Chrome | Video, map with track, artificial horizon, telemetry and commands: ARM/DISARM, modes, takeoff, land, RTL, fly-to on the map, joystick, camera, video quality and recording, AI overlay, precision landing on an ArUco marker. Also forwards MAVLink to QGroundControl |

```
[ArduPilot/PX4 controller] --USB-C OTG-- [Pixel 6: RoboLink app] ==UDP (WiFi / 4G+VPN)==> [computer: gcs.py + Chrome]
                                            camera + GPS                                        └─> QGroundControl (UDP 14550)
```

## Building the APK on GitHub (no local dev environment)

Every push to the repository builds a new APK in GitHub Actions (**Build APK**, about 5 minutes). You can also run it by hand: Actions → Build APK → Run workflow.

**Install on the phone (simplest):** open this address on the phone and install the file. It is always the newest build of `main`, so keep it as a bookmark:

https://github.com/irra30/phoneRobot/releases/latest/download/RoboLink.apk

The first time, Android asks to allow installing apps from the browser.

**Updates from the app:** once installed, the app checks GitHub Releases itself when it opens and offers a newer version ("הורד והתקן"). It downloads the APK and opens Android's installer; you confirm with Install. The first time, Android asks to allow RoboLink to install apps. Don't update during a flight: installing stops the stream. Older versions are on the [Releases](https://github.com/irra30/phoneRobot/releases) page. Builds of other branches are only under **Artifacts** of their Actions run (a zip with the APK inside, needs a GitHub login).

- **Checks:** before building, CI runs `tools/check_protocol.py` (the phone, `gcs.py` and `index.html` agree on the protocol) and the unit tests.
- **Version:** each build is numbered from the Actions run number (`#8` = version `1.8`). The app shows it on its screen, and the computer ground station shows which version the phone is running.
- **Signing:** to install new builds over the old app, add two repository secrets (Settings → Secrets and variables → Actions): `ROBOLINK_KEYSTORE_B64` (base64 of a PKCS12 keystore with alias `robolink`) and `ROBOLINK_KEYSTORE_PASSWORD`. Without them every build is signed with a random key, and you must uninstall the app before installing a new build.

## Ground station on a computer (Mac / Windows / Linux)

The `ground-station` folder has a ground station that runs in the browser. It needs only Python 3, nothing else to install.

```
cd ground-station
python3 gcs.py
```

Chrome opens `http://localhost:8080` with video, map, artificial horizon, telemetry, phone status and commands. The page shows the computer's IP addresses: enter one of them in the phone app as the ground station IP (port 5600).

- You can test without a flight controller: video, phone GPS, battery and temperature work, and the controller shows as "not connected".
- The page must be opened through `localhost`, because video decoding (WebCodecs) does not work from an IP address. Chrome is recommended.
- If macOS asks whether Python may accept incoming connections, allow it.

### On a home server (Proxmox)

`deploy/proxmox.sh` installs the ground station in a small Debian container, where it runs all the time; run it again to update it (not in flight: it restarts the service).

```bash
PVE=root@<proxmox ip> IP=<free ip>/24 GW=<router ip> deploy/proxmox.sh
```

- Page: `https://<ip>`, with a password. The certificate is self-signed, so Chrome warns once (Advanced > Proceed); HTTPS is needed because Chrome decodes video only on a secure page.
- Phone: enter `<ip>`, port 5600.
- The password and the link key are in `/etc/robolink/env` inside the container; after changing them run `systemctl restart robolink`.
- Logs are in `/var/lib/robolink/logs`, a new one each time the phone connects (it ends after 10 minutes without the phone).
- MAVLink is not forwarded to QGroundControl from the server.
- From elsewhere, use a VPN such as Tailscale with a subnet router at home, on both the phone and the computer: the same addresses then work everywhere. Don't forward the ports on the router.

### Log of every run

Each start of `gcs.py` makes a new folder `ground-station/logs/<date>_<time>/` (its path is printed at startup and shown under Robot phone) with:

- `events.log`: what happened, with times: link to the phone up/lost, flight controller found, arm/disarm, mode changes, the flight controller's messages (PreArm, errors), every command sent (from the page or QGroundControl) and its result, mission upload, phone warnings (heat, battery), and the page's own messages.
- `flight.tlog`: all MAVLink in both directions in the standard telemetry-log format. Open it in QGroundControl (Analyze › Log replay), Mission Planner or MAVExplorer to replay the flight and graph anything.
- `status.csv`: one row a second: link, data rates, phone (GPS, battery, temperature, video) and vehicle (mode, armed, altitude, speed, battery, GPS). Opens in Excel / Numbers.

`--log-dir DIR` puts the folders elsewhere, `--no-log` turns logging off. Old logs are never deleted automatically; the tlog grows by roughly 10–30 MB per flight hour.

### Link key (recommended)

Without a key, any device on the same network that knows the port can send commands to the robot (including ARM). With a key, every packet in both directions is signed (HMAC-SHA256) and replays are rejected:

- In the phone app, before starting, fill in **מפתח קישור** (link key) with a passphrase.
- Start the ground station with the same passphrase: `python3 gcs.py --key "my passphrase"` (or set `ROBOLINK_KEY`).

If only one side has the key, or they differ, nothing connects and both sides say why. The link is signed, not encrypted: others on the network can still watch the video.

### QGroundControl / Mission Planner at the same time

`gcs.py` forwards the flight controller's MAVLink to UDP `127.0.0.1:14550`, where QGroundControl listens by default: just open QGroundControl on the same computer and it connects by itself (parameters, calibration, missions, logs). Commands from QGroundControl go back to the controller over the same (signed) link. Use `--qgc HOST:PORT` to send elsewhere, or `--no-qgc` to turn it off.

### Takeoff and landing (copter)

- **🛫 Takeoff** climbs to the altitude in the "Takeoff to … m" field (default 5 m, remembered). On ArduPilot it switches to GUIDED, arms, and sends `MAV_CMD_NAV_TAKEOFF`; if any step fails (e.g. a PreArm check) it stops and shows why. It needs a 3D GPS fix. After takeoff the copter hovers in GUIDED.
- **🛬 Land** switches to LAND and the copter lands where it is (on a rover this button is HOLD).
- RTL returns home and lands there.
- **Speed** (m/s, default 5) sets how fast fly-to and RTL go (`MAV_CMD_DO_CHANGE_SPEED`). ArduPilot falls back to `WPNAV_SPEED` / `RTL_SPEED` on every mode change, so the ground station sends it again after switching to GUIDED or RTL, and immediately when you change it during such a flight.
- **Fly to a point:** in flight, click the map. After a confirmation the vehicle switches to GUIDED (if it isn't already) and goes there at its current altitude (minimum 3 m); a green marker shows the target until it arrives. Limit 1000 m. ArduPilot copters and rovers only.

### Mission (flight path)

Under the map, **✏️ Edit path** enlarges the map; click to add points (numbered), drag a point to move it, right-click or ✕ to delete it, and set each point's altitude in the list. New points get the altitude in "New points at", and must be within 2 km of the vehicle. "At the end" chooses return home (RTL), land at the last point, or hover there. The path is kept in the browser.

**▶ Start mission** shows the distance and estimated time and asks for confirmation, uploads the mission if it changed (MAVLink mission protocol), takes off in GUIDED to the first point's altitude when the copter is on the ground (no RC needed), then switches to AUTO. The current point is highlighted in green, and the ground station reports each point reached. The Speed field becomes a `DO_CHANGE_SPEED` item at the start of the mission. To stop a mission, press Land, RTL, or choose another mode. **⬆ Upload** only uploads (e.g. to check it in QGroundControl).

Uploaded mission: home, `NAV_TAKEOFF` (copter), `DO_CHANGE_SPEED`, one `NAV_WAYPOINT` per point (altitude relative to home), then `NAV_RETURN_TO_LAUNCH` or `NAV_LAND`. Tested against a simulated ArduCopter only, not yet on the real drone.

### Joystick (manual control)

The **🎮 Joystick** button enables manual control. Commands are sent as MAVLink `MANUAL_CONTROL`, 20 times a second.

| Input | Left | Right |
|---|---|---|
| On-screen sticks (mouse/touch) | Throttle + yaw | Pitch + roll |
| Keyboard | W/S throttle · A/D yaw | Arrows: pitch/roll |
| Gamepad (Xbox/PS over USB or Bluetooth) | Left stick | Right stick |

- On the keyboard each key gives half deflection; hold Shift for full.
- **Copter throttle** works like an RC transmitter's: it starts at 0 (in the middle if the copter is already flying), stays where you leave it and goes back to 0 on disarm. W/S and the gamepad's left stick move it up and down gradually; dragging the on-screen stick moves it relative to where it was. In ALT_HOLD, LOITER and POSHOLD 50% means "hold altitude"; ALT_HOLD or LOITER are much easier to fly than STABILIZE.
- **Rover:** the left stick is throttle forward/back (middle = stop) and the right stick is steering. Use MANUAL or ACRO.
- When the joystick is turned off, or the link drops, the controller returns to the RC transmitter after `RC_OVERRIDE_TIME` (default 3 seconds).
- The joystick turns itself off if the controller's heartbeat stops.

### Video

- **Quality:** 480p, 720p (30/60 fps) or 1080p, changed from the ground station in flight (the stream restarts for a second).
- **Bitrate:** *Auto* (default) lowers the bitrate by 30% when frames are lost and raises it slowly while the link is clean; or pick a fixed value. When the network is too slow the phone drops whole frames instead of building delay.
- **Latency:** the ground station measures the delay from the phone's camera to the screen (shown next to VID at the top, and under Video).
- **⏺ Record on the phone:** saves the stream (same quality as sent) to an MP4 in the phone's *Movies/RoboLink* folder, with the rotation set in the ground station.

### Camera and object detection

- **Camera:** switch between the phone's back and front cameras, zoom (slider, quick buttons, or mouse wheel over the video) and torch. Video rotation is set per camera.
- **🤖 Object detection:** runs on the phone itself (MediaPipe EfficientDet-Lite0, 80 COCO classes: person, car, dog…), about 8 times a second, on the phone's GPU when possible (CPU otherwise), and the ground station draws the boxes over the video. Off by default because it heats the phone.

### Precision landing (ArUco marker)

The phone looks for an [ArUco](https://docs.opencv.org/4.x/d5/dae/tutorial_aruco_detection.html) marker (dictionary 4x4_50) in the camera image and sends its direction and distance to the flight controller (`LANDING_TARGET`) about 15 times a second. In LAND, and in the landing at the end of RTL, ArduPilot steers onto the marker while it descends. It runs on the phone, so it still works if the WiFi link drops and the failsafe triggers RTL.

1. **Camera facing down.** Mount the phone so one of its cameras looks straight down, and select that camera in the ground station.
2. **Rotation:** set the camera's Rotation so the drone's nose is at the top of the video. The phone uses it to know which way is forward.
3. **Marker:** in the ground station turn on **🎯 Precision landing**, choose the marker ID (0–49, or -1 for any) and the size of its black square, then **🖨 Print marker**. Print at 100% ("Actual size"), measure the black square and correct the size if needed. Glue it flat; matte paper avoids glare. A 20 cm marker is found from roughly 6–10 m with the 720p analysis stream; larger markers from higher up.
4. **Flight controller** (ArduPilot only; the ground station checks the first two and warns if they're wrong):
   - `PLND_ENABLED = 1`, `PLND_TYPE = 1` (companion computer), then reboot.
   - `PLND_YAW_ALIGN = 0` (the rotation is already applied by the phone), `PLND_LAG ≈ 0.1` (camera to controller delay).
   - A downward rangefinder improves it a lot; without one the distance comes from the marker's size.
   - GPS is still needed: the drone gets near the marker by GPS, the marker gives the last metres.
5. **Land:** fly over the marker and press **🛬 Land** (or RTL with the marker at home). The video shows a green frame around the marker and a line from the image centre (straight down) to it.

Bench test without propellers: hold the marker under the drone and check in the ground station that it says "Marker locked" and the LANDING_TARGET count grows.

## Hardware

- **Pixel 6 → controller:** a USB-C to USB cable (Micro-USB or USB-C, depending on the controller) that supports OTG. Pixhawk/Cube/Matek/SpeedyBee boards with ArduPilot are detected automatically. A USB-UART adapter (FTDI/CP2102/CH340) to a TELEM port also works: set the app's Baud to match `SERIALx_BAUD`, and `SERIALx_PROTOCOL` to 2.
- **Power:** in OTG mode the phone does not charge, and if the controller is on USB only, the phone powers it. For long flights use a USB-C hub with PD passthrough fed from a 5V BEC.
- **Heat:** continuous video encoding heats the Pixel 6's Tensor chip. The ground station shows the phone's temperature (red above 45°C). 720p30 at 2.5 Mbps is recommended, with airflow and no case.
- **Battery saver:** the app asks to be excluded from Android's battery optimisation, so Android doesn't stop it in the background during a flight. Allow it.
- **Mounting:** mount the phone in landscape with the camera facing forward, away from the GPS/compass. If the image is upside down or sideways, fix the rotation in the ground station.

## Network

The robot app sends to the ground station's IP address (default UDP port 5600), and the ground station replies to the same address.

- **Nearby WiFi (simplest):** put both devices on the same WiFi, or turn on a hotspot on the ground phone and connect the Pixel 6 to it.
- **4G/5G for long range:** the two devices cannot reach each other directly over cellular. Install [Tailscale](https://tailscale.com) (free) on both and enter the ground station's Tailscale address (`100.x.x.x`) on the robot.

## Recommended ArduPilot settings

- `SERIAL0_PROTOCOL = 2` (USB, MAVLink2, default)
- `SYSID_MYGCS = 255` (default; the ground station sends its heartbeat and joystick as 255)
- **Link-loss failsafe:** `FS_GCS_ENABLE = 1` (copter: RTL), or `FS_GCS_ENABLE = 1` + `FS_ACTION` on a rover. **Required before flying over 4G.**
- The controller needs its own GPS for position and RTL. The phone's GPS is only shown on the map (blue dot) and is not used for navigation.

## Code layout

```
app/src/main/java/com/robolink/
  link/      Protocol.kt (UDP protocol), UdpLink.kt (priority queues), LinkAuth.kt (link key)
  air/       AirService.kt (foreground service), FcSerial.kt (USB), VideoStreamer.kt (Camera2 + H.264),
             Recorder.kt (MP4), Detector.kt (AI), MarkerLander.kt + MarkerGeometry.kt (precision landing),
             PhoneLocation.kt
  link/MavOut.kt  the MAVLink messages the phone writes itself (LANDING_TARGET)
  ui/        the app's screen
app/src/test/  unit tests (link key, packet layout, LANDING_TARGET, marker geometry)
ground-station/
  gcs.py     UDP <-> WebSocket bridge, link key, MAVLink forwarding to QGroundControl
  index.html the browser ground station
tools/check_protocol.py  checks the three protocol implementations agree
```

## ⚠️ Safety

This has not been flight-tested. Test on the bench without propellers first, and make sure all failsafes are set on the controller. Always keep an RC transmitter as a backup.

## Ideas

- Follow a detected person or vehicle (AI)
- Fly-to for PX4 (`DO_REPOSITION`)
