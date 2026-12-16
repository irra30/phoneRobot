"""
Per-run log of the RoboLink ground station (standard library only).

Every start of gcs.py makes a folder logs/<date>_<time>/ with:
  events.log   what happened, in plain text: link to the phone, flight controller, arm/disarm, mode
               changes, the flight controller's messages (STATUSTEXT), commands sent and their
               results, phone warnings, and the ground station page's own messages
  flight.tlog  all MAVLink in both directions, in the standard .tlog format (8-byte big-endian
               microsecond timestamp before each packet): QGroundControl, Mission Planner and
               MAVExplorer can replay and graph it
  status.csv   one row a second: link, phone (GPS, battery, temperature, video) and vehicle
               (mode, armed, altitude, speed, battery, GPS)
"""
import csv
import os
import struct
import time

# CRC extras of the messages that are decoded here (all others go to the .tlog unchecked)
CRC_EXTRA = {0: 50, 1: 124, 24: 24, 30: 39, 33: 104, 44: 221, 47: 153, 74: 20, 76: 152, 77: 143, 86: 5, 253: 83}

COPTER = {0: 'STABILIZE', 1: 'ACRO', 2: 'ALT_HOLD', 3: 'AUTO', 4: 'GUIDED', 5: 'LOITER', 6: 'RTL', 7: 'CIRCLE', 9: 'LAND',
          16: 'POSHOLD', 17: 'BRAKE', 21: 'SMART_RTL'}
ROVER = {0: 'MANUAL', 1: 'ACRO', 3: 'STEERING', 4: 'HOLD', 5: 'LOITER', 6: 'FOLLOW', 10: 'AUTO', 11: 'RTL', 12: 'SMART_RTL', 15: 'GUIDED'}
PLANE = {0: 'MANUAL', 2: 'STABILIZE', 5: 'FBWA', 6: 'FBWB', 7: 'CRUISE', 10: 'AUTO', 11: 'RTL', 12: 'LOITER', 15: 'GUIDED',
         18: 'QHOVER', 19: 'QLOITER', 20: 'QLAND', 21: 'QRTL'}
PX4 = {(1, 0): 'MANUAL', (7, 0): 'STABILIZED', (2, 0): 'ALTITUDE', (3, 0): 'POSITION', (4, 3): 'HOLD', (4, 4): 'MISSION',
       (4, 5): 'RETURN', (4, 6): 'LAND', (4, 2): 'TAKEOFF'}
COMMANDS = {400: 'arm/disarm', 176: 'set mode', 22: 'takeoff', 21: 'land', 20: 'RTL', 178: 'change speed', 512: 'request message',
            511: 'set message interval', 246: 'reboot'}
ACK = {0: 'accepted', 1: 'temporarily rejected', 2: 'denied', 3: 'unsupported', 4: 'failed', 5: 'in progress', 6: 'cancelled'}
SEVERITY = ['EMERGENCY', 'ALERT', 'CRITICAL', 'ERROR', 'WARNING', 'NOTICE', 'INFO', 'DEBUG']
GPS_FIX = {0: 'no GPS', 1: 'no fix', 2: '2D', 3: '3D', 4: 'DGPS', 5: 'RTK float', 6: 'RTK fixed'}

# app packet types (link/Protocol.kt)
T_MAV, T_VIDEO, T_STATUS = 1, 2, 3


def x25(data, crc=0xFFFF):
    for b in data:
        t = b ^ (crc & 0xFF)
        t = (t ^ (t << 4)) & 0xFF
        crc = ((crc >> 8) ^ (t << 8) ^ (t << 3) ^ (t >> 4)) & 0xFFFF
    return crc


