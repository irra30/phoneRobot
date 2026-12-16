#!/usr/bin/env python3
"""
Checks that the three implementations of the RoboLink UDP protocol agree:
  app/.../link/Protocol.kt + LinkAuth.kt   (phone)
  ground-station/index.html                (packet type numbers)
  ground-station/gcs.py                    (magic bytes, link-key signing)
Run in CI and before committing a protocol change:  python3 tools/check_protocol.py
"""
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
KT = os.path.join(ROOT, "app/src/main/java/com/robolink/link")
sys.path.insert(0, os.path.join(ROOT, "ground-station"))
import gcs  # noqa: E402

errors = []


def check(ok, msg):
    if not ok:
        errors.append(msg)


def read(*p):
    with open(os.path.join(*p), encoding="utf-8") as f:
        return f.read()


def kt_consts(src, obj):
    body = re.search(r"(?:object|companion object)\s*" + obj + r"\s*\{(.*?)\n\}", src, re.S)
    body = body.group(1) if body else src
    out = {}
    for name, val in re.findall(r"const val (\w+)(?::\s*\w+)?\s*=\s*(0x[0-9a-fA-F_]+|-?[\d_]+)L?\b", body):
        out[name] = int(val.replace("_", ""), 0)
    return out


# --- packet types: Protocol.kt vs index.html ---
pkt = kt_consts(read(KT, "Protocol.kt"), "Pkt")
html = read(ROOT, "ground-station/index.html")
m = re.search(r"const MAGIC = (0x[0-9a-fA-F]+), T = \{([^}]*)\}", html)
check(m is not None, "index.html: 'const MAGIC = 0x.., T = {...}' not found")
if m:
    js_magic = int(m.group(1), 16)
    js_types = {k: int(v) for k, v in re.findall(r"(\w+):\s*(\d+)", m.group(2))}
    kt_types = {k: v for k, v in pkt.items() if k not in ("MAGIC", "VIDEO_CHUNK")}
    check(js_magic == pkt["MAGIC"], f"MAGIC: Protocol.kt {pkt['MAGIC']:#x} != index.html {js_magic:#x}")
    for k in sorted(set(kt_types) | set(js_types)):
        check(kt_types.get(k) == js_types.get(k),
              f"packet type {k}: Protocol.kt {kt_types.get(k)} != index.html {js_types.get(k)}")

# --- gcs.py constants ---
check(gcs.MAGIC == pkt["MAGIC"], "gcs.MAGIC differs from Protocol.kt")
check(gcs.T_MAV == pkt["MAV"], "gcs.T_MAV differs from Pkt.MAV")
auth = kt_consts(read(KT, "LinkAuth.kt"), "")
check(gcs.SIGNED_MAGIC == auth["SIGNED_MAGIC"], "SIGNED_MAGIC differs between LinkAuth.kt and gcs.py")
check(gcs.TRAILER == auth["TRAILER"], "TRAILER differs between LinkAuth.kt and gcs.py")
check(gcs.WINDOW_US == auth["WINDOW_US"], "WINDOW_US differs between LinkAuth.kt and gcs.py")

# --- signing test vectors shared with LinkAuthTest.kt ---
test = read(ROOT, "app/src/test/java/com/robolink/link/LinkAuthTest.kt")
vec = dict(re.findall(r'const val (VECTOR_\w+) = "([^"]*)"', test))
key = gcs.derive_key(vec["VECTOR_KEY"])
packet = bytes.fromhex(vec["VECTOR_PACKET"].replace(" ", ""))
g = gcs.sign_with(key, packet, gcs.DIR_GROUND, 1700000000000000).hex()
a = gcs.sign_with(key, packet, gcs.DIR_AIR, 1700000000000001).hex()
check(g == vec["VECTOR_GROUND"], f"gcs.py ground signature {g} != LinkAuthTest {vec['VECTOR_GROUND']}")
check(a == vec["VECTOR_AIR"], f"gcs.py air signature {a} != LinkAuthTest {vec['VECTOR_AIR']}")
rx = gcs.LinkAuth(vec["VECTOR_KEY"])
check(rx.verify(bytes.fromhex(vec["VECTOR_AIR"])) == packet, "gcs.py does not accept the phone's signed packet")
check(rx.verify(bytes.fromhex(vec["VECTOR_AIR"])) is None, "gcs.py accepts a replayed packet")

