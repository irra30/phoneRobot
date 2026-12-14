# RoboLink – an Android phone as a companion computer for a drone / ground robot

One app with two modes (the app's own UI is in Hebrew):

| Mode | Where | What it does |
|---|---|---|
| **Robot** (מצב רובוט) | Pixel 6 on the vehicle, connected to the flight controller over USB-C | Relays MAVLink to and from the controller, streams H.264 video from the camera, and sends the phone's GPS position, battery and temperature. Optional on-phone object detection |
| **Ground** (מצב תחנת קרקע) | Android phone/tablet in hand | Full-screen video, artificial horizon, OpenStreetMap map with track, flight mode, battery, GPS, controller messages and commands: ARM/DISARM, mode change, RTL, LAND/HOLD |

There is also a browser ground station for a computer (`ground-station/`, see below) with the joystick, camera control and object-detection overlay.

```
[ArduPilot/PX4 controller] --USB-C OTG-- [Pixel 6: robot mode] ==UDP (WiFi / 4G+VPN)==> [ground station]
                                            camera + GPS
```

## Building the APK on GitHub (no local dev environment)

Every push to the repository builds a new APK in GitHub Actions (**Build APK**, about 5 minutes). You can also run it by hand: Actions → Build APK → Run workflow.

1. When the run finishes green, open it and download **RoboLink-apk** under **Artifacts** (a zip with the APK inside).
2. Copy the APK to the phone and install it (allow installing from unknown sources).

- **Version:** each build is numbered from the Actions run number (`#8` = version `1.8`). The app shows it on its home screen, and the computer ground station shows which version the phone is running.
- **Signing:** to install new builds over the old app, add two repository secrets (Settings → Secrets and variables → Actions): `ROBOLINK_KEYSTORE_B64` (base64 of a PKCS12 keystore with alias `robolink`) and `ROBOLINK_KEYSTORE_PASSWORD`. Without them every build is signed with a random key, and you must uninstall the app before installing a new build.

## Ground station on a computer (Mac / Windows / Linux)

The `ground-station` folder has a ground station that runs in the browser. It needs only Python 3, nothing else to install.

```
cd ground-station
python3 gcs.py
```

Chrome opens `http://localhost:8080` with video, map, artificial horizon, telemetry, phone status and commands. The page shows the computer's IP addresses: enter one of them in the phone, in robot mode, as the ground station IP (port 5600).

- You can test without a flight controller: video, phone GPS, battery and temperature work, and the controller shows as "not connected".
- The page must be opened through `localhost`, because video decoding (WebCodecs) does not work from an IP address. Chrome is recommended.
- If macOS asks whether Python may accept incoming connections, allow it.

### Takeoff and landing (copter)

- **🛫 Takeoff** climbs to the altitude in the "Takeoff to … m" field (default 5 m, remembered). On ArduPilot it switches to GUIDED, arms, and sends `MAV_CMD_NAV_TAKEOFF`; if any step fails (e.g. a PreArm check) it stops and shows why. It needs a 3D GPS fix. After takeoff the copter hovers in GUIDED.
- **🛬 Land** switches to LAND and the copter lands where it is (on a rover this button is HOLD).
- RTL returns home and lands there.

### Joystick (manual control)

The **🎮 Joystick** button enables manual control. Commands are sent as MAVLink `MANUAL_CONTROL`, 20 times a second.

| Input | Left | Right |
|---|---|---|
| On-screen sticks (mouse/touch) | Throttle + yaw | Pitch + roll |
| Keyboard | W/S throttle · A/D yaw | Arrows: pitch/roll |
| Gamepad (Xbox/PS over USB or Bluetooth) | Left stick | Right stick |

- On the keyboard each key gives half deflection; hold Shift for full.
- **Copter:** the left throttle stick springs back to the middle (500). In ALT_HOLD, LOITER and POSHOLD the middle means "hold altitude". **Do not fly STABILIZE from the joystick**: there the middle is 50% throttle.
- **Rover:** the left stick is throttle forward/back (middle = stop) and the right stick is steering. Use MANUAL or ACRO.
- When the joystick is turned off, or the link drops, the controller returns to the RC transmitter after `RC_OVERRIDE_TIME` (default 3 seconds).
- The joystick turns itself off if the controller's heartbeat stops.

### Camera and object detection

- **Camera:** switch between the phone's back and front cameras, zoom (slider, quick buttons, or mouse wheel over the video) and torch. Video rotation is set per camera.
- **🤖 Object detection:** runs on the phone itself (MediaPipe EfficientDet-Lite0, 80 COCO classes: person, car, dog…), about 8 times a second, and the ground station draws the boxes over the video. Off by default because it heats the phone.

## Hardware

- **Pixel 6 → controller:** a USB-C to USB cable (Micro-USB or USB-C, depending on the controller) that supports OTG. Pixhawk/Cube/Matek/SpeedyBee boards with ArduPilot are detected automatically. A USB-UART adapter (FTDI/CP2102/CH340) to a TELEM port also works: set the app's Baud to match `SERIALx_BAUD`, and `SERIALx_PROTOCOL` to 2.
- **Power:** in OTG mode the phone does not charge, and if the controller is on USB only, the phone powers it. For long flights use a USB-C hub with PD passthrough fed from a 5V BEC.
- **Heat:** continuous video encoding heats the Pixel 6's Tensor chip. The ground station shows the phone's temperature (red above 45°C). 720p30 at 2.5 Mbps is recommended, with airflow and no case.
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
  mavlink/   Mavlink.kt (MAVLink v1/v2 parser/encoder), VehicleState.kt (vehicle state + flight modes)
  link/      Protocol.kt (UDP protocol), UdpLink.kt
  air/       AirService.kt (foreground service), FcSerial.kt (USB), VideoStreamer.kt (Camera2 + H.264), Detector.kt (AI), PhoneLocation.kt
  ground/    GroundViewModel.kt (telemetry + commands), VideoReceiver.kt (reassembly + decoding)
  ui/        Compose screens, artificial horizon, map
ground-station/
  gcs.py     UDP <-> WebSocket bridge
  index.html the browser ground station
```

## ⚠️ Safety

This has not been flight-tested. Test on the bench without propellers first, and make sure all failsafes are set on the controller. Always keep an RC transmitter as a backup.

## Ideas

- Fly to a point by clicking on the map (GUIDED)
- Forward MAVLink to QGroundControl on a computer at the same time
- Change video quality from the ground station in flight
- Joystick, camera control and AI overlay in the Android ground mode
