#!/usr/bin/env python3
"""Coco voice server — Phase 1 push-to-talk + Phase 2 incoming Coco calls.

Stdlib only. No audio is stored anywhere: PCM is streamed, transcribed,
and dropped. Transcripts go only to the trigger caller (via the callback
URL or GET /call/{id}); the server log carries metadata only (call id,
state, durations, tier), never message text.

Wire protocol: docs/protocol/coco-call.md
  TCP voice: 1-byte type (0x01 JSON, 0x02 PCM), 4-byte BE length, payload.
  Audio: PCM s16le, 16 kHz, mono, 20 ms frames (640 bytes), same framing
  as Linktou call.audio.
  HTTP: GET /health, POST /call/trigger, GET /call/{id}, POST /call/{id}/end,
  GET /calls, POST /pair/code. Bearer token on every request, including
  /health. The one exception is POST /pair, which exchanges a short-lived
  6-digit pairing code (minted via authenticated POST /pair/code) for the
  token, so the phone never needs the long token typed by hand.

Pipeline (Jarvis plan): VAD -> faster-whisper STT -> Coco brain ->
Piper/Kokoro TTS -> PCM. STT/TTS are optional adapters: when the packages
are not installed the server still runs with NullStt/NullTts so the
call flow, tiers and transport can be tested end to end. The real brain
is Muse: the trigger caller supplies the update text, and optionally a
COCO_BRAIN_URL webhook answers follow-up turns. The server never executes
Tier 2/3 actions itself; a voice "allow" is returned to the caller for
exactly the one pending action just asked about.

Run:
  COCO_VOICE_TOKEN=<secret> python3 server.py [--host 127.0.0.1] [--port 53330]
  [--allow-test-inject]   # test only: lets the phone client inject transcripts
Deploy: on the VPS bind the Tailscale IP only (never 0.0.0.0), or on the
PC next to bridge.js. Do not deploy without the token set.
"""

from __future__ import annotations

import argparse
import base64
import binascii
import hashlib
import hmac
import json
import math
import os
import queue
import re
import secrets
import socket
import socketserver
import struct
import threading
import time
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

VERSION = "0.1.0"
SERVICE = "coco-voice-server"

SAMPLE_RATE = 16000
CHANNELS = 1
FRAME_BYTES = 640              # 20 ms of s16le mono at 16 kHz
FRAME_SAMPLES = 320
MAX_CALL_SECONDS = 300         # 5 minutes, then the server ends the call
# Ring unanswered this long -> missed. Env override exists for tests
# (short timeouts); production leaves it unset (60 s).
try:
    RING_TIMEOUT_SECONDS = float(os.environ.get("COCO_VOICE_RING_TIMEOUT_SECONDS", "60"))
    if RING_TIMEOUT_SECONDS <= 0:
        RING_TIMEOUT_SECONDS = 60.0
except ValueError:
    RING_TIMEOUT_SECONDS = 60.0
NO_REPLY_SECONDS = 30          # bike-mode rule: no reply, stop talking
GENERIC_REPLY_DELAY_SECONDS = 18  # hold the generic "noted" reply so the
# brain loop's real answer can land first (double-reply fix 2026-12-13);
# generic only speaks if no pushed reply arrived in the window.
SILENCE_END_SECONDS = 1.2      # silence after speech ends a turn
CALL_REPLY_MAX_WORDS = 25      # keep a call reply under ~10 seconds
ONE_CALL_AT_A_TIME = True
# Pre-rendered trigger speech (Coco's real voice, rendered on the VM
# before ringing): PCM s16le 16 kHz mono held in memory for one call.
# 15 s cap keeps the base64 body inside the 1 MB JSON read limit.
MAX_TRIGGER_AUDIO_SECONDS = 15
MAX_TRIGGER_AUDIO_BYTES = SAMPLE_RATE * 2 * MAX_TRIGGER_AUDIO_SECONDS
# Standard reply pack: pre-rendered Coco-voice PCM for the built-in
# replies (make_reply_pack.py renders them on the VM, manifest.json
# maps reply key -> {text, file}). Loaded at startup; a missing pack
# or missing entry falls back to the local TTS tone, never silence.
# No transcript or personal data is ever in the pack.
DEFAULT_REPLIES_DIR = os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "replies")

# Pairing: a 6-digit code, minted by an authenticated caller, exchanged
# once by the phone for the real token. Single active code, short life,
# few guesses. Env override for the failure delay exists for tests
# (no delay); production leaves it unset (0.5 s).
PAIRING_TTL_SECONDS = 900              # 15 minutes
PAIRING_MAX_FAILED_ATTEMPTS = 5        # then the code is invalidated
try:
    PAIRING_FAILURE_DELAY_SECONDS = float(
        os.environ.get("COCO_VOICE_PAIRING_FAILURE_DELAY_SECONDS", "0.5"))
    if PAIRING_FAILURE_DELAY_SECONDS < 0:
        PAIRING_FAILURE_DELAY_SECONDS = 0.5
except ValueError:
    PAIRING_FAILURE_DELAY_SECONDS = 0.5

# ---------------------------------------------------------------------------
# Config
# ---------------------------------------------------------------------------

class Config:
    def __init__(self, args: argparse.Namespace) -> None:
        self.host = args.host or os.environ.get("COCO_VOICE_HOST", "127.0.0.1")
        self.port = args.port or int(os.environ.get("COCO_VOICE_PORT", "53330"))
        self.token = os.environ.get("COCO_VOICE_TOKEN", "")
        self.brain_url = os.environ.get("COCO_BRAIN_URL", "")
        self.callback_url = os.environ.get("COCO_VOICE_CALLBACK_URL", "")
        self.stt_engine = os.environ.get("COCO_VOICE_STT", "auto")   # auto|faster-whisper|null
        self.tts_engine = os.environ.get("COCO_VOICE_TTS", "auto")   # auto|piper|espeak|null
        self.piper_voice = os.environ.get("COCO_VOICE_PIPER_VOICE", "")
        self.allow_test_inject = args.allow_test_inject
        self.replies_dir = os.environ.get(
            "COCO_VOICE_REPLIES_DIR", DEFAULT_REPLIES_DIR)
        self.pairing = PairingManager()
        if self.host in ("0.0.0.0", "::"):
            raise SystemExit("COCO_VOICE_HOST must never be 0.0.0.0. Bind 127.0.0.1 or a Tailscale IP.")
        if self.host != "127.0.0.1" and not self.token:
            raise SystemExit("COCO_VOICE_TOKEN is required when binding a non-loopback address.")

    def public(self) -> dict:
        return {"ok": True, "service": SERVICE, "version": VERSION,
                "stt": STT.name, "tts": TTS.name, "active_call": REGISTRY.get_active_id(),
                "phone_connected": REGISTRY.phone_connected(),
                "reply_pack": len(REPLY_PACK_BY_KEY)}


