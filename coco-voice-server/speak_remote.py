#!/usr/bin/env python3
"""Runs on the VPS: reads speak payload JSON from stdin, sources the
token from the env file (never prints it), POSTs the free-form reply
to the voice server's /call/{id|active}/speak. Prints one JSON line.
Exit 0 spoken, 1 error/not active."""
import json
import os
import sys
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
payload = json.loads(sys.stdin.read() or "{}")
call_id = str(payload.pop("call_id", "active") or "active")

req = urllib.request.Request(
    f"http://{(os.environ.get('COCO_VOICE_HOST') or env_host or '127.0.0.1')}:53330/call/{call_id}/speak",
    data=json.dumps(payload).encode(), method="POST",
    headers={"Authorization": "Bearer " + tok,
             "Content-Type": "application/json"})
try:
    with urllib.request.urlopen(req, timeout=40) as resp:
        status, body = resp.status, json.loads(resp.read())
except urllib.error.HTTPError as e:
    status, body = e.code, json.loads(e.read() or b"{}")
print(json.dumps({"event": "speak", "status": status, "body": body}),
      flush=True)
sys.exit(0 if status == 200 and body.get("ok") else 1)
