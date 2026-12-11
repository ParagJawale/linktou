#!/usr/bin/env python3
"""Ring Pollar with Coco's real voice (pre-rendered trigger speech).

Renders the trigger text on this VM with Coco's speaking voice
(/opt/hatch/bin/tts speak --voice default), converts it to PCM
s16le 16 kHz mono, then triggers the VPS voice server over SSH.
The server token never leaves the VPS: the remote snippet reads it
from /opt/coco-voice-server/coco-voice.env and talks to the server
on its Tailscale address. The payload (text + audio) goes over the
SSH stdin pipe, is held in server memory for one call, and is
cleared on answer/end/missed/declined.

Usage:
  ring.py "Urgent text Pollar should hear" --source approval --tier 2
  ring.py "Test sentence" --dry-run        # render only, no ring
  ring.py "Tone only" --no-audio           # ring without voice audio

Exit codes: 0 answered+ended, 2 missed/declined, 1 error/busy.
"""
import argparse
import base64
import json
import subprocess
import sys
import time
import uuid
from pathlib import Path

VPS = "root@100.64.242.105"
SERVER = "http://100.64.242.105:53330"
MAX_AUDIO_SECONDS = 15
RENDER_DIR = Path.home() / "workspace" / "coco-call" / "renders"

# Runs on the VPS: reads the trigger payload JSON from stdin, sources
# the token from the env file (never prints it), POSTs the trigger,
# then polls the call until a terminal state. Prints JSON lines.
REMOTE = (
    "import json,sys,time,urllib.request,urllib.error\n"
    "tok=''\n"
    "for line in open('/opt/coco-voice-server/coco-voice.env'):\n"
    "    line=line.strip()\n"
    "    if line.startswith('COCO_VOICE_TOKEN='):\n"
    "        tok=line.split('=',1)[1].strip().strip(chr(34)).strip(chr(39))\n"
    "payload=sys.stdin.read()\n"
    "def req(method,path,data=None):\n"
    "    r=urllib.request.Request('http://100.64.242.105:53330'+path,"
    "data=data,method=method,headers={'Authorization':'Bearer '+tok,"
    "'Content-Type':'application/json'})\n"
    "    try:\n"
    "        with urllib.request.urlopen(r,timeout=10) as resp:\n"
    "            return resp.status,json.loads(resp.read())\n"
    "    except urllib.error.HTTPError as e:\n"
    "        return e.code,json.loads(e.read() or b'{}')\n"
    "status,body=req('POST','/call/trigger',payload.encode())\n"
    "print(json.dumps({'event':'trigger','status':status,'body':body}),flush=True)\n"
    "if status not in (200,202) or not body.get('call_id'):\n"
    "    sys.exit(1)\n"
    "cid=body['call_id']; seen=''\n"
    "for _ in range(60):\n"
    "    time.sleep(2)\n"
    "    s,b=req('GET','/call/'+cid)\n"
    "    state=(b.get('call') or {}).get('state','')\n"
    "    if state and state!=seen:\n"
    "        seen=state\n"
    "        print(json.dumps({'event':'state','state':state,'call':b.get('call')}),flush=True)\n"
    "    if state in ('ended','missed','declined'):\n"
    "        sys.exit(0 if state=='ended' else 2)\n"
    "print(json.dumps({'event':'timeout','state':seen}),flush=True)\n"
    "sys.exit(1)\n"
)


def render_pcm(text: str, language: str) -> bytes:
    RENDER_DIR.mkdir(parents=True, exist_ok=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    mp3 = RENDER_DIR / f"ring-{stamp}-{uuid.uuid4().hex[:8]}.mp3"
    proc = subprocess.run(
        ["/opt/hatch/bin/tts", "speak", "--voice", "default",
         "--language", language, "--output", str(mp3), "--text-stdin"],
        input=text.encode(), capture_output=True, timeout=130)
    if proc.returncode != 0 or not mp3.exists():
        raise SystemExit(f"tts render failed: {proc.stderr.decode()[:300]}")
    conv = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", str(mp3),
         "-ar", "16000", "-ac", "1", "-f", "s16le", "-"],
        capture_output=True, timeout=60)
    if conv.returncode != 0 or not conv.stdout:
        raise SystemExit(f"ffmpeg conversion failed: {conv.stderr.decode()[:300]}")
    seconds = len(conv.stdout) / 32000
    if seconds > MAX_AUDIO_SECONDS:
        raise SystemExit(
            f"rendered speech is {seconds:.1f}s, over the "
            f"{MAX_AUDIO_SECONDS}s cap; shorten the trigger text")
    print(f"rendered {mp3.name}: {seconds:.2f}s, "
          f"{len(conv.stdout)} PCM bytes", file=sys.stderr)
    return conv.stdout


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("text", help="what Coco says when Pollar answers "
                    "(keep under ~25 words / 15 seconds)")
    ap.add_argument("--source", default="urgent")
    ap.add_argument("--tier", type=int, default=2)
    ap.add_argument("--action-id", default=None)
    ap.add_argument("--language", default="en",
                    help="tts language code, e.g. en, hi, mr")
    ap.add_argument("--no-audio", action="store_true",
                    help="ring with tone fallback, no rendered voice")
    ap.add_argument("--dry-run", "--test-render", action="store_true",
                    dest="dry_run", help="render and report only, do not ring")
    args = ap.parse_args()

    payload: dict = {
        "text": args.text,
        "source": args.source,
        "tier": args.tier,
        "action_id": args.action_id or f"ring-{uuid.uuid4().hex[:12]}",
    }
    if not args.no_audio:
        pcm = render_pcm(args.text, args.language)
        payload["audio_pcm_b64"] = base64.b64encode(pcm).decode()
        print(f"audio: {len(pcm)/32000:.2f}s, "
              f"{len(payload['audio_pcm_b64'])} base64 chars", file=sys.stderr)
    if args.dry_run:
        print(json.dumps({"dry_run": True, "text": args.text,
                          "source": args.source, "tier": args.tier,
                          "audio": not args.no_audio}))
        return 0

    ssh = ["ssh", "-i", str(Path.home() / ".ssh" / "id_ed25519"),
           "-o", "ProxyCommand=python3 "
                 + str(Path.home() / "workspace" / "vps-tunnel-proxy.py")
                 + " %h %p",
           "-o", "ConnectTimeout=25", VPS, "python3", "-"]
    # Script as -c argument, payload JSON on stdin.
    ssh[-2:] = ["python3", "-c", REMOTE]
    proc = subprocess.run(ssh, input=json.dumps(payload).encode(),
                          capture_output=True, timeout=180)
    sys.stdout.write(proc.stdout.decode())
    if proc.stderr:
        sys.stderr.write(proc.stderr.decode()[:500])
    return proc.returncode


if __name__ == "__main__":
    raise SystemExit(main())
