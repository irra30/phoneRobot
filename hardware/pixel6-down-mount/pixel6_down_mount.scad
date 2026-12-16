// RoboLink - Pixel 6 mount for a 7" quad: hangs 20 mm under the frame (room for the ESC) on
// 4 rubber dampers, camera looking straight down (precision landing). Printed parts:
//   plate  - 4 tapered posts bolt to the FC/ESC stack (30.5 mm), curved arms carry the dampers
//   cradle - holds the phone screen-up / camera-down; it slides in from the rear (USB-C side)
//   gate   - bar across the rear end (2x M3x10); its corner teeth stop the phone sliding out,
//            the middle stays free for the USB-C plug
//   leg    - print 4; screwed under the arm ends (M3x12), they keep the camera off the ground
// Units: mm. Axes: +X = the drone's nose = the phone's top edge, Z up, z = 0 = frame bottom.
// Render one part: set `part`, F6, then File > Export > STL.

part = "assembly"; // "assembly", "plate", "cradle", "gate", "leg", "print"

/* [Frame] */
spacer_h  = 20;     // frame bottom to plate top: the ESC under the frame lives in this gap
stack     = 30.5;   // FC/ESC stack hole spacing (20 for a 20x20 stack)
cg_offset = 0;      // move the phone forward (+) / back (-) onto the centre of gravity

/* [Phone - measure yours, no case] */
phone_l = 158.6;
phone_w = 74.8;
phone_t = 8.9;
clr     = 0.8;
clr_t   = 0.6;
cam_from = 6;       // camera bar (visor) zone from the phone's top edge
cam_to   = 48;

/* [Cradle] */
wall    = 2.4;
floor_t = 2.4;
lip     = 2.2;
lip_t   = 1.6;
tab_t   = 4;
corner  = 5;

/* [Dampers: M3 rubber isolators, male-male, ~9 x 10 mm] */
damper_h = 10;
damper_x = 55;

/* [Legs] */
leg_clear = 10;     // the camera stays this far above the ground

$fn = 56;
eps = 0.01;
m3 = 3.4;           // M3 clearance hole
m3_tap = 2.8;       // M3 screwed straight into the print

// derived
pl = phone_l + clr;
pw = phone_w + clr;
ph = phone_t + clr_t;
cw = pw + 2 * wall;
ch = floor_t + ph + lip_t;
dy = cw / 2 + 5.5;                  // damper y
ly = dy + 16;                       // leg y
plate_t = 4;
plate_top = -spacer_h;
cradle_top = plate_top - plate_t - damper_h;
leg_len = damper_h + ch + leg_clear;

// ---------- helpers ----------
module rrect(x0, y0, x1, y1, r) {
    translate([x0 + r, y0 + r]) offset(r = r) square([x1 - x0 - 2 * r, y1 - y0 - 2 * r]);
}
module stadium_y(x0, x1, z0, z1, depth) {   // rounded slot through a wall along Y
    r = (z1 - z0) / 2;
    hull() for (x = [x0 + r, x1 - r]) translate([x, 0, z0 + r]) rotate([90, 0, 0]) cylinder(r = r, h = depth, center = true);
}

// ---------- plate ----------
function post(sx, sy) = [sx * stack / 2, sy * stack / 2];
function dmp(sx, sy) = [cg_offset + sx * damper_x, sy * dy];
function legp(sx, sy) = [cg_offset + sx * damper_x, sy * ly];

module plate2d() {
    // ring around the stack, open in the middle for the ESC's airflow
    difference() {
        rrect(-stack / 2 - 7, -stack / 2 - 7, stack / 2 + 7, stack / 2 + 7, 9);
        rrect(-stack / 2 + 6, -stack / 2 + 6, stack / 2 - 6, stack / 2 - 6, 5);
    }
    // curved, tapering arms: post -> damper -> leg
    for (sx = [-1, 1], sy = [-1, 1]) {
        p = post(sx, sy); d = dmp(sx, sy); l = legp(sx, sy);
        m = [(p[0] + d[0]) / 2 + sx * 4, (p[1] + d[1]) / 2 + sy * 6];
        hull() { translate(p) circle(d = 13); translate(m) circle(d = 11); }
        hull() { translate(m) circle(d = 11); translate(d) circle(d = 17); }
        hull() { translate(d) circle(d = 17); translate(l) circle(d = 15); }
    }
}

