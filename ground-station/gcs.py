#!/usr/bin/env python3
"""
RoboLink ground station for a computer.

Bridges the robot phone's UDP stream to a browser page over a WebSocket, and forwards the
flight controller's MAVLink to QGroundControl / Mission Planner (UDP 14550) at the same time.
Uses only the Python standard library. Run:  python3 gcs.py
then open http://localhost:8080 in Chrome.
"""
import argparse
import asyncio
import base64
import collections
import hashlib
import hmac
import json
import os
import signal
import socket
import struct
import time
import webbrowser

from sessionlog import SessionLog

HERE = os.path.dirname(os.path.abspath(__file__))
MAGIC = 0x52
SIGNED_MAGIC = 0x53
T_MAV = 1
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

# ---- link authentication (same algorithm as app/.../link/LinkAuth.kt) ----
TRAILER = 16                 # counter (8) + tag (8)
WINDOW_US = 5_000_000
DIR_AIR = b"A"               # robot -> ground
DIR_GROUND = b"G"            # ground -> robot


def derive_key(passphrase: str) -> bytes:
    return hashlib.sha256(("robolink:" + passphrase).encode("utf-8")).digest()


def sign_with(key: bytes, pkt: bytes, direction: bytes, ctr: int) -> bytes:
    """[0x52][type][body] -> [0x53][type][body][counter][tag]"""
    signed = bytes([SIGNED_MAGIC]) + pkt[1:] + struct.pack("!q", ctr)
    return signed + hmac.new(key, direction + signed, hashlib.sha256).digest()[:8]


class LinkAuth:
    def __init__(self, passphrase: str):
        self.key = derive_key(passphrase)
        self.counter = 0
        self.max_seen = None
        self.seen = set()
        self.order = collections.deque()

    def sign(self, pkt: bytes) -> bytes:
        self.counter = max(self.counter + 1, time.time_ns() // 1000)
        return sign_with(self.key, pkt, DIR_GROUND, self.counter)

    def verify(self, data: bytes):
        """Returns the unsigned packet, or None if the signature is wrong or it is a replay."""
        if len(data) < 2 + TRAILER or data[0] != SIGNED_MAGIC:
            return None
        tag = hmac.new(self.key, DIR_AIR + data[:-8], hashlib.sha256).digest()[:8]
        if not hmac.compare_digest(tag, data[-8:]):
            return None
        ctr = struct.unpack("!q", data[-16:-8])[0]
        if self.max_seen is not None and ctr <= self.max_seen - WINDOW_US:
            return None
        if ctr in self.seen:
            return None
        self.seen.add(ctr)
        self.order.append(ctr)
        if self.max_seen is None or ctr > self.max_seen:
            self.max_seen = ctr
        while self.order and self.order[0] <= self.max_seen - WINDOW_US:
            self.seen.discard(self.order.popleft())
        return bytes([MAGIC]) + data[1:-TRAILER]


clients = set()          # asyncio StreamWriters of connected browsers
state = {
    "addr": None,          # robot address, learned from (correctly signed) incoming packets
    "auth": None,          # LinkAuth when --key is given
    "rejected": 0,         # packets with a wrong signature
    "signed_no_key": 0,    # signed packets while we have no key (the phone has a link key set)
    "qgc": None,           # (host, port) MAVLink is forwarded to
    "qgc_seen": 0.0,       # last time QGroundControl sent us something
    "log": None,           # SessionLog of this run (None with --no-log)
}
udp_transport = None
qgc_transport = None


def ws_frame(payload: bytes, opcode: int = 2) -> bytes:
    n = len(payload)
    if n < 126:
        hdr = struct.pack("!BB", 0x80 | opcode, n)
    elif n < 65536:
        hdr = struct.pack("!BBH", 0x80 | opcode, 126, n)
    else:
        hdr = struct.pack("!BBQ", 0x80 | opcode, 127, n)
    return hdr + payload


def broadcast(frame: bytes):
    for w in list(clients):
        if w.is_closing():
            clients.discard(w)
            continue
        if w.transport.get_write_buffer_size() > 4_000_000:
            continue  # slow browser: drop rather than build latency
        w.write(frame)


def send_to_robot(pkt: bytes, source: str = "page"):
    """pkt = unsigned [0x52][type][body]"""
    a = state["addr"]
    if not a or not udp_transport:
        return
    if state["log"] and pkt[1] == T_MAV:
        state["log"].mav_out(pkt[2:], source)
    auth = state["auth"]
    udp_transport.sendto(auth.sign(pkt) if auth else pkt, a)


class UdpProtocol(asyncio.DatagramProtocol):
    def datagram_received(self, data, addr):
        if len(data) < 2:
            return
        auth = state["auth"]
        if auth:
            pkt = auth.verify(data)
            if pkt is None:
                if data[0] in (MAGIC, SIGNED_MAGIC):
                    state["rejected"] += 1
                return
        else:
            if data[0] == SIGNED_MAGIC:
                state["signed_no_key"] += 1
                return
            if data[0] != MAGIC:
                return
            pkt = data
        state["addr"] = addr
        if state["log"]:
            state["log"].robot_packet(pkt, addr)
        broadcast(ws_frame(pkt))
        if pkt[1] == T_MAV and qgc_transport and state["qgc"]:
            qgc_transport.sendto(pkt[2:], state["qgc"])

    def error_received(self, exc):
        pass


class QgcProtocol(asyncio.DatagramProtocol):
    """MAVLink from QGroundControl / Mission Planner -> the flight controller."""

    def datagram_received(self, data, addr):
        if state["log"] and time.monotonic() - state["qgc_seen"] > 10:
            state["log"].event(f"QGroundControl connected from {addr[0]}:{addr[1]}")
        state["qgc_seen"] = time.monotonic()
        send_to_robot(bytes([MAGIC, T_MAV]) + data, "qgc")

    def error_received(self, exc):
        pass  # nobody listening on 14550 yet


def local_ips():
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))  # no packet is sent
        ips.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127."):
                ips.add(ip)
    except OSError:
        pass
    return sorted(ips)