class MavSplitter:
    """Cuts a MAVLink byte stream (arbitrary chunks) into whole v1/v2 packets."""

    def __init__(self):
        self.buf = b""

    def feed(self, data):
        b = self.buf + data
        out = []
        i = 0
        while True:
            while i < len(b) and b[i] not in (0xFE, 0xFD):
                i += 1
            if len(b) - i < 8:
                break
            v2 = b[i] == 0xFD
            hdr = 10 if v2 else 6
            if v2 and b[i + 2] & ~1:          # unknown incompatibility flags: not a real start
                i += 1
                continue
            n = b[i + 1]
            total = hdr + n + 2 + (13 if v2 and b[i + 2] & 1 else 0)
            if len(b) - i < total:
                break
            mid = int.from_bytes(b[i + 7:i + 10], "little") if v2 else b[i + 5]
            ex = CRC_EXTRA.get(mid)
            if ex is not None:
                crc = x25(bytes([ex]), x25(b[i + 1:i + hdr + n]))
                if crc != b[i + hdr + n] | (b[i + hdr + n + 1] << 8):
                    i += 1
                    continue
            out.append(b[i:i + total])
            i += total
        self.buf = b[i:][-4096:]
        return out


def parse(frame):
    """-> (sysid, compid, msgid, payload zero-padded to 255 bytes)"""
    if frame[0] == 0xFD:
        n = frame[1]
        return frame[5], frame[6], int.from_bytes(frame[7:10], "little"), frame[10:10 + n] + bytes(255 - n)
    n = frame[1]
    return frame[3], frame[4], frame[5], frame[6:6 + n] + bytes(255 - n)


class Vehicle:
    def __init__(self):
        self.sys = None
        self.comp = None
        self.hb = 0.0
        self.type = self.ap = 0
        self.armed = None
        self.custom = None
        self.alt = self.lat = self.lon = self.hdg = 0.0
        self.gs = self.climb = self.thr = 0.0
        self.bat_v = 0.0
        self.bat_pct = -1
        self.fix = None
        self.sats = 0

    def mode_name(self):
        if self.custom is None:
            return ""
        if self.ap == 12:
            return PX4.get(((self.custom >> 16) & 255, (self.custom >> 24) & 255), f"PX4 {self.custom}")
        table = ROVER if self.type in (10, 11) else PLANE if self.type in (1, 16, 19, 20, 21, 22, 23, 24, 25) else COPTER
        return table.get(self.custom, f"MODE {self.custom}")


