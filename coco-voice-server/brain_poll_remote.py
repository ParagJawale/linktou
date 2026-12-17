#!/usr/bin/env python3
"""Runs on the VPS: polls the voice server GET /calls locally and
streams one JSON line to stdout whenever the active call's
transcript/replies change (plus a heartbeat every ~30 s). The token
is read from the env file here and never printed or sent anywhere.

brain_loop.py on the VM holds one persistent SSH session running
this script, so polling costs one SSH connection per call session,
not one per poll. Read-only: this script never triggers, answers,
or speaks.

Usage: brain_poll_remote.py [--once] [--interval 2]
"""
import argparse
import json
import os
import sys
import time
import urllib.request

def _env_value(name: str) -> str:
    try:
        for line in open("/opt/coco-voice-server/coco-voice.env"):
            line = line.strip()
            if line.startswith(name + "="):
                return line.split("=", 1)[1].strip().strip(chr(34)).strip(chr(39))
    except OSError:
        pass
    return ""


BASE = "http://" + (os.environ.get("COCO_VOICE_HOST") or _env_value("COCO_VOICE_HOST") or "127.0.0.1") + ":53330"


def token() -> str:
    tok = ""
    for line in open("/opt/coco-voice-server/coco-voice.env"):
        line = line.strip()
        if line.startswith("COCO_VOICE_TOKEN="):
            tok = line.split("=", 1)[1].strip().strip(chr(34)).strip(chr(39))
    return tok


def fetch_calls(tok: str) -> list:
    req = urllib.request.Request(
        BASE + "/calls", headers={"Authorization": "Bearer " + tok})
    with urllib.request.urlopen(req, timeout=10) as resp:
        return json.loads(resp.read()).get("calls", [])


def signature(calls: list) -> str:
    parts = []
    for c in calls:
        if c.get("state") == "active":
            parts.append(json.dumps(
                [c.get("call_id"), c.get("transcript", []),
                 c.get("replies", [])], sort_keys=True))
    return "|".join(parts)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--once", action="store_true",
                    help="print current calls once and exit")
    ap.add_argument("--interval", type=float, default=2.0)
    args = ap.parse_args()
    tok = token()
    if args.once:
        print(json.dumps({"calls": fetch_calls(tok)}), flush=True)
        return 0
    last_sig = None
    beats = 0
    while True:
        try:
            calls = fetch_calls(tok)
            sig = signature(calls)
            if sig != last_sig:
                last_sig = sig
                print(json.dumps({"calls": calls}), flush=True)
                beats = 0
            else:
                beats += 1
                if beats * args.interval >= 30:
                    beats = 0
                    print(json.dumps({"heartbeat": True}), flush=True)
        except Exception as exc:  # noqa: BLE001 - keep polling
            print(json.dumps({"error": str(exc)[:120]}), flush=True)
            time.sleep(5)
        time.sleep(args.interval)


if __name__ == "__main__":
    raise SystemExit(main())