def log(event: str, **fields: object) -> None:
    """Metadata only. Never log message text, transcripts, or tokens."""
    entry = {"time": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
             "event": event, **{k: v for k, v in fields.items() if v is not None}}
    print(json.dumps(entry), flush=True)


def check_token(presented: str, expected: str) -> bool:
    if not expected:
        # Loopback-only dev mode without a token: allowed, but only on 127.0.0.1.
        return True
    if not presented or len(presented) != len(expected):
        return False
    return hmac.compare_digest(presented, expected)


class PairingManager:
    """One active 6-digit pairing code at a time.

    The plaintext code exists only in generate()'s return value. What is
    stored is a salted HMAC-SHA256 of the code, keyed with the server
    token, plus expiry and a failed-attempt count. Generating a new code
    invalidates the previous one; a successful redeem consumes the code
    (single-use); PAIRING_MAX_FAILED_ATTEMPTS failures invalidate it.
    All state transitions happen under the lock, so concurrent redeems
    cannot both succeed and attempts cannot be lost to a race.
    """

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self._salt: bytes | None = None
        self._digest: bytes | None = None
        self._expires_at: float | None = None
        self._failed_attempts = 0

    @staticmethod
    def _digest_for(token: str, salt: bytes, code: str) -> bytes:
        return hmac.new(token.encode(), salt + b":" + code.encode(),
                        hashlib.sha256).digest()

    def _clear_locked(self) -> None:
        self._salt = None
        self._digest = None
        self._expires_at = None
        self._failed_attempts = 0

    def generate(self, token: str, ttl_seconds: float = PAIRING_TTL_SECONDS,
                 now: float | None = None) -> tuple[str, float]:
        """Mint a fresh code, invalidating any previous one.

        Returns (code, expires_at_unix). The caller must already be
        authenticated; this is the only place the plaintext exists.
        """
        code = f"{secrets.randbelow(1_000_000):06d}"
        salt = secrets.token_bytes(16)
        digest = self._digest_for(token, salt, code)
        expires_at = (time.time() if now is None else now) + ttl_seconds
        with self.lock:
            self._salt = salt
            self._digest = digest
            self._expires_at = expires_at
            self._failed_attempts = 0
        return code, expires_at

    def redeem(self, code: object, token: str,
               now: float | None = None) -> bool:
        """True exactly once, for the right code inside its lifetime.

        Wrong, malformed, expired, reused and no-code all return False
        identically; the handler maps every False to the same generic
        401, so the response is never an oracle for which case hit.
        """
        now = time.time() if now is None else now
        with self.lock:
            if self._salt is None or self._digest is None \
                    or self._expires_at is None:
                return False
            if now >= self._expires_at:
                self._clear_locked()
                return False
            well_formed = isinstance(code, str) and len(code) == 6 \
                and code.isascii() and code.isdigit()
            candidate = self._digest_for(
                token, self._salt, code if isinstance(code, str) else "")
            if well_formed and hmac.compare_digest(candidate, self._digest):
                self._clear_locked()   # single-use: consumed atomically
                return True
            self._failed_attempts += 1
            if self._failed_attempts >= PAIRING_MAX_FAILED_ATTEMPTS:
                self._clear_locked()
            return False


# ---------------------------------------------------------------------------
# Audio helpers (stdlib only)
# ---------------------------------------------------------------------------

def rms(samples: bytes) -> float:
    if not samples:
        return 0.0
    n = len(samples) // 2
    total = 0
    for (v,) in struct.iter_unpack("<h", samples[: n * 2]):
        total += v * v
    return math.sqrt(total / max(n, 1)) / 32768.0


class Vad:
    """Energy VAD with hangover. Silero VAD replaces this when installed;
    the interface (feed -> 'speech' | 'silence', plus ended_turn) stays."""

    def __init__(self, threshold: float = 0.02) -> None:
        self.threshold = threshold
        self.in_speech = False
        self.speech_ms = 0
        self.silence_ms = 0

    def feed(self, pcm: bytes) -> str:
        loud = rms(pcm) >= self.threshold
        if loud:
            self.in_speech = True
            self.speech_ms += 20
            self.silence_ms = 0
            return "speech"
        if self.in_speech:
            self.silence_ms += 20
            if self.silence_ms >= int(SILENCE_END_SECONDS * 1000):
                self.in_speech = False
                return "turn_end"
        return "silence"

    def reset(self) -> None:
        self.in_speech = False
        self.speech_ms = 0
        self.silence_ms = 0


def truncate_reply(text: str, max_words: int = CALL_REPLY_MAX_WORDS) -> str:
    words = text.split()
    if len(words) <= max_words:
        return text.strip()
    return " ".join(words[:max_words]).strip() + "."


# ---------------------------------------------------------------------------
# STT / TTS adapters (optional deps, lazy import, mock fallback)
# ---------------------------------------------------------------------------

class NullStt:
    name = "null (not installed)"

    def transcribe(self, pcm: bytes, lang: str = "en") -> str:
        return ""  # No STT available: the turn is skipped, the call stays up.