class SessionLog:
    def __init__(self, root, info=""):
        self.dir = os.path.join(root, time.strftime("%Y-%m-%d_%H-%M-%S"))
        os.makedirs(self.dir, exist_ok=True)
        self.events = open(os.path.join(self.dir, "events.log"), "a", encoding="utf-8", buffering=1)
        self.status_f = open(os.path.join(self.dir, "status.csv"), "w", newline="", encoding="utf-8")
        self.status = csv.writer(self.status_f)
        self.status.writerow([
            "time", "link", "robot", "rx_kbps", "video_kbps", "mav_rx_Bps", "browsers",
            "phone_lat", "phone_lon", "phone_acc_m", "phone_batt_pct", "phone_temp_c", "phone_thermal",
            "phone_fc", "phone_video", "phone_fps", "phone_kbps",
            "fc_mode", "fc_armed", "fc_alt_m", "fc_gs_mps", "fc_climb_mps", "fc_thr_pct", "fc_bat_v", "fc_bat_pct",
            "fc_gps", "fc_sats", "fc_lat", "fc_lon", "fc_hdg"])
        self.tlog = None
        self.split_in = MavSplitter()
        self.split_out = MavSplitter()
        self.v = Vehicle()
        self.phone = None
        self.phone_at = 0.0
        self.last_rx = 0.0
        self.link_ok = False
        self.addr = None
        self.bytes = {"all": 0, T_VIDEO: 0, T_MAV: 0}
        self.frames = 0
        self.event("RoboLink ground station started" + (f" ({info})" if info else ""))

    # ---- writing ----
    def event(self, text, source="gcs"):
        t = time.time()
        stamp = time.strftime("%H:%M:%S", time.localtime(t)) + f".{int(t * 1000) % 1000:03d}"
        self.events.write(f"{stamp}  [{source}] {text}\n")

    def _tlog(self, frame):
        if self.tlog is None:
            self.tlog = open(os.path.join(self.dir, "flight.tlog"), "ab")
        self.tlog.write(struct.pack(">Q", time.time_ns() // 1000) + frame)
        self.frames += 1

    # ---- from the robot phone ----
    def robot_packet(self, pkt, addr):
        now = time.monotonic()
        self.bytes["all"] += len(pkt)
        if addr != self.addr:
            self.event(f"robot phone at {addr[0]}:{addr[1]}" + (" (address changed)" if self.addr else ""))
            self.addr = addr
        if not self.link_ok:
            self.event("link to the phone " + ("restored" if self.last_rx else "up"))
            self.link_ok = True
        self.last_rx = now
        t = pkt[1]
        if t in self.bytes:
            self.bytes[t] += len(pkt)
        if t == T_MAV:
            for f in self.split_in.feed(pkt[2:]):
                self._tlog(f)
                self._from_fc(f, now)
        elif t == T_STATUS:
            self._phone_status(pkt[2:], now)

    def _phone_status(self, b, now):
        if len(b) < 61:
            return
        lat, lon, alt, spd, brg, acc = struct.unpack(">ddffff", b[:32])
        fix, batt = b[32], struct.unpack(">b", b[33:34])[0]
        temp = struct.unpack(">f", b[34:38])[0]
        thermal, fc, video = struct.unpack(">b", b[38:39])[0], b[39], b[40]
        w, h, fps, kbps, _rx = struct.unpack(">HHfiq", b[41:61])
        ver = struct.unpack(">i", b[61:65])[0] if len(b) >= 65 else 0
        p = dict(lat=lat, lon=lon, acc=acc, fix=fix, batt=batt, temp=temp, thermal=thermal, fc=fc, video=video,
                 w=w, h=h, fps=fps, kbps=kbps, ver=ver)
        old = self.phone
        if old is None:
            self.event(f"phone app version 1.{ver}" if ver else "phone app (old version, no version number)")
        if old is None or old["fc"] != fc:
            self.event("phone: flight controller " + ("connected" if fc else "NOT connected"))
        if old is None or old["video"] != video:
            self.event(f"phone: video {'on' if video else 'off'}" + (f" {w}x{h}" if video else ""))
        if old is None or old["fix"] != fix:
            self.event(f"phone GPS: {'fix' if fix else 'no fix'}")
        if old is not None and thermal >= 3 > old["thermal"]:
            self.event(f"phone WARNING: thermal status {thermal} (severe), {temp:.0f}°C")
        for lim in (20, 10):
            if old is not None and 0 <= batt <= lim < old["batt"]:
                self.event(f"phone WARNING: battery {batt}%")
        self.phone = p
        self.phone_at = now

    def _from_fc(self, f, now):
        sysid, comp, mid, d = parse(f)
        v = self.v
        if mid == 0:
            custom, typ, ap, base, _st = struct.unpack("<IBBBB", d[:8])
            if ap == 8 or typ == 6:
                return
            if v.sys is None:
                v.sys, v.comp = sysid, comp
                self.event(f"flight controller found: sysid {sysid}, {'PX4' if ap == 12 else 'ArduPilot' if ap == 3 else 'autopilot ' + str(ap)}, type {typ}")
            if (sysid, comp) != (v.sys, v.comp):
                return
            if v.hb and now - v.hb > 3:
                self.event("flight controller heartbeat back")
            v.hb, v.type, v.ap = now, typ, ap
            armed = bool(base & 0x80)
            if armed != v.armed:
                if v.armed is not None or armed:
                    self.event("ARMED" if armed else "DISARMED")
                v.armed = armed
            if custom != v.custom:
                v.custom = custom
                self.event(f"mode {v.mode_name()}")
            return
        if sysid != v.sys:
            return
        if mid == 253:
            sev = d[0]
            text = d[1:51].split(b"\0")[0].decode("utf-8", "replace")
            self.event(f"{SEVERITY[sev] if sev < 8 else sev}: {text}", "fc")
        elif mid == 77:
            cmd, res = struct.unpack("<HB", d[:3])
            self.event(f"{COMMANDS.get(cmd, 'command ' + str(cmd))}: {ACK.get(res, res)}", "fc")
        elif mid == 47:
            if d[0] == 255:
                self.event("mission upload " + ("accepted" if d[2] == 0 else f"rejected (code {d[2]})"), "fc")
        elif comp != v.comp:
            return
        elif mid == 1:
            v.bat_v = struct.unpack("<H", d[14:16])[0] / 1000
            v.bat_pct = struct.unpack("<b", d[30:31])[0]
        elif mid == 24:
            fix, sats = d[28], d[29]
            if fix != v.fix:
                if v.fix is not None or fix >= 3:
                    self.event(f"vehicle GPS: {GPS_FIX.get(fix, fix)}" + (f", {sats} satellites" if sats != 255 else ""))
                v.fix = fix
            v.sats = 0 if sats == 255 else sats
        elif mid == 33:
            lat, lon, _amsl, rel = struct.unpack("<iiii", d[4:20])
            v.lat, v.lon, v.alt = lat / 1e7, lon / 1e7, rel / 1000
            hdg = struct.unpack("<H", d[26:28])[0]
            if hdg != 65535:
                v.hdg = hdg / 100
        elif mid == 74:
            v.gs = struct.unpack("<f", d[4:8])[0]
            v.climb = struct.unpack("<f", d[12:16])[0]
            v.thr = struct.unpack("<H", d[18:20])[0]

    # ---- to the robot (from the page or QGroundControl) ----
    def mav_out(self, data, source):
        for f in self.split_out.feed(data):
            self._tlog(f)
            _s, _c, mid, d = parse(f)
            if mid == 76:
                p = struct.unpack("<7f", d[:28])
                cmd = struct.unpack("<H", d[28:30])[0]
                if cmd == 400:
                    what = "ARM" if p[0] == 1 else "DISARM"
                elif cmd == 176:
                    what = f"set mode {int(p[1])}" + (f"/{int(p[2])}" if p[2] else "")
                elif cmd == 22:
                    what = f"takeoff to {p[6]:.0f} m"
                elif cmd == 178:
                    what = f"speed {p[1]:g} m/s"
                elif cmd in (512, 511):
                    continue
                else:
                    what = f"command {cmd} {[round(x, 3) for x in p]}"
                self.event(f"sent {what}", source)
            elif mid == 86:
                lat, lon, alt = struct.unpack("<iif", d[4:16])
                self.event(f"sent fly-to {lat / 1e7:.6f}, {lon / 1e7:.6f} at {alt:.0f} m", source)
            elif mid == 44:
                self.event(f"sent mission upload, {struct.unpack('<H', d[:2])[0]} items", source)

    # ---- once a second ----
    def tick(self, browsers, rejected):
        now = time.monotonic()
        if self.link_ok and now - self.last_rx > 3:
            self.link_ok = False
            self.event("link to the phone LOST (nothing for 3 s)")
        v = self.v
        if v.hb and now - v.hb > 3 and not getattr(self, "_hb_lost", False):
            self._hb_lost = True
            self.event("flight controller heartbeat LOST")
        if v.hb and now - v.hb <= 3:
            self._hb_lost = False
        if rejected and rejected != getattr(self, "_rejected", 0):
            self.event(f"{rejected - getattr(self, '_rejected', 0)} packets with a wrong link key rejected")
        self._rejected = rejected
        p = self.phone if self.phone and now - self.phone_at < 3 else None
        fc_ok = v.hb and now - v.hb < 3
        b = self.bytes
        self.status.writerow([
            time.strftime("%Y-%m-%d %H:%M:%S"), int(self.link_ok), f"{self.addr[0]}:{self.addr[1]}" if self.addr else "",
            round(b["all"] * 8 / 1000), round(b[T_VIDEO] * 8 / 1000), b[T_MAV], browsers,
            *([round(p["lat"], 7), round(p["lon"], 7), round(p["acc"], 1), p["batt"], round(p["temp"], 1), p["thermal"],
               p["fc"], f"{p['w']}x{p['h']}" if p["video"] else "off", round(p["fps"]), p["kbps"]] if p else [""] * 10),
            *([v.mode_name(), int(bool(v.armed)), round(v.alt, 2), round(v.gs, 2), round(v.climb, 2), v.thr,
               round(v.bat_v, 2), v.bat_pct, GPS_FIX.get(v.fix, v.fix), v.sats, round(v.lat, 7), round(v.lon, 7), round(v.hdg)]
              if fc_ok else [""] * 13),
        ])
        self.status_f.flush()
        if self.tlog:
            self.tlog.flush()
        self.bytes = {"all": 0, T_VIDEO: 0, T_MAV: 0}

    def close(self):
        self.event(f"ground station stopped ({self.frames} MAVLink packets in flight.tlog)")
        for f in (self.events, self.status_f, self.tlog):
            if f:
                f.close()