module plate() {
    difference() {
        union() {
            linear_extrude(plate_t - 0.8) plate2d();
            translate([0, 0, plate_t - 0.8 - eps]) linear_extrude(0.8 + eps) offset(delta = -0.8) plate2d();
            // tapered posts up to the frame
            for (sx = [-1, 1], sy = [-1, 1]) translate(post(sx, sy)) cylinder(d1 = 12, d2 = 7.5, h = plate_t + spacer_h);
        }
        for (sx = [-1, 1], sy = [-1, 1]) {
            translate([each post(sx, sy), -1]) cylinder(d = m3, h = plate_t + spacer_h + 2);
            translate([each dmp(sx, sy), -1]) cylinder(d = m3, h = plate_t + 2);
            translate([each legp(sx, sy), -1]) cylinder(d = m3, h = plate_t + 2);
        }
    }
}

// ---------- leg (print 4) ----------
module leg() {
    // z = 0 is the plate's underside
    difference() {
        union() {
            translate([0, 0, -3]) cylinder(d = 15, h = 3);
            hull() {
                translate([0, 0, -3.5]) cylinder(d = 11, h = 0.5);
                translate([0, 0, -leg_len + 4.5]) sphere(d = 9);
            }
        }
        translate([0, 0, -12]) cylinder(d = m3_tap, h = 13);
    }
}

// ---------- cradle ----------
module cradle2d() { rrect(-pl / 2, -cw / 2, pl / 2 + wall, cw / 2, corner); }

module hexes(x0, x1, y0, y1, d = 9, gap = 2.2) {
    dx = d * cos(30) + gap;
    dyy = dx * cos(30);
    intersection() {
        translate([0, 0, -1]) linear_extrude(floor_t + 2) rrect(x0, y0, x1, y1, 4);
        for (i = [-2 : 30], j = [-1 : 12])
            translate([x0 + i * dx + (j % 2) * dx / 2, y0 + j * dyy, -1]) rotate([0, 0, 30]) cylinder(d = d, h = floor_t + 2, $fn = 6);
    }
}

module cradle_tab(x, sy) {
    yw = sy > 0 ? cw / 2 - wall : -cw / 2;
    hull() {
        translate([x, sy * dy, ch - tab_t]) cylinder(d = 15, h = tab_t);
        translate([x - 9, yw, ch - tab_t]) cube([18, wall, tab_t]);
        translate([x - 6, yw, 0]) cube([12, wall, eps]);   // sloped gusset: prints without supports
    }
}

module cradle() {
    difference() {
        union() {
            // body with chamfered bottom and top edges
            hull() {
                translate([0, 0, 1.2]) linear_extrude(ch - 2) cradle2d();
                linear_extrude(1.2 + eps) offset(delta = -1.2) cradle2d();
                translate([0, 0, ch - 0.8]) linear_extrude(0.8) offset(delta = -0.6) cradle2d();
            }
            for (sx = [-1, 1], sy = [-1, 1]) cradle_tab(cg_offset + sx * damper_x, sy);
            // rear screw bosses for the gate
            for (sy = [-1, 1]) hull() {
                translate([-pl / 2 + 4, sy * (cw / 2 + 1.5), 0]) cylinder(d = 8, h = ch);
                translate([-pl / 2, sy > 0 ? cw / 2 - wall : -cw / 2, 0]) cube([12, wall, ch]);
            }
        }
        // phone pocket, open at the rear
        translate([-pl / 2 - 10, -pw / 2, floor_t]) cube([pl + 10, pw, ph]);
        // open top over the screen: lips stay over the long edges and the front
        translate([-pl / 2 - 10, -pw / 2 + lip, floor_t]) cube([pl + 10 - lip, pw - 2 * lip, ch]);
        // camera window, full width (the Pixel 6 visor runs edge to edge)
        translate([pl / 2 - cam_to, -pw / 2, -1]) cube([cam_to - cam_from, pw, floor_t + 2]);
        // honeycomb cooling floor
        hexes(-pl / 2 + 9, pl / 2 - cam_to - 7, -pw / 2 + 8, pw / 2 - 8);
        // side windows: also keep the side buttons free
        for (sy = [-1, 1]) translate([0, sy * (cw / 2 - wall / 2), 0]) {
            stadium_y(pl / 2 - 98, pl / 2 - 26, floor_t + 2.2, floor_t + ph - 1.2, wall + 2);
            stadium_y(-pl / 2 + 18, pl / 2 - 108, floor_t + 2.2, floor_t + ph - 1.2, wall + 2);
        }
        // damper holes and room underneath for the nut and a wrench
        for (sx = [-1, 1], sy = [-1, 1]) translate([cg_offset + sx * damper_x, sy * dy, 0]) {
            translate([0, 0, -1]) cylinder(d = m3, h = ch + 2);
            translate([0, 0, -1]) cylinder(d = 9, h = ch - tab_t + 1);
        }
        // gate screw holes
        for (sy = [-1, 1]) translate([-pl / 2 + 4, sy * (cw / 2 + 1.5), floor_t]) cylinder(d = m3_tap, h = ch);
    }
}

