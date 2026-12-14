#!/usr/bin/env python3
"""
RoboLink ground station for a computer.

Bridges the robot phone's UDP stream to a browser page over a WebSocket.
Uses only the Python standard library. Run:  python3 gcs.py
then open http://localhost:8080 in Chrome.
"""
import argparse
import asyncio
import base64
import hashlib
import json
import os
import socket
import struct
import webbrowser

HERE = os.path.dirname(os.path.abspath(__file__))
MAGIC = 0x52
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

clients = set()          # asyncio StreamWriters of connected browsers
remote = {"addr": None}  # robot address, learned from incoming packets
udp_transport = None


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


class UdpProtocol(asyncio.DatagramProtocol):
    def datagram_received(self, data, addr):
        if len(data) < 2 or data[0] != MAGIC:
            return
        remote["addr"] = addr
        broadcast(ws_frame(data))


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
        elif op == 2 and remote["addr"] and udp_transport and len(data) >= 2 and data[0] == MAGIC:
            udp_transport.sendto(bytes(data), remote["addr"])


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
        key = headers.get("sec-websocket-key", "")
        accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()
        writer.write(
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {accept}\r\n\r\n".encode()
        )
        clients.add(writer)
        try:
            await ws_loop(reader, writer)
        except (asyncio.IncompleteReadError, ConnectionError):
            pass
        finally:
            clients.discard(writer)
            writer.close()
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
        a = remote["addr"]
        msg = {"remote": f"{a[0]}:{a[1]}" if a else "", "ips": local_ips(), "udpPort": udp_port}
        broadcast(ws_frame(json.dumps(msg).encode(), 1))
        await asyncio.sleep(1)


async def main():
    global udp_transport
    ap = argparse.ArgumentParser(description="RoboLink ground station")
    ap.add_argument("--udp", type=int, default=5600, help="UDP port the robot sends to (default 5600)")
    ap.add_argument("--http", type=int, default=8080, help="web page port (default 8080)")
    ap.add_argument("--lan", action="store_true", help="let other devices on the network open the page")
    ap.add_argument("--no-browser", action="store_true")
    args = ap.parse_args()

    loop = asyncio.get_running_loop()
    udp_transport, _ = await loop.create_datagram_endpoint(UdpProtocol, local_addr=("0.0.0.0", args.udp))
    host = "0.0.0.0" if args.lan else "127.0.0.1"
    server = await asyncio.start_server(handle_http, host, args.http)
    url = f"http://localhost:{args.http}"
    print("RoboLink ground station")
    print(f"  page:   {url}  (use Chrome)")
    print(f"  robot:  enter this computer's IP in the phone, port {args.udp}:")
    for ip in local_ips():
        print(f"          {ip}")
    print("  Ctrl+C to stop")
    if not args.no_browser:
        webbrowser.open(url)
    asyncio.create_task(info_loop(args.udp))
    async with server:
        await server.serve_forever()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
