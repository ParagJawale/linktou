#!/usr/bin/env python3
"""Fake phone: drives the Coco voice server like the Android app will.

Usage (server must already be running on 127.0.0.1:53330/53331):
  python3 fake_phone.py [--auto-answer] [--say "allow"]
Connects, waits for a ring, answers, plays 1 s of test-tone PCM as
"speech", injects a transcript (test mode only), and prints what the
server sends back. Ctrl+C to stop.
"""

import argparse
import json
import math
import socket
import struct
import sys
import threading
import time

TOKEN = "test-token-for-local-tests-only"


def read_exact(sock, buf, n):
    while len(buf) < n:
        chunk = sock.recv(65536)
        if not chunk:
            raise ConnectionError("closed")
        buf += chunk
    return buf[:n], buf[n:]


def send_json(sock, obj):
    payload = json.dumps(obj).encode()
    sock.sendall(struct.pack(">BI", 0x01, len(payload)) + payload)


def tone(seconds=1.0):
    out = bytearray()
    for i in range(int(seconds * 16000)):
        v = int(8000 * math.sin(2 * math.pi * 440 * i / 16000))
        out += struct.pack("<h", v)
    return bytes(out)


def log(*args):
    print(*args, flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=53330)
    ap.add_argument("--token", default=TOKEN)
    ap.add_argument("--auto-answer", action="store_true")
    ap.add_argument("--say", default="allow")
    args = ap.parse_args()

    sock = socket.create_connection((args.host, args.port + 1), timeout=10)
    buf = b""
    send_json(sock, {"t": "hello", "token": args.token,
                     "device": "fake-phone", "sdk": 34})
    log("[phone] hello sent, waiting for ring (trigger a call via HTTP)...")

    def reader():
        nonlocal buf
        audio_bytes = 0
        try:
            while True:
                header, buf = read_exact(sock, buf, 5)
                kind, length = struct.unpack(">BI", header)
                payload, buf = read_exact(sock, buf, length)
                if kind == 0x01:
                    msg = json.loads(payload.decode())
                    log(f"[phone] <- {msg}")
                    if msg.get("t") == "ring" and args.auto_answer:
                        send_json(sock, {"t": "answer", "call_id": msg["call_id"]})
                        log("[phone] -> answer")
                        threading.Timer(1.0, lambda: (
                            send_json(sock, {"t": "inject_transcript", "text": args.say}),
                            log(f"[phone] -> inject transcript: {args.say!r}"))).start()
                else:
                    audio_bytes += len(payload)
                    if audio_bytes % 32000 < 640:
                        log(f"[phone] audio received: {audio_bytes} bytes so far")
        except Exception as exc:  # noqa: BLE001
            log(f"[phone] connection ended: {exc}")
            sys.exit(0)

    threading.Thread(target=reader, daemon=True).start()
    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        log("[phone] bye")
        sock.close()


if __name__ == "__main__":
    main()
