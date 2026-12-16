# Pixel 6 down-looking mount (7" quad)

Holds the robot phone under the frame, camera straight down, for RoboLink's precision landing. The whole mount hangs 20 mm below the frame so an ESC mounted under the bottom plate fits in between, and the phone sits on 4 rubber dampers.

Model: [`pixel6_down_mount.scad`](pixel6_down_mount.scad) (OpenSCAD, free). Every size is a parameter at the top of the file. To make STLs, set `part` to `plate`, `cradle`, `gate` or `leg`, press F6, then File › Export › STL.

> Not printed or test-fitted yet. Before printing, measure your phone (no case) and the camera bar position (`cam_from` / `cam_to`, mm from the phone's top edge), and check that the ESC plus its wires fit in the 20 mm gap (`spacer_h`).

## Printed parts

| Part | Qty | Orientation | Notes |
|---|---|---|---|
| plate | 1 | flat side down, posts up | 4 tapered 20 mm posts to the stack, curved arms to the dampers |
| cradle | 1 | floor down | honeycomb floor, side windows (also keep the power/volume buttons free) |
| gate | 1 | flat top down, teeth up | debossed RoboLink logo |
| leg | 4 | pad down | |

PETG recommended (heat from the phone and the sun; PLA softens around 55°C). 0.2 mm layers, 4 walls, 30–40% gyroid infill. No supports needed: the sloped gussets under the damper tabs are about 35° from horizontal, so turn on cooling.

## Hardware

| Item | Qty | Use |
|---|---|---|
| M3 rubber vibration isolator, male–male, about Ø9 × 10 mm (soft, ~40 Shore A) | 4 | plate ↔ cradle |
| M3 nylock nut | 8 | both ends of the dampers |
| M3 screw, long enough to go through the post (24 mm) and into the stack: typically M3×35–40 | 4 | plate posts → FC/ESC stack (replaces the stack's bottom screws) |
| M3×12 screw | 4 | legs (screwed into the leg from the plate's top side) |
| M3×10 screw | 2 | gate |
| Zip tie or cord | 1 | safety tether from the cradle to the frame |

## Assembly

1. Screw the dampers into the plate (nuts on the top side; there is room in the 20 mm gap) and into the cradle tabs (nut from below, through the hole under each tab).
2. Screw the plate's posts to the stack with the long screws. `cg_offset` moves the phone forward or back if the drone is nose- or tail-heavy.
3. Screw on the legs.
4. Slide the phone in from the rear, screen up, top of the phone forward, and screw on the gate. Plug in the USB-C OTG cable between the gate's teeth (a 90° plug is neatest).
5. Tie the safety tether.
6. In the RoboLink ground station, select the back camera and set Rotation so the nose is at the top of the video.

## Numbers

- Height below the frame: 20 (gap) + 4 (plate) + 10 (dampers) + 13.4 (cradle) + 10 (ground clearance) = about 57 mm, so the drone stands on the legs.
- Printed parts about 90–110 g; with the phone (207 g) about 310 g.