// ---------- gate ----------
module gate() {
    // cradle coordinates; lies on the rear end (z = ch)
    difference() {
        union() {
            hull() for (sy = [-1, 1]) translate([-pl / 2 + 4, sy * (cw / 2 + 1.5), ch]) cylinder(d = 10, h = 3);
            for (sy = [-1, 1]) translate([-pl / 2 - 2.8, sy > 0 ? pw / 2 - 11 : -pw / 2, floor_t + 2])
                cube([2.8 + 4, 11, ch - floor_t - 2 + eps]);
        }
        for (sy = [-1, 1]) translate([-pl / 2 + 4, sy * (cw / 2 + 1.5), ch - 1]) cylinder(d = m3, h = 5);
        translate([-pl / 2 + 4, 0, ch + 3 - 0.6]) linear_extrude(1) rotate([0, 0, 90])
            text("ROBOLINK", size = 4.2, halign = "center", valign = "center", font = "Liberation Sans:style=Bold");
        // the teeth stay behind the phone, not inside the pocket
        translate([-pl / 2 + 0.2, -pw / 2, floor_t]) cube([20, pw, ph]);
    }
}

// ---------- reference phone ----------
module phone() {
    color("dimgray") translate([-phone_l / 2, -phone_w / 2, 0])
        linear_extrude(phone_t) rrect(0, 0, phone_l, phone_w, 8);
    color("black") translate([phone_l / 2 - cam_to + 4, -phone_w / 2 + 1, -3]) cube([cam_to - cam_from - 8, phone_w - 2, 3]);
}

module assembly() {
    color("coral") translate([0, 0, plate_top - plate_t]) plate();
    for (sx = [-1, 1], sy = [-1, 1]) color("coral") translate([each legp(sx, sy), plate_top - plate_t]) leg();
    for (sx = [-1, 1], sy = [-1, 1]) color("#333") translate([each dmp(sx, sy), cradle_top]) cylinder(d = 9, h = damper_h);
    color("mediumseagreen") translate([0, 0, cradle_top - ch]) cradle();
    color("seagreen") translate([0, 0, cradle_top - ch]) gate();
    translate([pl / 2 - phone_l / 2 - clr / 2, 0, cradle_top - ch + floor_t]) phone();
    %translate([-60, -30, 0]) cube([120, 60, 3]);                     // frame bottom plate
    %translate([-18, -18, -8]) cube([36, 36, 8]);                     // ESC under the frame
}

if (part == "assembly") assembly();
if (part == "plate")  plate();                                                    // bottom on the bed, posts up
if (part == "cradle") cradle();                                                   // floor on the bed
if (part == "gate")   translate([0, 0, ch + 3]) rotate([180, 0, 0]) gate();       // top face on the bed, teeth up
if (part == "leg")    rotate([180, 0, 0]) leg();                                  // pad on the bed
if (part == "print") {
    translate([0, -80, 0]) plate();
    translate([0, 75, 0]) cradle();
    translate([150, 0, ch + 3]) rotate([180, 0, 0]) gate();
    for (i = [0 : 3]) translate([110 + i * 20, -150, 0]) rotate([180, 0, 0]) leg();
}
