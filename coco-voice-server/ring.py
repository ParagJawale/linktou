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
import os
import subprocess
import sys
import time
import uuid
from pathlib import Path

# SSH target of the voice server host, e.g. root@<tailscale-ip>.
# Set COCO_VPS_SSH in the environment; no personal host is baked in.
VPS = os.environ.get("COCO_VPS_SSH", "")
SERVER = "http://" + os.environ.get("COCO_VOICE_HOST", "127.0.0.1") + ":53330"
MAX_AUDIO_SECONDS = 15
RENDER_DIR = Path.home() / "workspace" / "coco-call" / "renders"

# Remote side is ring_remote.py deployed on the VPS; see that file.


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
           "-o", "ConnectTimeout=25",
           "-o", "StrictHostKeyChecking=accept-new",
           "-o", "ServerAliveInterval=15",
           "-o", "ServerAliveCountMax=4", VPS,
           "python3", "/opt/coco-voice-server/ring_remote.py"]
    # Remote script is a file on the VPS (ssh joins argv into a shell
    # command, so a multiline -c script gets split by remote bash).
    # Payload JSON goes on stdin, token stays on the VPS. Output is
    # streamed line by line (capture_output buffered everything and
    # the old 180 s timeout fired after the call had already ended,
    # because the SSH tunnel did not close promptly). Overall budget:
    # 60 s ring + speech + talkback, capped by the server call limit.
    proc = subprocess.Popen(ssh, stdin=subprocess.PIPE,
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        proc.stdin.write(json.dumps(payload).encode())
        proc.stdin.close()
    except BrokenPipeError:
        pass
    deadline = time.time() + 330
    # Reader thread + queue: the deadline is enforced even when no
    # output arrives, and a terminal state line ends the helper at
    # once instead of waiting for the SSH tunnel to close (the old
    # helper hung ~90 s past a finished call and reported timeout).
    import queue
    import threading
    lines: queue.Queue = queue.Queue()

    def _reader():
        try:
            for raw in proc.stdout:
                lines.put(raw)
        except Exception:
            pass
        lines.put(None)

    threading.Thread(target=_reader, daemon=True).start()
    try:
        while True:
            remaining = deadline - time.time()
            if remaining <= 0:
                proc.kill()
                print(json.dumps({"event": "helper_timeout"}), flush=True)
                return 1
            try:
                raw = lines.get(timeout=min(remaining, 5))
            except queue.Empty:
                continue
            if raw is None:
                return proc.wait(timeout=15)
            text = raw.decode(errors="replace")
            sys.stdout.write(text)
            sys.stdout.flush()
            try:
                event = json.loads(text)
            except Exception:
                continue
            if event.get("event") == "state" and event.get("state") in (
                    "ended", "missed", "declined"):
                proc.kill()
                return 0 if event["state"] == "ended" else 2
    except subprocess.TimeoutExpired:
        proc.kill()
        print(json.dumps({"event": "helper_timeout"}), flush=True)
        return 1
    finally:
        if proc.stderr:
            try:
                err = proc.stderr.read()
            except Exception:
                err = b""
            if err:
                sys.stderr.write(err.decode(errors="replace")[:500])

if __name__ == "__main__":
    raise SystemExit(main())
