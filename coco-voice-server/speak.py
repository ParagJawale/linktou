#!/usr/bin/env python3
"""Speak a free-form reply into the live Coco call, in Coco's voice.

Renders the text on this VM with Coco's speaking voice
(/opt/hatch/bin/tts speak --voice default, never a substitute),
converts to PCM s16le 16 kHz mono, then pushes it over SSH to the
VPS voice server POST /call/{id|active}/speak. The server token
never leaves the VPS (speak_remote.py reads it there). The phone
plays the reply, then talkback listening restarts on speaking_end.

This is the brain-in-chat path: Coco reads the transcript (GET
/calls via ring helper output or server record), composes a reply,
and runs this during the live call. It is not an automatic loop.

Usage:
  speak.py "Yes Pollar, I can hear you clearly."
  speak.py "Reply text" --call-id <id>     # default: active call
  speak.py "Test sentence" --dry-run       # render only

Keep replies under ~25 words / 15 seconds. Exit 0 spoken, 1 error
(not active, busy speaking past the wait, render failure).
Latency: render is the slow step (seconds); SSH push + server wait
for current speech to finish, then playback starts immediately.
"""
import argparse
import base64
import json
import os
import subprocess
import sys
import time
import uuid
from pathlib import Path

# SSH target of the voice server host, e.g. root@<tailscale-ip>.
# Set COCO_VPS_SSH in the environment; no personal host is baked in.
VPS = os.environ.get("COCO_VPS_SSH", "")
MAX_AUDIO_SECONDS = 15
RENDER_DIR = Path.home() / "workspace" / "coco-call" / "renders"


def render_pcm(text: str, language: str) -> bytes:
    RENDER_DIR.mkdir(parents=True, exist_ok=True)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    mp3 = RENDER_DIR / f"speak-{stamp}-{uuid.uuid4().hex[:8]}.mp3"
    started = time.time()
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
            f"{MAX_AUDIO_SECONDS}s cap; shorten the reply")
    print(f"rendered {mp3.name}: {seconds:.2f}s audio in "
          f"{time.time() - started:.1f}s, {len(conv.stdout)} PCM bytes",
          file=sys.stderr)
    return conv.stdout


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("text", help="reply Coco speaks (under ~25 words)")
    ap.add_argument("--call-id", default="active",
                    help="call id, or 'active' for the live call")
    ap.add_argument("--language", default="en",
                    help="tts language code, e.g. en, hi, mr")
    ap.add_argument("--dry-run", "--test-render", action="store_true",
                    dest="dry_run", help="render and report only")
    args = ap.parse_args()
    if len(args.text.split()) > 25:
        print("warning: over 25 words, on-screen text will truncate",
              file=sys.stderr)

    pcm = render_pcm(args.text, args.language)
    if args.dry_run:
        print(json.dumps({"dry_run": True, "text": args.text,
                          "audio_seconds": round(len(pcm) / 32000, 2)}))
        return 0

    payload = {"call_id": args.call_id, "text": args.text,
               "audio_pcm_b64": base64.b64encode(pcm).decode()}
    ssh = ["ssh", "-i", str(Path.home() / ".ssh" / "id_ed25519"),
           "-o", "ProxyCommand=python3 "
                 + str(Path.home() / "workspace" / "vps-tunnel-proxy.py")
                 + " %h %p",
           "-o", "ConnectTimeout=25",
           "-o", "StrictHostKeyChecking=accept-new",
           "-o", "ControlMaster=auto",
           "-o", "ControlPath=/tmp/coco-vps-mux",
           "-o", "ControlPersist=120",
           "-o", "ServerAliveInterval=5",
           "-o", "ServerAliveCountMax=2", VPS,
           "python3", "/opt/coco-voice-server/speak_remote.py"]
    started = time.time()
    proc = subprocess.run(ssh, input=json.dumps(payload).encode(),
                          capture_output=True, timeout=90)
    sys.stdout.write(proc.stdout.decode(errors="replace"))
    if proc.stderr:
        sys.stderr.write(proc.stderr.decode(errors="replace")[:500])
    print(f"push took {time.time() - started:.1f}s", file=sys.stderr)
    return proc.returncode


if __name__ == "__main__":
    raise SystemExit(main())
