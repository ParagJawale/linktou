#!/usr/bin/env python3
"""Mint a 6-digit pairing code on the running Coco voice server.

Admin helper, meant to run on the VPS with the server env sourced:

  set -a; . /opt/coco-voice-server/coco-voice.env; set +a
  python3 /opt/coco-voice-server/pair_code.py

Reads COCO_VOICE_TOKEN (required), COCO_VOICE_HOST (default
the server Tailscale IP) and COCO_VOICE_PORT (default 53330) from the
environment, calls authenticated POST /pair/code, and prints only
the code and its expiry in IST. The token is never printed. The
code is single-use, expires in 15 minutes, and minting a new one
invalidates the previous one. Type the code into the Linktou app;
the app exchanges it for the token via POST /pair.
"""

from __future__ import annotations

import json
import os
import sys
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone

# India has no DST, so a fixed offset is exact and needs no tzdata.
IST = timezone(timedelta(hours=5, minutes=30), "IST")


def main() -> int:
    token = os.environ.get("COCO_VOICE_TOKEN", "")
    if not token:
        print("COCO_VOICE_TOKEN is not set. Source the server env first, e.g. "
              "set -a; . /opt/coco-voice-server/coco-voice.env; set +a",
              file=sys.stderr)
        return 2
    host = os.environ.get("COCO_VOICE_HOST", "127.0.0.1")
    try:
        port = int(os.environ.get("COCO_VOICE_PORT", "53330"))
    except ValueError:
        print("COCO_VOICE_PORT is not a number.", file=sys.stderr)
        return 2

    req = urllib.request.Request(
        f"http://{host}:{port}/pair/code",
        data=b"{}",
        headers={"Content-Type": "application/json",
                 "Authorization": f"Bearer {token}"},
        method="POST")
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            data = json.loads(resp.read().decode())
    except urllib.error.HTTPError as exc:
        print(f"Pairing code request failed: HTTP {exc.code}. "
              "Is the token in the env the one the server runs with?",
              file=sys.stderr)
        return 1
    except Exception as exc:  # noqa: BLE001 - report, never leak the token
        print(f"Pairing code request failed: {exc}. "
              f"Is the voice server running on {host}:{port}?",
              file=sys.stderr)
        return 1

    code = str(data.get("code", ""))
    if not (len(code) == 6 and code.isascii() and code.isdigit()):
        print("Pairing code request failed: unexpected server response.",
              file=sys.stderr)
        return 1
    expires_at = data.get("expires_at")
    expiry = ""
    if isinstance(expires_at, (int, float)):
        expiry = datetime.fromtimestamp(expires_at, IST).strftime(
            "%Y-%m-%d %H:%M:%S IST")
    print(f"Pairing code: {code}")
    if expiry:
        minutes = int(data.get("expires_in_seconds", 900)) // 60
        print(f"Expires: {expiry} ({minutes} minutes, single use)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
