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

if errors:
    print("Protocol check FAILED:")
    for e in errors:
        print("  -", e)
    sys.exit(1)
print(f"Protocol check OK ({len(pkt) - 2} packet types, link-key vectors match)")