async def ws_loop(reader, writer):
    while True:
        b1, b2 = await reader.readexactly(2)
        op = b1 & 0x0F
        n = b2 & 0x7F
        if n == 126:
            n = struct.unpack("!H", await reader.readexactly(2))[0]
        elif n == 127:
            n = struct.unpack("!Q", await reader.readexactly(8))[0]
        mask = await reader.readexactly(4) if b2 & 0x80 else b"\0\0\0\0"
        data = bytearray(await reader.readexactly(n))
        for i in range(n):
            data[i] ^= mask[i & 3]
        if op == 8:  # close
            return
        if op == 9:  # ping
            writer.write(ws_frame(bytes(data), 10))
        elif op == 2 and len(data) >= 2 and data[0] == MAGIC:
            send_to_robot(bytes(data))
        elif op == 1 and state["log"]:
            # the page's own messages ({"log": text}) go to events.log
            try:
                msg = json.loads(data.decode("utf-8"))
                if isinstance(msg, dict) and isinstance(msg.get("log"), str):
                    state["log"].event(msg["log"][:500], "page")
            except ValueError:
                pass


async def handle_http(reader, writer):
    try:
        head = await reader.readuntil(b"\r\n\r\n")
    except (asyncio.IncompleteReadError, asyncio.LimitOverrunError, ConnectionError):
        writer.close()
        return
    lines = head.decode("latin1").split("\r\n")
    try:
        _method, path, _ = lines[0].split(" ", 2)
    except ValueError:
        writer.close()
        return
    headers = {}
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            headers[k.strip().lower()] = v.strip()

    if path == "/ws" and headers.get("upgrade", "").lower() == "websocket":
        # Only our own page may connect: a WebSocket has no same-origin protection, so any web
        # page open in the browser could otherwise reach ws://localhost and send commands.
        origin = headers.get("origin")
        if origin and origin.split("://", 1)[-1] != headers.get("host"):
            writer.write(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            await writer.drain()
            writer.close()
            return
        key = headers.get("sec-websocket-key", "")
        accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()
        writer.write(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {accept}\r\n\r\n".encode()
        )
        clients.add(writer)
        if state["log"]:
            state["log"].event(f"browser connected ({len(clients)} open)")
        try:
            await ws_loop(reader, writer)
        except (asyncio.IncompleteReadError, ConnectionError):
            pass
        finally:
            clients.discard(writer)
            writer.close()
            if state["log"]:
                state["log"].event(f"browser disconnected ({len(clients)} open)")
        return

    if path.split("?")[0] in ("/", "/index.html"):
        with open(os.path.join(HERE, "index.html"), "rb") as f:
            body = f.read()
        writer.write(
            b"HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\n"
            + f"Content-Length: {len(body)}\r\nConnection: close\r\n\r\n".encode()
            + body
        )
    else:
        writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
    await writer.drain()
    writer.close()


async def info_loop(udp_port):
    while True:
        a = state["addr"]
        q = state["qgc"]
        msg = {
            "remote": f"{a[0]}:{a[1]}" if a else "", "ips": local_ips(), "udpPort": udp_port,
            "auth": state["auth"] is not None, "rejected": state["rejected"], "signedNoKey": state["signed_no_key"],
            "qgc": f"{q[0]}:{q[1]}" if q else "", "qgcSeen": time.monotonic() - state["qgc_seen"] < 3,
            "log": log_path(),
        }
        broadcast(ws_frame(json.dumps(msg).encode(), 1))
        if state["log"]:
            state["log"].tick(len(clients), state["rejected"])
        await asyncio.sleep(1)


def log_path():
    lg = state["log"]
    if not lg:
        return ""
    rel = os.path.relpath(lg.dir, HERE)
    return lg.dir if rel.startswith("..") else os.path.join("ground-station", rel)


def parse_hostport(s: str):
    host, _, port = s.rpartition(":")
    return (host or "127.0.0.1", int(port))


async def main():
    global udp_transport, qgc_transport
    ap = argparse.ArgumentParser(description="RoboLink ground station")
    ap.add_argument("--udp", type=int, default=5600, help="UDP port the robot sends to (default 5600)")
    ap.add_argument("--http", type=int, default=8080, help="web page port (default 8080)")
    ap.add_argument("--lan", action="store_true", help="let other devices on the network open the page")
    ap.add_argument("--no-browser", action="store_true")
    ap.add_argument("--key", default=os.environ.get("ROBOLINK_KEY", ""),
                    help="link key, the same as in the phone app (or set ROBOLINK_KEY)")
    ap.add_argument("--qgc", default="127.0.0.1:14550", metavar="HOST:PORT",
                    help="also forward MAVLink to QGroundControl / Mission Planner here (default 127.0.0.1:14550)")
    ap.add_argument("--no-qgc", action="store_true", help="don't forward MAVLink")
    ap.add_argument("--log-dir", default=os.path.join(HERE, "logs"),
                    help="where each run's log folder is made (default ground-station/logs)")
    ap.add_argument("--no-log", action="store_true", help="don't write a log")
    args = ap.parse_args()

    if args.key:
        state["auth"] = LinkAuth(args.key)
    loop = asyncio.get_running_loop()
    udp_transport, _ = await loop.create_datagram_endpoint(UdpProtocol, local_addr=("0.0.0.0", args.udp))
    if not args.no_qgc:
        state["qgc"] = parse_hostport(args.qgc)
        qgc_transport, _ = await loop.create_datagram_endpoint(QgcProtocol, local_addr=("0.0.0.0", 0))
    host = "0.0.0.0" if args.lan else "127.0.0.1"
    server = await asyncio.start_server(handle_http, host, args.http)
    url = f"http://localhost:{args.http}"
    print("RoboLink ground station")
    print(f"  page:   {url}  (use Chrome)")
    print(f"  robot:  enter this computer's IP in the phone, port {args.udp}:")
    for ip in local_ips():
        print(f"          {ip}")
    print(f"  key:    {'on' if args.key else 'off (anyone on the network can talk to the robot; see --key)'}")
    if state["qgc"]:
        print(f"  QGC:    MAVLink forwarded to {args.qgc} (QGroundControl connects by itself)")
    if not args.no_log:
        state["log"] = SessionLog(args.log_dir, f"UDP {args.udp}, key {'on' if args.key else 'off'}")
        print(f"  log:    {state['log'].dir}")
    print("  Ctrl+C to stop")
    if not args.no_browser:
        webbrowser.open(url)
    asyncio.create_task(info_loop(args.udp))
    # Ctrl+C, kill and closing the terminal all end here, so the log is closed properly
    stop = asyncio.Event()
    for sig in (signal.SIGINT, signal.SIGTERM, getattr(signal, "SIGHUP", None)):
        if sig is not None:
            try:
                loop.add_signal_handler(sig, stop.set)
            except (NotImplementedError, RuntimeError):
                pass  # Windows: Ctrl+C still raises KeyboardInterrupt
    try:
        async with server:
            await stop.wait()
    finally:
        lg, state["log"] = state["log"], None   # nothing writes to it any more
        if lg:
            lg.close()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
