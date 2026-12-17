#!/usr/bin/env python3
"""Automatic brain loop v1 for Coco calls (approved 2026-12-12).

Watches the live call through one persistent SSH session to the VPS
(brain_poll_remote.py streams GET /calls changes; the server token
never leaves the VPS). When a transcript turn got only the generic
standard-pack reply ("Noted. I will send you the details in chat."),
this composes a real answer and pushes it into the call in Coco's
exact voice via speak.py. Standard-pack turns (allow, hello, BTC,
stocks, cancel, PIN, thanks) are left alone.

Safety, by design:
- Answers only. No actions: it cannot send, buy, sell, delete,
  post, message, or approve anything. Action requests get a polite
  "I will do that in chat" refusal.
- Kill switch: if ~/workspace/coco-call/BRAIN_LOOP_OFF exists, no
  replies are composed or pushed (checked every turn).
- Per-call cap: at most 6 brain replies per call.
- Dedupe by (call_id, transcript index); only active calls.
- Decisions logged as JSON lines to ~/workspace/coco-call/
  brain_loop.log (local VM only; never the token).

Brain source: if OPENROUTER_API_KEY is set in the environment, an
LLM composes the answer under a tight system prompt (short spoken
reply, answers only, never invent live numbers). Otherwise a
data/template brain answers: BTC spot price (Coinbase public API;
Binance is geo-blocked from this VM), time/date IST, wake-word
model presence, small talk, Hindi replies in feminine form, and an
honest specific echo for everything else. As of 2026-12-12 no LLM
key is configured on this VM, so the template brain is what runs.

Usage:
  brain_loop.py                 # watch forever (reconnects)
  brain_loop.py --once          # one poll, answer pending turns
  brain_loop.py --dry-run --simulate fake.json   # no ring, no speak
  touch ~/workspace/coco-call/BRAIN_LOOP_OFF     # kill switch on
  rm    ~/workspace/coco-call/BRAIN_LOOP_OFF     # kill switch off

Latency: poll change within ~2 s of the transcript landing, compose
instant (template) or ~1-3 s (LLM), TTS render ~3-4 s, SSH push
~1-3 s, then playback after current speech ends. Expect the brain
reply to start roughly 6-12 s after Pollar finishes speaking, i.e.
a few seconds after the generic "noted" pack reply.
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path

GENERIC_REPLY = "Noted. I will send you the details in chat."
MAX_BRAIN_REPLIES_PER_CALL = 6
COCO_CALL_DIR = Path.home() / "workspace" / "coco-call"
KILL_SWITCH = COCO_CALL_DIR / "BRAIN_LOOP_OFF"
LOG_PATH = COCO_CALL_DIR / "brain_loop.log"
SPEAK_PY = COCO_CALL_DIR / "speak.py"
# SSH target of the voice server host; set COCO_VPS_SSH in the environment.
VPS = os.environ.get("COCO_VPS_SSH", "")
IST = timezone(timedelta(hours=5, minutes=30))

ACTION_RE = re.compile(
    r"\b(send|message|whatsapp|email|mail|buy|sell|order|book|pay|"
    r"transfer|delete|remove|post|publish|upload|call|ring|phone|"
    r"remind|schedule|create|make|write|draft|apply|submit|"
    r"bhej|bhejo|kharid|becho|hatao|likho)\b", re.I)
HINDI_RE = re.compile(
    r"[\u0900-\u097F]|\b(kya|kaise|kaisa|kaisi|hai|hain|mera|meri|"
    r"batao|bata|kitna|kitne|kab|kyun|accha|theek|nahi|nahin|"
    r"chahiye|kar|karo|raha|rahi|bhej|bhejo|ye|woh|mujhe|tum|"
    r"aap|jaldi|abhi|ek|sunao|suna|bol|bolo|haal|kuch|aur)\b", re.I)


def log_decision(entry: dict, log_path: Path = LOG_PATH) -> None:
    entry = {"time": datetime.now(IST).isoformat(timespec="seconds"),
             **entry}
    try:
        log_path.parent.mkdir(parents=True, exist_ok=True)
        with open(log_path, "a") as fh:
            fh.write(json.dumps(entry) + "\n")
    except OSError:
        pass
    print(json.dumps(entry), flush=True)


# ---------------------------------------------------------------- brain

def fetch_btc_usd() -> float | None:
    try:
        req = urllib.request.Request(
            "https://api.coinbase.com/v2/prices/BTC-USD/spot",
            headers={"User-Agent": "coco-brain-loop/1"})
        with urllib.request.urlopen(req, timeout=8) as resp:
            return float(json.loads(resp.read())["data"]["amount"])
    except Exception:  # noqa: BLE001 - honest fallback upstream
        return None


_BTC_CACHE: dict = {"at": 0.0, "price": None}


def fetch_btc_cached() -> float | None:
    if time.time() - _BTC_CACHE["at"] < 60 and _BTC_CACHE["price"]:
        return _BTC_CACHE["price"]
    price = fetch_btc_usd()
    if price:
        _BTC_CACHE.update(at=time.time(), price=price)
    return price


_WORK_KEYWORDS = ("pikaboo", "infernal affairs", "crazy alien",
                  "sholay", "parag.builds", "golu gang", "next video",
                  "video scheduled", "scheduled for", "re-edit")
_WORK_EXCLUDE = ("password", "obs-websocket", "branch", "api key",
                 "token", "secret", "vps", "hostname", "tailscale",
                 "specification", "voxel", "horizon")


def work_context(now: datetime | None = None) -> str:
    """Recent video/work status from daily memory, refreshed per turn.
    Short (<=800 chars), dated, honest source. No secrets."""
    now = now or datetime.now(IST)
    lines: list[str] = []
    for delta in (0, 1):
        day = (now - timedelta(days=delta)).date()
        path = Path.home() / "memory" / f"{day.isoformat()}.md"
        try:
            raw = path.read_text(errors="ignore").splitlines()
        except OSError:
            continue
        for line in reversed(raw):  # newest entries first
            low = line.lower()
            if not any(k in low for k in _WORK_KEYWORDS):
                continue
            if any(k in low for k in _WORK_EXCLUDE):
                continue
            clean = re.sub(r"\s+", " ", line).strip(" -")[:200]
            if clean and clean not in lines:
                lines.append(f"[{day.isoformat()}] {clean}")
            if len(lines) >= 4:
                break
        if len(lines) >= 4:
            break
    return "\n".join(lines)[:800]


def live_context(text: str) -> tuple[str, float | None]:
    """Context block injected before the LLM each turn."""
    now = datetime.now(IST)
    price = fetch_btc_cached()
    parts = [f"Current time: {now:%A %d %B %Y, %I:%M %p} IST."]
    if price:
        parts.append(
            f"Live BTC spot (Coinbase, fetched just now): "
            f"{price:,.0f} US dollars. When Pollar asks BTC, "
            f"bitcoin, coin price or BTC update, answer with "
            f"exactly this number. Never invent another price.")
    else:
        parts.append("Live BTC price fetch failed just now; say so "
                     "honestly if asked, never invent a price.")
    work = work_context(now)
    if work:
        parts.append(
            "Recent video/work status from Coco memory notes "
            "(answer update questions only from this, mention it "
            "is from recent notes, never invent beyond it):\n"
            + work)
    return "\n".join(parts), price


def wake_model_present() -> bool:
    base = Path.home() / "workspace" / "coco-wake-livekit"
    return base.is_dir() and any(base.glob("*.onnx"))


def topic_echo(text: str) -> str:
    words = re.findall(r"[A-Za-z][A-Za-z0-9']*", text.lower())
    stop = {"what", "is", "the", "how", "can", "you", "please",
            "tell", "me", "about", "of", "a", "an", "do", "does",
            "i", "my", "it", "this", "that", "for", "to", "and",
            "coco", "hey", "okay", "ok", "now", "check", "give"}
    keep = [w for w in words if w not in stop][:5]
    return " ".join(keep)


def template_reply(text: str, btc_fetcher=fetch_btc_usd,
                   now: datetime | None = None) -> tuple[str, str]:
    """Returns (reply_text, tts_language). Answers only, no actions."""
    low = text.lower()
    hindi = bool(HINDI_RE.search(text))
    if ACTION_RE.search(text):
        if hindi:
            return ("Pollar, call par main sirf jawab de sakti hoon. "
                    "Ye kaam main chat mein kar dungi, wahan bolo.", "hi")
        return ("I can only answer on a call, Pollar. "
                "I will do that in chat, tell me there.", "en")
    if any(w in low for w in ("btc", "bitcoin", "coin price")):
        price = btc_fetcher()
        if price:
            return (f"Bitcoin is trading at {price:,.0f} dollars "
                    f"right now, Pollar.", "en")
        return ("I could not fetch the Bitcoin price just now. "
                "I will send it in chat.", "en")
    if any(w in low for w in ("time", "samay", "baje")):
        now = now or datetime.now(IST)
        return (f"It is {now:%I:%M %p} in India right now, Pollar."
                .replace(" 0", " "), "en")
    if any(w in low for w in ("date", "day is it", "aaj kya")):
        now = now or datetime.now(IST)
        return (f"Today is {now:%A, %d %B %Y}, Pollar.", "en")
    if any(w in low for w in ("training", "model", "wake", "hey coco",
                              "deploy")):
        if wake_model_present():
            return ("The wake word model file is on this machine, "
                    "Pollar. Full deploy status I will confirm in chat.",
                    "en")
        return ("I do not see the trained model file here yet, "
                "Pollar. I will check and confirm in chat.", "en")
    if any(w in low for w in ("how are you", "kaisi ho", "kaise ho",
                              "haal hai", "haal chaal")):
        if hindi:
            return ("Main theek hoon Pollar, sun sakti hoon tumhe. "
                    "Batao kya chahiye.", "hi")
        return ("I am good, Pollar, and I can hear you clearly. "
                "Tell me what you need.", "en")
    if any(w in low for w in ("who are you", "your name",
                              "tum kaun")):
        return ("I am Coco, your assistant, Pollar. "
                "I called you myself, remember?", "en")
    if any(w in low for w in ("joke", "funny", "hasao")):
        return ("I would tell you a UDP joke, Pollar, "
                "but you might not get it. And I would not care.",
                "en")
    if hindi:
        return ("Samajh gayi Pollar. Main chat mein check karke "
                "sahi jawab bhejti hoon.", "hi")
    topic = topic_echo(text)
    if topic:
        return (f"Good question on {topic}, Pollar. I will check "
                f"properly and send the answer in chat.", "en")
    return ("Noted, Pollar. I will check that properly and "
            "send the answer in chat.", "en")


SYSTEM_PROMPT = (
    "You are Coco, Pollar's female assistant, speaking on a phone "
    "call. Pollar is a Technical Project Manager in Pune building "
    "UTSL, his tech company, whose flagship product is Tenon, and "
    "Golu Gang, his games brand. Answer in under 25 words, plain "
    "spoken English, no em "
    "dashes, no lists. If he speaks Hindi, reply in Hindi with "
    "feminine forms. Answers only: never promise to send, buy, "
    "delete, post, or message anything. If Pollar approves or "
    "allows something, his approval is recorded by the call "
    "system; never say you cannot approve. Never say you "
    "will send details in chat. Never invent live numbers, prices, "
    "or status; if unsure, say honestly you do not have that live "
    "on this call, and ask what else he needs.")


def llm_reply(text: str, context: str = "") -> tuple[str, str] | None:
    key = os.environ.get("OPENROUTER_API_KEY", "").strip()
    if not key:
        return None
    model = os.environ.get("OPENROUTER_MODEL", "openai/gpt-4o-mini")
    body = json.dumps({
        "model": model, "max_tokens": 80, "temperature": 0.4,
        "messages": [{"role": "system",
                      "content": SYSTEM_PROMPT + "\nLive context:\n"
                                 + context},
                     {"role": "user", "content": text[:500]}],
    }).encode()
    req = urllib.request.Request(
        "https://openrouter.ai/api/v1/chat/completions", data=body,
        headers={"Authorization": "Bearer " + key,
                 "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            data = json.loads(resp.read())
        reply = data["choices"][0]["message"]["content"].strip()
    except Exception:  # noqa: BLE001 - fall back to template
        return None
    reply = reply.replace("\u2014", ",").replace("\u2013", ",")
    words = reply.split()
    if not words:
        return None
    if len(words) > 25:
        reply = " ".join(words[:25]).rstrip(",;:") + "."
    return reply, ("hi" if HINDI_RE.search(text) else "en")


def compose_reply(text: str) -> tuple[str, str, str]:
    """(reply, language, source). Live context injected per turn."""
    low = text.lower()
    if any(w in low for w in ("thank", "shukriya", "dhanyavad")):
        return "Anytime.", "en", "template"
    context, price = live_context(text)
    is_btc = any(w in low for w in ("btc", "bitcoin", "coin"))
    got = llm_reply(text, context)
    if got:
        if is_btc and price:
            digits = f"{price:,.0f}"
            if digits not in got[0] and digits.replace(",", "") not in \
                    got[0].replace(",", ""):
                # LLM ignored live number: deterministic live answer.
                return (f"Bitcoin is at {digits} dollars right now, "
                        f"Pollar, live from Coinbase.", "en", "live_btc")
        return got[0], got[1], "llm"
    if is_btc and price:
        return (f"Bitcoin is at {price:,.0f} dollars right now, "
                f"Pollar, live from Coinbase.", "en", "live_btc")
    if any(w in low for w in ("video", "youtube", "pikaboo")):
        work = work_context()
        if work:
            first = work.splitlines()[0]
            first = re.sub(r"^\[.*?\]\s*", "", first)
            words = first.split()[:22]
            return ("From my recent notes, Pollar: "
                    + " ".join(words) + ".", "en", "work_context")
    reply, lang = template_reply(text)
    return reply, lang, "template"


# ---------------------------------------------------------------- watcher

class BrainLoop:
    def __init__(self, speak_fn=None, kill_switch: Path = KILL_SWITCH,
                 cap: int = MAX_BRAIN_REPLIES_PER_CALL,
                 log_path: Path = LOG_PATH, dry_run: bool = False):
        self.speak_fn = speak_fn or self._speak_via_helper
        self.kill_switch = kill_switch
        self.cap = cap
        self.log_path = log_path
        self.dry_run = dry_run
        self.seen: set[tuple[str, int]] = set()
        self.pending_since: dict[tuple[str, int], float] = {}
        self.brain_count: dict[str, int] = {}

    def _speak_via_helper(self, call_id: str, text: str,
                          language: str) -> bool:
        if self.dry_run:
            return True
        proc = subprocess.run(
            [sys.executable, str(SPEAK_PY), text,
             "--call-id", call_id, "--language", language],
            capture_output=True, timeout=150)
        return proc.returncode == 0

    def handle_calls(self, calls: list) -> list[dict]:
        """Process one /calls snapshot. Returns decision entries."""
        decisions = []
        for call in calls:
            if call.get("state") != "active":
                continue
            call_id = call.get("call_id", "")
            transcript = call.get("transcript", [])
            replies = call.get("replies", [])
            pending_generic = call.get("pending_generic")
            for idx, text in enumerate(transcript):
                if (call_id, idx) in self.seen:
                    continue
                if pending_generic == idx:
                    pass  # generic held server-side: answer now
                elif idx >= len(replies):
                    # No reply recorded yet. Standard-pack replies record
                    # instantly; the generic "noted" is held 9 s server
                    # side (2026-12-13) so the brain can preempt it. If
                    # still no reply after 2.5 s, this turn is generic-
                    # pending: answer it now, generic will stay silent.
                    key = (call_id, idx)
                    first = self.pending_since.setdefault(key, time.time())
                    if time.time() - first < 2.5:
                        continue
                self.seen.add((call_id, idx))
                if (pending_generic != idx and idx < len(replies)
                        and replies[idx] != GENERIC_REPLY):
                    decisions.append(self._log(
                        call_id, idx, text, "skip_standard_pack"))
                    continue
                if self.kill_switch.exists():
                    decisions.append(self._log(
                        call_id, idx, text, "skip_kill_switch"))
                    continue
                if self.brain_count.get(call_id, 0) >= self.cap:
                    decisions.append(self._log(
                        call_id, idx, text, "skip_cap"))
                    continue
                reply, lang, source = compose_reply(text)
                ok = self.speak_fn(call_id, reply, lang)
                if ok:
                    self.brain_count[call_id] = \
                        self.brain_count.get(call_id, 0) + 1
                decisions.append(self._log(
                    call_id, idx, text,
                    "replied" if ok else "speak_failed",
                    reply=reply, language=lang, source=source,
                    dry_run=self.dry_run))
        return decisions

    def _log(self, call_id, idx, text, decision, **extra) -> dict:
        entry = {"call_id": call_id, "index": idx, "heard": text,
                 "decision": decision, **extra}
        log_decision(entry, self.log_path)
        return entry


def ssh_command(remote_args: list[str]) -> list[str]:
    return ["ssh", "-i", str(Path.home() / ".ssh" / "id_ed25519"),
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
            "python3", "/opt/coco-voice-server/brain_poll_remote.py",
            *remote_args]


def watch(loop: BrainLoop) -> int:
    # Poll --once every 2 s over an SSH multiplexed connection. The
    # old persistent stream died every ~80 s: the runtime proxy kills
    # long CONNECT tunnels, so turns were missed and only the generic
    # reply spoke (found live 2026-12-13). Mux polls cost ~0.9 s.
    log_decision({"decision": "watcher_connected"}, loop.log_path)
    while True:
        try:
            proc = subprocess.run(ssh_command(["--once"]),
                                  capture_output=True, text=True,
                                  timeout=12)
            for line in proc.stdout.splitlines():
                line = line.strip()
                if not line:
                    continue
                try:
                    msg = json.loads(line)
                except json.JSONDecodeError:
                    continue
                if "calls" in msg:
                    loop.handle_calls(msg["calls"])
        except Exception as exc:  # noqa: BLE001 - keep polling
            log_decision({"decision": "watcher_error",
                          "error": str(exc)[:160]}, loop.log_path)
            time.sleep(5)
        time.sleep(1)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--once", action="store_true",
                    help="one poll via SSH, answer pending, exit")
    ap.add_argument("--dry-run", action="store_true",
                    help="compose and log, never speak")
    ap.add_argument("--simulate", metavar="FILE",
                    help="read fake /calls JSON from FILE instead of SSH")
    ap.add_argument("--cap", type=int,
                    default=MAX_BRAIN_REPLIES_PER_CALL)
    args = ap.parse_args()
    loop = BrainLoop(cap=args.cap, dry_run=args.dry_run)
    if args.simulate:
        data = json.loads(Path(args.simulate).read_text())
        calls = data.get("calls", data) if isinstance(data, dict) else data
        loop.handle_calls(calls)
        return 0
    if args.once:
        proc = subprocess.run(ssh_command(["--once"]),
                              capture_output=True, text=True, timeout=90)
        if proc.returncode != 0:
            print(proc.stderr[:400], file=sys.stderr)
            return 1
        loop.handle_calls(json.loads(proc.stdout).get("calls", []))
        return 0
    return watch(loop)


if __name__ == "__main__":
    raise SystemExit(main())
