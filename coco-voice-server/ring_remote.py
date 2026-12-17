#!/usr/bin/env python3
"""Runs on the VPS: reads trigger payload JSON from stdin, sources
the token from the env file (never prints it), POSTs the trigger to
the voice server on its Tailscale address, polls the call until a
terminal state. Prints JSON lines. Exit 0 ended, 2 missed/declined,
1 error/busy/timeout."""
import json
import os
import sys
import time
import urllib.error
import urllib.request

tok = ""
env_host = ""
for line in open("/opt/coco-voice-server/coco-voice.env"):
    line = line.strip()
    if line.startswith("COCO_VOICE_HOST="):
        env_host = line.split("=", 1)[1].strip().strip(chr(34)).strip(chr(39))
    if line.startswith("COCO_VOICE_TOKEN="):
        tok = line.split("=", 1)[1].strip().strip(chr(34)).strip(chr(39))
payload = sys.stdin.read()

def req(method, path, data=None):
    r = urllib.request.Request(
        "http://" + (os.environ.get("COCO_VOICE_HOST") or env_host or "127.0.0.1") + ":53330" + path, data=data, method=method,
        headers={"Authorization": "Bearer " + tok,
                 "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(r, timeout=10) as resp:
            return resp.status, json.loads(resp.read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")

status, body = req("POST", "/call/trigger", payload.encode())
print(json.dumps({"event": "trigger", "status": status, "body": body}), flush=True)
if status not in (200, 202) or not body.get("call_id"):
    sys.exit(1)
cid = body["call_id"]
seen = ""
for tick in range(150):  # 300 s: 60 s ring + call + talkback
    time.sleep(2)
    if tick % 5 == 4:
        # Heartbeat: keeps the SSH tunnel/proxy from idling out during
        # a long call (the old helper timed out ~90 s in, call fine).
        print(json.dumps({"event": "heartbeat", "state": seen}),
              flush=True)
    s, b = req("GET", "/call/" + cid)
    state = (b.get("call") or {}).get("state", "")
    if state and state != seen:
        seen = state
        print(json.dumps({"event": "state", "state": state,
                          "call": b.get("call")}), flush=True)
    if state in ("ended", "missed", "declined"):
        sys.exit(0 if state == "ended" else 2)
print(json.dumps({"event": "timeout", "state": seen}), flush=True)
sys.exit(1)