class FasterWhisperStt:
    name = "faster-whisper"

    def __init__(self) -> None:
        from faster_whisper import WhisperModel  # type: ignore
        model = os.environ.get("COCO_VOICE_WHISPER_MODEL", "tiny")
        self.model = WhisperModel(model, device="cpu", compute_type="int8")

    def transcribe(self, pcm: bytes, lang: str = "en") -> str:
        import io
        import wave
        buf = io.BytesIO()
        with wave.open(buf, "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(SAMPLE_RATE)
            w.writeframes(pcm)
        buf.seek(0)
        segments, _ = self.model.transcribe(buf, language=None if lang == "auto" else lang)
        return " ".join(s.text for s in segments).strip()


class NullTts:
    """No TTS installed: returns a short tone of the right duration so the
    audio path (framing, playback, timing) is exercised end to end."""
    name = "null (not installed)"

    def speak(self, text: str) -> bytes:
        seconds = max(0.4, min(len(text.split()) * 0.4, 10.0))
        n = int(seconds * SAMPLE_RATE)
        out = bytearray()
        for i in range(n):
            v = int(12000 * math.sin(2 * math.pi * 660 * i / SAMPLE_RATE))
            out += struct.pack("<h", v)
        return bytes(out)


class PiperTts:
    name = "piper"

    def __init__(self, voice: str) -> None:
        from piper import PiperVoice  # type: ignore
        self.voice = PiperVoice.load(voice)

    def speak(self, text: str) -> bytes:
        chunks = []
        for chunk in self.voice.synthesize(text):
            chunks.append(chunk.audio_int16_bytes)
        return b"".join(chunks)


class EspeakTts:
    name = "espeak"

    def speak(self, text: str) -> bytes:
        import subprocess
        import tempfile
        with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as f:
            path = f.name
        subprocess.run(["espeak-ng", "-v", "en", "-s", "170", "-w", path, text],
                       check=True, capture_output=True, timeout=30)
        import wave
        with wave.open(path, "rb") as w:
            raw = w.readframes(w.getnframes())
            rate, ch = w.getframerate(), w.getnchannels()
        os.unlink(path)
        if rate == SAMPLE_RATE and ch == 1:
            return raw
        # Naive resample to 16 kHz mono (nearest sample); Piper is preferred.
        step = rate / SAMPLE_RATE
        out = bytearray()
        frames = len(raw) // (2 * ch)
        for i in range(int(frames / step)):
            idx = int(i * step) * ch
            out += raw[idx * 2: idx * 2 + 2]
        return bytes(out)


def build_stt(kind: str):
    if kind == "null":
        return NullStt()
    if kind == "faster-whisper":
        return FasterWhisperStt()
    try:
        return FasterWhisperStt()
    except Exception as exc:  # noqa: BLE001 - optional dep
        log("stt_fallback", reason=str(exc)[:120])
        return NullStt()


def build_tts(kind: str, piper_voice: str):
    if kind == "null":
        return NullTts()
    if kind == "piper" and piper_voice:
        return PiperTts(piper_voice)
    if kind == "espeak":
        return EspeakTts()
    if piper_voice:
        try:
            return PiperTts(piper_voice)
        except Exception as exc:  # noqa: BLE001 - optional dep
            log("tts_fallback", reason=str(exc)[:120])
    try:
        import shutil
        if shutil.which("espeak-ng"):
            return EspeakTts()
    except Exception:  # noqa: BLE001
        pass
    return NullTts()


STT = None  # set in main()
TTS = None  # set in main()


# ---------------------------------------------------------------------------
# Brain: trigger text first, then webhook, else built-in short replies.
# The server never executes Tier 2/3 actions; it returns voice_allow.
# ---------------------------------------------------------------------------

ALLOW_WORDS = {"allow", "yes", "haan", "ha", "ok", "okay", "theek hai", "kar do", "yes do it",
               "हाँ", "हो", "ठीक आहे", "चालेल", "कर दो"}
DENY_WORDS = {"no", "nahi", "nahin", "don't", "dont", "ruk jao", "stop", "cancel",
              "नहीं", "नको", "थांब", "बंद करा", "नाही"}

# Approval synonyms anywhere in the utterance, word boundaries only.
# Showcase 2026-12-13: Pollar said "approve" / "I am approving it
# allow" and no voice_allow was recorded, brain answered instead.
_ALLOW_RE = re.compile(
    r"\b(allow|allowed|allowing|approve|approved|approving|approval|"
    r"go ahead|proceed|permission granted|yes|haan|manzoor|manjur|"
    r"anumati|theek hai|kar do|chalega|chalel)\b"
    r"|हाँ|मंज़ूर|मंजूर|अनुमती|चालेल|ठीक आहे|कर दो")
# Negation first: "do not approve" / "not approved" is a deny, never
# an allow, even though it contains an approval word.
_NEGATED_APPROVAL_RE = re.compile(
    r"\b(do not|don't|dont|not|no|never|nahi|nahin)\s+"
    r"(approve|approved|approving|approval|allow|allowed|proceed)\b"
    r"|\b(disapprove|disapproved|reject|rejected)\b"
    r"|मंज़ूर नहीं|मंजूर नाही|अनुमती नाही")
_DENY_RE = re.compile(
    r"^(no|nahi|nahin|ruk|stop|cancel)\b"
    r"|\b(cancel|stop|mat karo|ruk jao)\b"
    r"|नहीं|नको|थांब|बंद करा|नाही")


def is_allow(text: str) -> bool:
    low = text.strip().lower()
    if _NEGATED_APPROVAL_RE.search(low):
        return False
    return low in ALLOW_WORDS or bool(_ALLOW_RE.search(low))


def is_deny(text: str) -> bool:
    low = text.strip().lower()
    if _NEGATED_APPROVAL_RE.search(low):
        return True
    return low in DENY_WORDS or bool(_DENY_RE.search(low))


def is_thanks(text: str) -> bool:
    low = text.lower()
    return any(w in low for w in ("thank", "shukriya", "dhanyavad"))


class Brain:
    def __init__(self, webhook_url: str = "") -> None:
        self.webhook_url = webhook_url

    def reply(self, call: "CallRecord", user_text: str) -> str:
        return self.reply_with_key(call, user_text)[0]

    def reply_with_key(self, call: "CallRecord",
                       user_text: str) -> tuple[str, str | None]:
        if self.webhook_url:
            try:
                req = urllib.request.Request(
                    self.webhook_url,
                    data=json.dumps({
                        "call_id": call.call_id, "source": call.source,
                        "tier": call.tier, "action_id": call.action_id,
                        "transcript": user_text,
                    }).encode(),
                    headers={"Content-Type": "application/json"}, method="POST")
                with urllib.request.urlopen(req, timeout=20) as resp:
                    data = json.loads(resp.read().decode())
                reply = str(data.get("reply", "")).strip()
                if reply:
                    return reply, None   # free-form: no pack entry
            except Exception as exc:  # noqa: BLE001 - brain is best-effort
                log("brain_webhook_failed", call_id=call.call_id, reason=str(exc)[:120])
        return self._local_reply(call, user_text)

    @staticmethod
    def _local_reply(call: "CallRecord",
                     user_text: str) -> tuple[str, str | None]:
        """Built-in replies. Every text here is in the standard reply
        pack (make_reply_pack.py), so each is spoken in Coco's real
        voice; the key selects the pre-rendered PCM."""
        low = user_text.lower()
        if is_thanks(user_text):
            return "Anytime.", "anytime"
        if is_deny(user_text):
            return "Okay, cancelled. I will not do that.", "cancelled_long"
        if is_allow(user_text) and call.action_id:
            return ("Done, noted as allowed for that one action only.",
                    "allowed")
        if any(w in low for w in ("can you speak", "speak now",
                                  "hearing the tone", "only tone")):
            return ("Yes, I can speak now. This is my real voice.",
                    "speak_now")
        if low.strip(" .!") in ("hello", "hi", "hello coco", "hi coco",
                                "hey coco", "hey"):
            return ("Hello Pollar, I can hear you. Tell me what you need.",
                    "hello")
        if "btc" in low or "bitcoin" in low:
            # Held generic: brain loop answers with live Coinbase price
            # inside the hold window (2026-12-13). If brain is down,
            # the generic noted reply speaks after the delay.
            return "Noted. I will send you the details in chat.", "noted"
        if "stock" in low or "gail" in low:
            return ("I will check your stocks and send you the latest "
                    "position in chat.", "stocks")
        return "Noted. I will send you the details in chat.", "noted"


# ---------------------------------------------------------------------------
# Call registry: one active call at a time, records kept in memory.
# ---------------------------------------------------------------------------

class CallRecord:
    def __init__(self, text: str, source: str, tier: int, action_id: str | None,
                 callback_url: str = "", audio_pcm: bytes | None = None) -> None:
        self.call_id = uuid.uuid4().hex[:12]
        self.text = text
        self.source = source
        self.tier = max(0, min(3, tier))
        self.action_id = action_id
        self.callback_url = callback_url
        self.state = "ringing"          # ringing|active|declined|missed|ended
        self.created_at = time.time()
        self.answered_at: float | None = None
        self.ended_at: float | None = None
        self.end_reason: str | None = None
        self.transcript: list[str] = []
        self.voice_allow: dict | None = None
        self.spoken_text: str | None = None
        self.replies: list[str] = []   # follow-up reply texts spoken
        self.pending_generic: int | None = None  # transcript index whose
        # generic reply is held for the brain loop (2026-12-13)
        self.last_activity_at = time.time()  # resets the no-reply timer
        # Pre-rendered trigger speech, memory only, cleared when the
        # call ends / is missed / declined. Never logged or persisted.
        self.audio_pcm: bytes | None = audio_pcm

    def public(self) -> dict:
        return {
            "call_id": self.call_id, "state": self.state, "source": self.source,
            "tier": self.tier, "action_id": self.action_id,
            "transcript": self.transcript, "voice_allow": self.voice_allow,
            "replies": self.replies,
            "pending_generic": self.pending_generic,
            "end_reason": self.end_reason,
        }


class Registry:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.calls: dict[str, CallRecord] = {}
        self.active_id: str | None = None
        self.pending_ring: CallRecord | None = None
        self.phone: "PhoneConnection | None" = None

    def get_active_id(self) -> str | None:
        with self.lock:
            return self.active_id

    def phone_connected(self) -> bool:
        with self.lock:
            return self.phone is not None and self.phone.alive

    def trigger(self, text: str, source: str, tier: int,
                action_id: str | None, callback_url: str,
                audio_pcm: bytes | None = None) -> tuple[CallRecord | None, str]:
        # A stale pending ring must never block (or later ring): expire first.
        self.expire_rings()
        with self.lock:
            if self.active_id is not None:
                return None, "BUSY"
            if self.pending_ring is not None:
                return None, "BUSY"
            call = CallRecord(text, source, tier, action_id, callback_url, audio_pcm)
            self.calls[call.call_id] = call
            self.pending_ring = call
            phone = self.phone if (self.phone is not None and self.phone.alive) else None
        # Expire on time even with no phone connected and no further
        # traffic: without this timer a queued ring would sit pending
        # until the phone next connects, however late that is.
        timer = threading.Timer(RING_TIMEOUT_SECONDS + 0.05, self.expire_rings)
        timer.daemon = True
        timer.start()
        if phone is not None:
            phone.push_ring(call)
            return call, "ringing"
        return call, "queued"

    def answer(self, call_id: str) -> CallRecord | None:
        # Answering a ring past its timeout must fail, not resurrect it.
        self.expire_rings()
        with self.lock:
            call = self.calls.get(call_id)
            if call is None or call.state != "ringing":
                return None
            if self.active_id is not None:
                return None
            call.state = "active"
            call.answered_at = time.time()
            self.active_id = call_id
            self.pending_ring = None
            return call

    def end(self, call_id: str, reason: str) -> CallRecord | None:
        with self.lock:
            call = self.calls.get(call_id)
            if call is None:
                return None
            if call.state in ("ended", "declined", "missed"):
                return call
            call.state = "ended" if call.state == "active" else reason
            call.audio_pcm = None
            call.ended_at = time.time()
            call.end_reason = reason
            if self.active_id == call_id:
                self.active_id = None
            if self.pending_ring is call:
                self.pending_ring = None
            return call

    def expire_rings(self) -> CallRecord | None:
        """Mark a pending ring missed once it passes the ring timeout.

        Called from the trigger timer, on phone hello (before any ring is
        pushed), on answer/trigger, and on HTTP reads, so a stale ring is
        never delivered late and never blocks a fresh trigger. If a phone
        is connected and ringing, it is told the call ended as missed; its
        echoed ``end`` is then a no-op (see PhoneConnection._control).
        """
        expired = None
        phone = None
        with self.lock:
            now = time.time()
            pending = self.pending_ring
            if pending and pending.state == "ringing" \
                    and now - pending.created_at > RING_TIMEOUT_SECONDS:
                pending.state = "missed"
                pending.audio_pcm = None
                pending.ended_at = now
                pending.end_reason = "missed"
                self.pending_ring = None
                expired = pending
                phone = self.phone
        if expired is not None:
            log("call_missed", call_id=expired.call_id, source=expired.source)
            if phone is not None and phone.alive:
                phone.send({"t": "end", "call_id": expired.call_id,
                            "reason": "missed"})
        return expired


REGISTRY = Registry()
BRAIN = Brain()

# Standard reply pack, loaded in main(): key -> PCM and exact text -> PCM.
REPLY_PACK_BY_KEY: dict[str, bytes] = {}
REPLY_PACK_BY_TEXT: dict[str, bytes] = {}


def load_reply_pack(replies_dir: str) -> int:
    """Load manifest.json + PCM files from replies_dir into the pack
    globals. Missing dir/manifest/entry is not an error: that reply
    falls back to the local TTS tone. Returns entries loaded."""
    global REPLY_PACK_BY_KEY, REPLY_PACK_BY_TEXT
    by_key: dict[str, bytes] = {}
    by_text: dict[str, bytes] = {}
    try:
        with open(os.path.join(replies_dir, "manifest.json"),
                  encoding="utf-8") as f:
            manifest = json.load(f)
    except Exception:  # noqa: BLE001 - pack is optional
        REPLY_PACK_BY_KEY, REPLY_PACK_BY_TEXT = by_key, by_text
        return 0
    entries = manifest.get("replies", manifest) \
        if isinstance(manifest, dict) else {}
    if not isinstance(entries, dict):
        entries = {}
    for key, entry in entries.items():
        if not isinstance(entry, dict):
            continue
        text = str(entry.get("text", "")).strip()
        fname = os.path.basename(str(entry.get("file", "")))
        if not text or not fname:
            continue
        try:
            with open(os.path.join(replies_dir, fname), "rb") as f:
                pcm = f.read()
        except Exception:  # noqa: BLE001 - skip missing entry
            continue
        if not pcm or len(pcm) % 2 or len(pcm) > MAX_TRIGGER_AUDIO_BYTES:
            continue
        by_key[str(key)] = pcm
        by_text[text] = pcm
    REPLY_PACK_BY_KEY, REPLY_PACK_BY_TEXT = by_key, by_text
    return len(by_key)


def decode_audio_b64(body: dict) -> tuple[bytes | None, tuple[int, dict] | None]:
    """Validate optional audio_pcm_b64 (trigger + speak share this):
    base64 string, non-empty even PCM, 15 s cap. Returns
    (pcm_or_None, error_response_or_None)."""
    raw = body.get("audio_pcm_b64")
    if raw is None:
        return None, None
    if not isinstance(raw, str):
        return None, (400, {"ok": False, "error": {
            "code": "INVALID_ARGUMENTS",
            "message": "audio_pcm_b64 must be a base64 string"}})
    if len(raw) > (MAX_TRIGGER_AUDIO_BYTES * 4 // 3) + 4:
        return None, (413, {"ok": False, "error": {
            "code": "AUDIO_TOO_LARGE",
            "message": f"audio exceeds {MAX_TRIGGER_AUDIO_SECONDS}s cap"}})
    try:
        pcm = base64.b64decode(raw, validate=True)
    except (binascii.Error, ValueError):
        return None, (400, {"ok": False, "error": {
            "code": "INVALID_ARGUMENTS",
            "message": "audio_pcm_b64 is not valid base64"}})
    if not pcm or len(pcm) % 2 or len(pcm) > MAX_TRIGGER_AUDIO_BYTES:
        return None, (413, {"ok": False, "error": {
            "code": "AUDIO_TOO_LARGE",
            "message": f"audio exceeds {MAX_TRIGGER_AUDIO_SECONDS}s cap"}})
    return pcm, None


# ---------------------------------------------------------------------------
# TCP voice protocol (phone <-> server)
# ---------------------------------------------------------------------------

FRAME_JSON = 0x01
FRAME_PCM = 0x02


def frame_json(obj: dict) -> bytes:
    payload = json.dumps(obj).encode()
    return struct.pack(">BI", FRAME_JSON, len(payload)) + payload


def frame_pcm(pcm: bytes) -> bytes:
    return struct.pack(">BI", FRAME_PCM, len(pcm)) + pcm


def read_frame(rfile) -> tuple[int, bytes] | None:
    header = rfile.read(5)
    if len(header) < 5:
        return None
    kind, length = struct.unpack(">BI", header)
    if length > 1_000_000:
        raise ValueError("frame too large")
    payload = rfile.read(length)
    if len(payload) < length:
        return None
    return kind, payload


class PhoneConnection:
    """One phone's long-lived TCP session. Pushes rings, runs call turns."""

    def __init__(self, sock: socket.socket, cfg: Config) -> None:
        self.sock = sock
        self.cfg = cfg
        self.rfile = sock.makefile("rb")
        self.wfile = sock.makefile("wb")
        self.send_lock = threading.Lock()
        self.session = uuid.uuid4().hex[:12]
        self.device = "unknown"
        self.sdk = 0
        self.call: CallRecord | None = None
        self.alive = True
        self.speaking_until = 0.0   # playback end estimate, for speak push

    def send(self, obj: dict) -> bool:
        try:
            with self.send_lock:
                self.wfile.write(frame_json(obj))
                self.wfile.flush()
            return True
        except Exception:  # noqa: BLE001 - peer gone
            self.alive = False
            return False

    def send_pcm(self, pcm: bytes) -> bool:
        try:
            with self.send_lock:
                for i in range(0, len(pcm), FRAME_BYTES):
                    chunk = pcm[i: i + FRAME_BYTES]
                    if len(chunk) < FRAME_BYTES:
                        chunk = chunk + b"\x00" * (FRAME_BYTES - len(chunk))
                    self.wfile.write(frame_pcm(chunk))
                self.wfile.flush()
            return True
        except Exception:  # noqa: BLE001 - peer gone
            self.alive = False
            return False

    def push_ring(self, call: CallRecord) -> None:
        self.send({"t": "ring", "call_id": call.call_id, "text": call.text,
                   "source": call.source, "tier": call.tier})

    def speak(self, text: str, pcm: bytes | None = None,
              reply_key: str | None = None, record: bool = True) -> str:
        """Speak one short reply: truncated for calls, then PCM frames.

        Audio source, in order: pcm supplied by the caller (trigger
        speech or a pushed free-form reply, both pre-rendered in
        Coco's real voice), the standard reply pack (by reply_key,
        then exact text), else the local TTS engine, which in
        production is the null tone fallback. Returns the source used:
        "pushed" | "pack" | "tone" | "failed".
        """
        short = truncate_reply(text) if self.call else text
        source = "pushed" if pcm is not None else "tone"
        if pcm is None and reply_key and reply_key in REPLY_PACK_BY_KEY:
            pcm = REPLY_PACK_BY_KEY[reply_key]
            source = "pack"
        if pcm is None and short in REPLY_PACK_BY_TEXT:
            pcm = REPLY_PACK_BY_TEXT[short]
            source = "pack"
        self.send({"t": "speaking", "text": short})
        # Config first, same shape as the call.audio config packet.
        self.send({"t": "audio_config", "codec": "pcm_s16le", "rate": 16000,
                   "channels": 1})
        if pcm is None:
            try:
                pcm = TTS.speak(short)
            except Exception as exc:  # noqa: BLE001 - TTS is best-effort
                log("tts_failed", reason=str(exc)[:120])
                self.send({"t": "speaking_end", "duration_seconds": 0})
                return "failed"
        self.speaking_until = time.time() + len(pcm) / (SAMPLE_RATE * 2)
        if self.call is not None and record:
            self.call.replies.append(short)
            self.call.pending_generic = None
            self.call.last_activity_at = time.time()
        self.send_pcm(pcm)
        # Phone starts talkback listening after this; duration lets it
        # pace recognition after playback, not over Coco's voice.
        self.send({"t": "speaking_end",
                   "duration_seconds": round(len(pcm) / 32000, 3)})
        return source

    def run_turn(self, pcm: bytes, call: CallRecord) -> None:
        """One user utterance -> STT -> brain -> spoken reply. Returns the
        transcript to the caller via the record and the callback."""
        try:
            text = STT.transcribe(pcm).strip()
        except Exception as exc:  # noqa: BLE001 - STT is best-effort
            log("stt_failed", reason=str(exc)[:120])
            text = ""
        if not text:
            return
        self.handle_user_text(call, text)

    def handle_user_text(self, call: CallRecord, text: str) -> None:
        """One user utterance, already transcribed: tier gate, then reply.
        Shared by real STT turns and test transcript injection."""
        call.transcript.append(text)
        call.last_activity_at = time.time()
        log("turn", call_id=call.call_id, words=len(text.split()))
        if call.tier in (2, 3) and call.action_id and is_allow(text):
            if call.tier == 3:
                # Tier 3 needs a PIN elsewhere; record the voice, do not act.
                call.voice_allow = {"action_id": call.action_id, "tier": 3,
                                    "transcript": text, "needs_pin": True}
                self.send({"t": "voice_allow", "call_id": call.call_id,
                           "action_id": call.action_id, "transcript": text})
                self.speak("Noted. That one needs your PIN, I will ask "
                           "for it in chat.", reply_key="needs_pin")
                return
            call.voice_allow = {"action_id": call.action_id, "tier": 2, "transcript": text}
            self.send({"t": "voice_allow", "call_id": call.call_id,
                       "action_id": call.action_id, "transcript": text})
            reply, key = BRAIN.reply_with_key(call, text)
            self.speak(reply, reply_key=key)
            return
        if is_thanks(text):
            self.speak("Anytime.", reply_key="anytime")
            return
        if is_deny(text):
            self.speak("Okay, cancelled.", reply_key="cancelled")
            return
        reply, key = BRAIN.reply_with_key(call, text)
        if key == "noted":
            # Generic fallback: wait for the brain loop's real answer.
            # If a pushed reply is spoken in the window, stay silent.
            call.pending_generic = len(call.transcript) - 1
            replies_before = len(call.replies)
            transcript_before = len(call.transcript)

            def speak_generic_if_still_needed() -> None:
                if call.state != "active":
                    return
                if len(call.replies) > replies_before:
                    return  # brain already answered
                if len(call.transcript) > transcript_before:
                    return  # newer turn supersedes this one
                call.pending_generic = None
                self.speak(reply, reply_key=key)

            timer = threading.Timer(GENERIC_REPLY_DELAY_SECONDS,
                                    speak_generic_if_still_needed)
            timer.daemon = True
            timer.start()
            return
        self.speak(reply, reply_key=key)

    def run(self) -> None:
        try:
            first = read_frame(self.rfile)
            if first is None or first[0] != FRAME_JSON:
                return
            hello = json.loads(first[1].decode())
            if hello.get("t") != "hello" or not check_token(hello.get("token", ""), self.cfg.token):
                self.send({"t": "error", "code": "UNAUTHENTICATED"})
                return
            self.device = str(hello.get("device", "unknown"))[:80]
            self.sdk = int(hello.get("sdk", 0) or 0)
            # Expire BEFORE looking at the pending ring, and before this
            # phone is registered, so a ring queued while no phone was
            # connected is recorded missed instead of ringing late, and
            # the missed notice is not sent to the newly connecting phone.
            REGISTRY.expire_rings()
            with REGISTRY.lock:
                REGISTRY.phone = self
                pending = REGISTRY.pending_ring
                if pending is not None and pending.state != "ringing":
                    pending = None
            self.send({"t": "hello_ok", "session": self.session})
            log("phone_connected", device=self.device, sdk=self.sdk)
            if pending is not None:
                self.push_ring(pending)
            self.loop()
        except Exception as exc:  # noqa: BLE001 - one bad phone must not kill the server
            log("phone_error", reason=str(exc)[:160])
        finally:
            self.alive = False
            with REGISTRY.lock:
                if REGISTRY.phone is self:
                    REGISTRY.phone = None
            if self.call is not None:
                REGISTRY.end(self.call.call_id, "error")
                self._callback(self.call)
            try:
                self.sock.close()
            except Exception:  # noqa: BLE001
                pass
            log("phone_disconnected", device=self.device)

    def loop(self) -> None:
        """One long-lived phone session (protocol: the phone keeps one
        connection and the server pushes rings over it). Ending a call
        ends only the call, never the session: Android's read loop keeps
        running after onEnd, so the next ring goes over this same socket
        with no reconnect. Per-call state resets between calls."""
        vad = Vad()
        utter = bytearray()
        talking = False
        last_heard = time.time()
        call_start = None
        timed_call_id = None
        while self.alive:
            REGISTRY.expire_rings()
            try:
                frame = read_frame(self.rfile)
            except Exception:  # noqa: BLE001 - peer gone
                break
            if frame is None:
                break
            kind, payload = frame
            if kind == FRAME_JSON:
                try:
                    msg = json.loads(payload.decode())
                except Exception:  # noqa: BLE001
                    continue
                if self._control(msg, vad, utter):
                    last_heard = time.time()
                if msg.get("t") in ("end", "decline"):
                    # Call over; session stays open for the next ring.
                    vad.reset()
                    utter.clear()
                    talking = False
                    call_start = None
                    timed_call_id = None
                    last_heard = time.time()
            elif kind == FRAME_PCM:
                if self.call is None:
                    continue
                last_heard = time.time()
                utter += payload
                state = vad.feed(payload)
                if state == "speech":
                    talking = True
                elif state == "turn_end" and talking and len(utter) > 0:
                    pcm, utter = bytes(utter), bytearray()
                    vad.reset()
                    talking = False
                    self.run_turn(pcm, self.call)
            if self.call is not None:
                if timed_call_id != self.call.call_id:
                    # New call on this session: fresh timers, or the
                    # previous call's start would time this one out.
                    timed_call_id = self.call.call_id
                    call_start = time.time()
                    last_heard = time.time()
                if time.time() - call_start > MAX_CALL_SECONDS:
                    self._end_call(self.call, "timeout")
                    vad.reset()
                    utter.clear()
                    talking = False
                    call_start = None
                    timed_call_id = None
                    continue
                if (time.time() - max(last_heard, self.call.last_activity_at)
                        > NO_REPLY_SECONDS and self.call.state == "active"):
                    self._end_call(self.call, "timeout")
                    vad.reset()
                    utter.clear()
                    talking = False
                    call_start = None
                    timed_call_id = None
                    continue

    def _control(self, msg: dict, vad: Vad, utter: bytearray) -> bool:
        """Handle one control message. Returns True when Pollar was
        heard (accepted transcript), so the no-reply timer resets."""
        t = msg.get("t")
        if t in ("answer", "decline", "end", "talk_start", "talk_end", "transcript"):
            # Diagnosability only: type + call_id, never text/token.
            log("control_received", msg_type=t,
                call_id=str(msg.get("call_id", "")) or None)
        if t == "answer":
            call = REGISTRY.answer(str(msg.get("call_id", "")))
            if call is None:
                self.send({"t": "error", "code": "NOT_FOUND"})
                return
            self.call = call
            self.send({"t": "call_started", "call_id": call.call_id, "mode": "call"})
            log("call_answered", call_id=call.call_id, source=call.source)
            call.spoken_text = call.text
            audio_pcm, call.audio_pcm = call.audio_pcm, None
            self.speak(call.text, pcm=audio_pcm, record=False)
        elif t == "decline":
            with REGISTRY.lock:
                existing = REGISTRY.calls.get(str(msg.get("call_id", "")))
                was_ringing = existing is not None and existing.state == "ringing"
            call = REGISTRY.end(str(msg.get("call_id", "")), "declined") if was_ringing else None
            if call is not None:
                self.send({"t": "end", "call_id": call.call_id, "reason": "declined"})
                self._callback(call)
                log("call_declined", call_id=call.call_id)
        elif t == "talk_start":
            if self.call is None:
                call = CallRecord("", "talk", 0, None)
                call.state = "active"
                call.answered_at = time.time()
                with REGISTRY.lock:
                    REGISTRY.calls[call.call_id] = call
                    REGISTRY.active_id = call.call_id
                self.call = call
                self.send({"t": "call_started", "call_id": call.call_id, "mode": "talk"})
            vad.reset()
            utter.clear()
        elif t == "talk_end":
            if self.call is not None and len(utter) > 0:
                pcm, utter = bytes(utter), bytearray()
                vad.reset()
                self.run_turn(pcm, self.call)
        elif t == "transcript":
            # Talkback: on-device Android STT final transcript. Only the
            # active call on this connection may speak; anything else is
            # rejected without touching the call record.
            call_id = str(msg.get("call_id", ""))
            text = str(msg.get("text", "")).strip()
            if (self.call is None or self.call.call_id != call_id
                    or self.call.state != "active" or not text
                    or len(text) > 500 or msg.get("final") is False):
                self.send({"t": "error", "code": "TRANSCRIPT_REJECTED"})
                return False
            self.handle_user_text(self.call, text)
            return True
        elif t == "client_error":
            # Non-fatal phone-side error (e.g. recognizer failure).
            # Code only, sanitised; never text/transcript/token.
            code = re.sub(r"[^A-Za-z0-9_-]", "", str(msg.get("code", "")))[:64]
            log("client_error", code=code or "unknown",
                call_id=self.call.call_id if self.call else None)
            return False
        elif t == "inject_transcript":
            if not self.cfg.allow_test_inject:
                self.send({"t": "error", "code": "FORBIDDEN"})
                return
            if self.call is not None:
                # Inject straight into the brain path (test only).
                text = str(msg.get("text", ""))
                self.handle_user_text(self.call, text)
        elif t == "end":
            if self.call is not None:
                self._end_call(self.call, str(msg.get("reason", "done")))
            else:
                # No active call here. Two cases: the phone hung up while
                # still ringing (end the pending ring so it cannot ring
                # later or block triggers), or this is Android echoing
                # our own server-sent "end" back (onEnd -> endCall ->
                # client.end). The echo must get NO reply, or the two
                # sides would bounce "end" at each other forever.
                call_id = str(msg.get("call_id", ""))
                with REGISTRY.lock:
                    pending = REGISTRY.pending_ring
                    ringing_hangup = pending is not None and pending.call_id == call_id \
                        and pending.state == "ringing"
                if ringing_hangup:
                    call = REGISTRY.end(call_id, "declined")
                    if call is not None:
                        self.send({"t": "end", "call_id": call.call_id,
                                   "reason": "declined"})
                        self._callback(call)
                        log("call_declined", call_id=call.call_id)

        return False

    def _end_call(self, call: CallRecord, reason: str) -> None:
        if self.call is not call:
            return  # already ended (e.g. HTTP end raced the phone end)
        REGISTRY.end(call.call_id, reason)
        self.send({"t": "end", "call_id": call.call_id, "reason": reason})
        log("call_ended", call_id=call.call_id, reason=reason,
            turns=len(call.transcript))
        self._callback(call)
        self.call = None

    def _callback(self, call: CallRecord) -> None:
        url = call.callback_url or self.cfg.callback_url
        if not url:
            return
        try:
            req = urllib.request.Request(
                url, data=json.dumps(call.public()).encode(),
                headers={"Content-Type": "application/json"}, method="POST")
            with urllib.request.urlopen(req, timeout=10) as resp:
                resp.read()
        except Exception as exc:  # noqa: BLE001 - callback is best-effort
            log("callback_failed", call_id=call.call_id, reason=str(exc)[:120])


class VoiceTCPServer(socketserver.ThreadingTCPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, cfg: Config) -> None:
        self.cfg = cfg
        super().__init__(addr, _PhoneHandler)


class _PhoneHandler(socketserver.BaseRequestHandler):
    def handle(self) -> None:
        PhoneConnection(self.request, self.server.cfg).run()  # type: ignore[attr-defined]


# ---------------------------------------------------------------------------
# HTTP API
# ---------------------------------------------------------------------------

class Handler(BaseHTTPRequestHandler):
    cfg: Config = None  # type: ignore

    def log_message(self, *args) -> None:  # quiet: we log JSON ourselves
        pass

    def _auth(self) -> bool:
        presented = (self.headers.get("Authorization") or "")[7:] \
            if (self.headers.get("Authorization") or "").startswith("Bearer ") else ""
        return check_token(presented, self.cfg.token)

    def _json(self, status: int, obj: dict) -> None:
        body = json.dumps(obj).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0 or length > 1_000_000:
            return {}
        try:
            return json.loads(self.rfile.read(length).decode())
        except Exception:  # noqa: BLE001
            return {}

    def do_GET(self) -> None:  # noqa: N802 - http.server naming
        if not self._auth():
            return self._json(401, {"ok": False, "error": {"code": "UNAUTHENTICATED"}})
        REGISTRY.expire_rings()
        if self.path == "/health":
            return self._json(200, self.cfg.public())
        if self.path == "/calls":
            with REGISTRY.lock:
                calls = [c.public() for c in sorted(
                    REGISTRY.calls.values(), key=lambda c: c.created_at, reverse=True)]
            return self._json(200, {"ok": True, "calls": calls})
        m = re.match(r"^/call/([0-9a-f]+)$", self.path)
        if m:
            with REGISTRY.lock:
                call = REGISTRY.calls.get(m.group(1))
            if call is None:
                return self._json(404, {"ok": False, "error": {"code": "NOT_FOUND"}})
            return self._json(200, {"ok": True, "call": call.public()})
        return self._json(404, {"ok": False, "error": {"code": "UNKNOWN_ACTION"}})

    def _pair(self) -> None:
        """POST /pair {code} -> {ok, token, host, port}.

        The ONLY unauthenticated route: the 6-digit code is the
        credential. Every failure (wrong, expired, reused, no active
        code, malformed, or no token configured) is the same generic
        401 after a small delay, so it cannot be probed as an oracle
        or brute-forced quickly. The delay runs outside the pairing
        lock, so it never blocks a legitimate redeem.
        """
        body = self._read_json()
        code = body.get("code") if isinstance(body, dict) else None
        if not self.cfg.token or not self.cfg.pairing.redeem(code, self.cfg.token):
            log("pairing_failed")
            if PAIRING_FAILURE_DELAY_SECONDS > 0:
                time.sleep(PAIRING_FAILURE_DELAY_SECONDS)
            return self._json(401, {"ok": False,
                                    "error": {"code": "PAIRING_FAILED"}})
        log("pairing_succeeded")
        return self._json(200, {"ok": True, "token": self.cfg.token,
                                "host": self.cfg.host, "port": self.cfg.port})

    def _pair_code(self) -> None:
        """POST /pair/code (Bearer required) -> {ok, code, expires_at,
        expires_in_seconds}. Minting invalidates any previous code.
        With no token configured (loopback dev) there is nothing to
        provision, so pairing is unavailable rather than handing out
        an empty token; note _auth() passes tokenless in dev mode,
        hence the explicit token check here."""
        self._read_json()   # drain any body; none is required
        if not self.cfg.token:
            return self._json(503, {"ok": False,
                                    "error": {"code": "PAIRING_UNAVAILABLE"}})
        code, expires_at = self.cfg.pairing.generate(self.cfg.token)
        log("pairing_code_generated", expires_in_seconds=PAIRING_TTL_SECONDS)
        return self._json(200, {"ok": True, "code": code,
                                "expires_at": int(expires_at),
                                "expires_in_seconds": PAIRING_TTL_SECONDS})

    def _speak(self, call_id: str) -> None:
        """POST /call/{id|active}/speak {text, audio_pcm_b64?}.

        Free-form reply push: Coco in chat renders a reply in her real
        voice and pushes it into the live call. Active call on the
        connected phone only; waits for any current speech to finish
        (bounded) instead of overlapping it; records the reply and
        resets the no-reply timer. Text without audio falls back to
        the reply pack, then tone.
        """
        body = self._read_json()
        text = str(body.get("text", "")).strip()
        if not text or len(text) > 500:
            return self._json(400, {"ok": False, "error": {
                "code": "INVALID_ARGUMENTS",
                "message": "text is required (max 500 chars)"}})
        audio_pcm, audio_error = decode_audio_b64(body)
        if audio_error is not None:
            return self._json(audio_error[0], audio_error[1])
        if call_id == "active":
            call_id = REGISTRY.get_active_id() or ""
        # Wait out current playback (trigger/reply speech), bounded;
        # the call may end meanwhile, which is a clean 409.
        deadline = time.time() + 25
        while True:
            with REGISTRY.lock:
                call = REGISTRY.calls.get(call_id)
                phone = REGISTRY.phone
            if call is None:
                return self._json(404, {"ok": False, "error": {
                    "code": "NOT_FOUND"}})
            if (call.state != "active" or phone is None or not phone.alive
                    or phone.call is not call):
                return self._json(409, {"ok": False, "error": {
                    "code": "NOT_ACTIVE",
                    "message": "call is not active on the phone"}})
            wait = phone.speaking_until - time.time()
            if wait <= 0:
                break
            if time.time() + wait > deadline:
                return self._json(409, {"ok": False, "error": {
                    "code": "BUSY_SPEAKING",
                    "message": "Coco is still speaking"}})
            time.sleep(min(wait, 0.25))
        source = phone.speak(text, pcm=audio_pcm)
        call.last_activity_at = time.time()
        log("speak_pushed", call_id=call.call_id, source=source,
            words=len(text.split()),
            audio_seconds=round(len(audio_pcm) / (SAMPLE_RATE * 2), 2)
            if audio_pcm else 0)
        return self._json(200, {"ok": True, "call_id": call.call_id,
                                "source": source,
                                "call": call.public()})

    def do_POST(self) -> None:  # noqa: N802 - http.server naming
        if self.path == "/pair":
            return self._pair()
        if not self._auth():
            return self._json(401, {"ok": False, "error": {"code": "UNAUTHENTICATED"}})
        if self.path == "/pair/code":
            return self._pair_code()
        if self.path == "/call/trigger":
            body = self._read_json()
            text = str(body.get("text", "")).strip()
            if not text:
                return self._json(400, {"ok": False, "error": {"code": "INVALID_ARGUMENTS",
                                                              "message": "text is required"}})
            source = str(body.get("source", "update"))[:64]
            try:
                tier = int(body.get("tier", 0))
            except (TypeError, ValueError):
                tier = 0
            action_id = body.get("action_id")
            audio_pcm, audio_error = decode_audio_b64(body)
            if audio_error is not None:
                return self._json(audio_error[0], audio_error[1])
            call, state = REGISTRY.trigger(
                text, source, tier,
                str(action_id)[:128] if action_id else None,
                str(body.get("callback_url", ""))[:512],
                audio_pcm=audio_pcm)
            if call is None:
                return self._json(409, {"ok": False, "error": {"code": state,
                                                              "message": "a call is already active"}})
            log("call_triggered", call_id=call.call_id, source=source, tier=tier,
                audio_seconds=round(len(audio_pcm) / (SAMPLE_RATE * 2), 2) if audio_pcm else 0)
            return self._json(202, {"ok": True, "call_id": call.call_id, "state": state})
        m = re.match(r"^/call/([0-9a-f]+|active)/speak$", self.path)
        if m:
            return self._speak(m.group(1))
        m = re.match(r"^/call/([0-9a-f]+)/end$", self.path)
        if m:
            body = self._read_json()
            call = REGISTRY.end(m.group(1), str(body.get("reason", "done"))[:32])
            if call is None:
                return self._json(404, {"ok": False, "error": {"code": "NOT_FOUND"}})
            phone = REGISTRY.phone
            if phone is not None and phone.call is call:
                phone.send({"t": "end", "call_id": call.call_id, "reason": "done"})
                phone.call = None
            return self._json(200, {"ok": True, "call": call.public()})
        return self._json(404, {"ok": False, "error": {"code": "UNKNOWN_ACTION"}})


def main() -> None:
    global STT, TTS, BRAIN
    parser = argparse.ArgumentParser(description="Coco voice server")
    parser.add_argument("--host", default=None)
    parser.add_argument("--port", type=int, default=None)
    parser.add_argument("--allow-test-inject", action="store_true",
                        help="TEST ONLY: let the phone client inject transcripts.")
    args = parser.parse_args()
    cfg = Config(args)
    STT = build_stt(cfg.stt_engine)
    TTS = build_tts(cfg.tts_engine, cfg.piper_voice)
    BRAIN = Brain(cfg.brain_url)
    Handler.cfg = cfg
    pack_count = load_reply_pack(cfg.replies_dir)
    log("reply_pack_loaded", entries=pack_count)

    http_server = ThreadingHTTPServer((cfg.host, cfg.port), Handler)
    tcp_server = VoiceTCPServer((cfg.host, cfg.port + 1), cfg)
    threading.Thread(target=tcp_server.serve_forever, daemon=True).start()
    log("server_started", host=cfg.host, http_port=cfg.port,
        tcp_port=cfg.port + 1, stt=STT.name, tts=TTS.name,
        brain="webhook" if cfg.brain_url else "local",
        test_inject=cfg.allow_test_inject)
    print(f"[coco-voice] HTTP on {cfg.host}:{cfg.port}, voice TCP on "
          f"{cfg.host}:{cfg.port + 1}. Ctrl+C to stop.", flush=True)
    try:
        http_server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        tcp_server.shutdown()
        http_server.shutdown()


if __name__ == "__main__":
    main()