# --- MAVLink the phone writes itself (MavOut.kt) and that index.html reads, from the message definitions ---
SIZES = {"uint64_t": 8, "int32_t": 4, "float": 4, "int16_t": 2, "uint16_t": 2, "uint8_t": 1, "char": 1}
MSGS = {  # id: (name, base fields in definition order; extensions excluded)
    149: ("LANDING_TARGET", [("uint64_t", "time_usec"), ("uint8_t", "target_num"), ("uint8_t", "frame"),
                             ("float", "angle_x"), ("float", "angle_y"), ("float", "distance"),
                             ("float", "size_x"), ("float", "size_y")]),
    20: ("PARAM_REQUEST_READ", [("uint8_t", "target_system"), ("uint8_t", "target_component"),
                                ("char", "param_id", 16), ("int16_t", "param_index")]),
    22: ("PARAM_VALUE", [("char", "param_id", 16), ("float", "param_value"), ("uint16_t", "param_count"),
                         ("uint16_t", "param_index"), ("uint8_t", "param_type")]),
    # mission protocol (flight path planning in index.html)
    40: ("MISSION_REQUEST", [("uint8_t", "target_system"), ("uint8_t", "target_component"), ("uint16_t", "seq")]),
    41: ("MISSION_SET_CURRENT", [("uint8_t", "target_system"), ("uint8_t", "target_component"), ("uint16_t", "seq")]),
    42: ("MISSION_CURRENT", [("uint16_t", "seq")]),
    44: ("MISSION_COUNT", [("uint8_t", "target_system"), ("uint8_t", "target_component"), ("uint16_t", "count")]),
    46: ("MISSION_ITEM_REACHED", [("uint16_t", "seq")]),
    47: ("MISSION_ACK", [("uint8_t", "target_system"), ("uint8_t", "target_component"), ("uint8_t", "type")]),
    51: ("MISSION_REQUEST_INT", [("uint8_t", "target_system"), ("uint8_t", "target_component"), ("uint16_t", "seq")]),
    73: ("MISSION_ITEM_INT", [("uint8_t", "target_system"), ("uint8_t", "target_component"), ("uint16_t", "seq"),
                           ("uint8_t", "frame"), ("uint16_t", "command"), ("uint8_t", "current"), ("uint8_t", "autocontinue"),
                           ("float", "param1"), ("float", "param2"), ("float", "param3"), ("float", "param4"),
                           ("int32_t", "x"), ("int32_t", "y"), ("float", "z")]),
}


def x25(data, crc=0xFFFF):
    for byte in data:
        t = byte ^ (crc & 0xFF)
        t = (t ^ (t << 4)) & 0xFF
        crc = ((crc >> 8) ^ (t << 8) ^ (t << 3) ^ (t >> 4)) & 0xFFFF
    return crc


def crc_extra(name, fields):
    crc = x25((name + " ").encode())
    for f in sorted(fields, key=lambda f: -SIZES[f[0]]):  # wire order: by size, stable
        crc = x25((f[0] + " ").encode(), crc)
        crc = x25((f[1] + " ").encode(), crc)
        if len(f) > 2:
            crc = x25(bytes([f[2]]), crc)
    return (crc & 0xFF) ^ (crc >> 8)


mavout = kt_consts(read(KT, "MavOut.kt"), "")
check(mavout.get("LANDING_TARGET_CRC") == crc_extra(*MSGS[149]), "MavOut.kt LANDING_TARGET_CRC is wrong")
js_crc = {int(k): int(v) for k, v in re.findall(r"(\d+):\s*(\d+)", re.search(r"const CRC_EXTRA = \{([^}]*)\}", html).group(1))}
for mid in MSGS:
    if mid in js_crc:
        check(js_crc[mid] == crc_extra(*MSGS[mid]), f"index.html CRC_EXTRA[{mid}] should be {crc_extra(*MSGS[mid])}")

import struct  # noqa: E402
mt = dict(re.findall(r'const val (VECTOR_\w+) =\s*"([^"]*)"', read(ROOT, "app/src/test/java/com/robolink/link/MavOutTest.kt")))
pl = struct.pack("<Qfffff", 1700000000000000, 0.1, -0.2, 5.0, 0.05, 0.06) + bytes([0, mavout["MAV_FRAME_BODY_FRD"]])
pl += bytes(28) + bytes([mavout["LANDING_TARGET_TYPE_VISION_FIDUCIAL"], 0])
pl = pl.rstrip(b"\0") or b"\0"
hdr = bytes([0xFD, len(pl), 0, 0, 0, 1, 191]) + (149).to_bytes(3, "little")
lt = (hdr + pl + x25(bytes([crc_extra(*MSGS[149])]), x25(hdr[1:] + pl)).to_bytes(2, "little")).hex()
check(lt == mt.get("VECTOR_LANDING_TARGET"), f"LANDING_TARGET {lt} != MavOutTest {mt.get('VECTOR_LANDING_TARGET')}")

if errors:
    print("Protocol check FAILED:")
    for e in errors:
        print("  -", e)
    sys.exit(1)
print(f"Protocol check OK ({len(pkt) - 2} packet types, link-key and LANDING_TARGET vectors match)")
