#!/usr/bin/env python3
"""Render the standard reply pack in Coco's exact voice.

Run on the VM (where /opt/hatch/bin/tts --voice default is Coco's
set-up voice; never Piper or a substitute). Writes replies/<key>.pcm
(PCM s16le 16 kHz mono) plus replies/manifest.json mapping
key -> {text, file, duration_seconds, bytes}. The server loads the
pack at startup from COCO_VOICE_REPLIES_DIR or ./replies next to
server.py; deploy by copying the replies/ folder to
/opt/coco-voice-server/replies/ on the VPS and restarting.

Every text below must match a built-in reply string in server.py
exactly; this script refuses to render if one drifts. No transcript
or personal data is in the pack: these are fixed sentences only.

Usage: make_reply_pack.py [--out DIR] [--dry-run]
"""
import argparse
import json
import subprocess
import sys
import time
import uuid
from pathlib import Path

HERE = Path(__file__).resolve().parent

REPLIES = {
    "allowed": "Done, noted as allowed for that one action only.",
    "cancelled": "Okay, cancelled.",
    "cancelled_long": "Okay, cancelled. I will not do that.",
    "needs_pin": "Noted. That one needs your PIN, I will ask for it in chat.",
    "noted": "Noted. I will send you the details in chat.",
    "hello": "Hello Pollar, I can hear you. Tell me what you need.",
    "speak_now": "Yes, I can speak now. This is my real voice.",
    "btc": "I will check the BTC bot and send you the latest level in chat.",
    "stocks": "I will check your stocks and send you the latest position in chat.",
    "anytime": "Anytime.",
}


def render_pcm(text: str, render_dir: Path) -> bytes:
    render_dir.mkdir(parents=True, exist_ok=True)
    mp3 = render_dir / f"reply-{uuid.uuid4().hex[:8]}.mp3"
    proc = subprocess.run(
        ["/opt/hatch/bin/tts", "speak", "--voice", "default",
         "--language", "en", "--output", str(mp3), "--text-stdin"],
        input=text.encode(), capture_output=True, timeout=130)
    if proc.returncode != 0 or not mp3.exists():
        raise SystemExit(f"tts render failed for {text!r}: "
                         f"{proc.stderr.decode()[:300]}")
    conv = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", str(mp3),
         "-ar", "16000", "-ac", "1", "-f", "s16le", "-"],
        capture_output=True, timeout=60)
    if conv.returncode != 0 or not conv.stdout or len(conv.stdout) % 2:
        raise SystemExit(f"ffmpeg conversion failed for {text!r}")
    if len(conv.stdout) > 16000 * 2 * 15:
        raise SystemExit(f"reply over 15s cap: {text!r}")
    return conv.stdout


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--out", default=str(HERE / "replies"))
    ap.add_argument("--dry-run", action="store_true",
                    help="check texts against server.py only, no render")
    args = ap.parse_args()

    # Some reply texts are split across two string literals in
    # server.py; compare with quotes/whitespace squashed out.
    squash = lambda x: "".join(x.split()).replace('"', "").replace("'", "")
    server_src = squash((HERE / "server.py").read_text())
    drift = [k for k, t in REPLIES.items() if squash(t) not in server_src]
    if drift:
        raise SystemExit(f"reply texts drifted from server.py: {drift}")
    if args.dry_run:
        print(json.dumps({"dry_run": True, "replies": REPLIES}, indent=2))
        return 0

    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    manifest = {"voice": "coco-default", "format": "pcm_s16le_16k_mono",
                "rendered_at": time.strftime("%Y-%m-%dT%H:%M:%SZ",
                                             time.gmtime()),
                "replies": {}}
    for key, text in REPLIES.items():
        pcm = render_pcm(text, Path.home() / "workspace" / "coco-call"
                         / "renders")
        (out / f"{key}.pcm").write_bytes(pcm)
        manifest["replies"][key] = {
            "text": text, "file": f"{key}.pcm",
            "duration_seconds": round(len(pcm) / 32000, 3),
            "bytes": len(pcm)}
        print(f"{key}: {len(pcm)/32000:.2f}s {len(pcm)} bytes  {text}",
              file=sys.stderr)
    (out / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(json.dumps({"ok": True, "out": str(out),
                      "entries": len(manifest["replies"])}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
