# Coco voice server

Phase 1 (push-to-talk) and Phase 2 (Coco calls Pollar) for the Linktou
call bridge. Stdlib-only Python, no audio stored anywhere.

Wire protocol: `../docs/protocol/coco-call.md`

## What it does

- HTTP API for Coco (or any authorised caller) to trigger a call:
  `POST /call/trigger` with `{text, source, tier, action_id?,
  audio_pcm_b64?}`. The phone rings; Pollar answers or declines.
  One active call at a time, no auto-redial: a missed call stays
  missed. `audio_pcm_b64` is optional pre-rendered trigger speech
  (PCM s16le 16 kHz mono, max 15 s), held in memory for that one
  call, played on answer instead of the local TTS tone, and cleared
  on answer/end/missed/declined. This is how Coco's real voice
  (rendered on the VM, never a substitute TTS) reaches the call.
  `ring.py` is the helper Coco uses: it renders, converts, and
  triggers over SSH so the server token never leaves the VPS.
- TCP voice sessions with the Linktou Android app: PCM s16le 16 kHz
  mono, the same framing as `call.audio`.
- Voice pipeline: pre-rendered trigger speech (above) is live, and
  follow-up replies speak in Coco's real voice two ways, never a
  substitute TTS:
  1. **Standard reply pack**: the built-in replies (allowed,
     cancelled, needs PIN, noted, hello, BTC/stocks, anytime) are
     pre-rendered on the VM by `make_reply_pack.py` into
     `replies/*.pcm` + `manifest.json` (key -> text/file). The
     server loads the pack at startup (`COCO_VOICE_REPLIES_DIR`,
     default `./replies`); a missing entry falls back to the null
     tone, never silence. Health reports `reply_pack` entries.
  2. **Free-form reply push**: `POST /call/{id|active}/speak`
     `{text, audio_pcm_b64?}` (Bearer auth, active call only, 15 s
     PCM cap) speaks a rendered reply into the live call, waiting
     for current speech to finish, recording it in the call's
     `replies`, and resetting the no-reply timer. `speak.py` is
     the helper: it renders on the VM and pushes over SSH so the
     token never leaves the VPS. This is brain-in-chat, not an
     automatic loop: Coco reads the transcript, composes, pushes.
  Talkback transcripts arrive from Android on-device recognition;
  server STT remains NullStt in production. An optional
  `COCO_BRAIN_URL` webhook can answer follow-up turns (its replies
  are free-form text, so they speak via pack exact-match or tone
  unless pushed with audio).
- Permission tiers 0–3 enforced in code. A voice "allow" covers only
  the one pending action just asked about. Tier 3 is never executed by
  the server; the voice allow is returned with `needs_pin: true`.

## Run it (local test)

```sh
cd coco-voice-server
COCO_VOICE_TOKEN=test-token python3 server.py --host 127.0.0.1 --port 53330 --allow-test-inject
```

HTTP on `:53330`, voice TCP on `:53331`. Then in another shell:

```sh
python3 fake_phone.py --auto-answer --say "allow"
curl -H "Authorization: Bearer test-token" -H "Content-Type: application/json" \
  -d '{"text":"Your GAIL order filled at 196 rupees.","source":"stocks_buy","tier":2,"action_id":"act-1"}' \
  http://127.0.0.1:53330/call/trigger
curl -H "Authorization: Bearer test-token" http://127.0.0.1:53330/calls
```

## Run it (VPS, production path)

```sh
# On the VPS, bind the Tailscale IP only. Never 0.0.0.0.
COCO_VOICE_HOST=<voice-server-tailscale-ip> COCO_VOICE_PORT=53330 \
COCO_VOICE_TOKEN=<long-random-secret> \
COCO_BRAIN_URL=<optional webhook> \
python3 server.py
```

## Pairing the phone (no long token to type)

The phone provisions itself with a 6-digit code instead of the
64-char token. On the VPS, with the server running:

```sh
set -a; . /opt/coco-voice-server/coco-voice.env; set +a
python3 /opt/coco-voice-server/pair_code.py
```

That calls authenticated `POST /pair/code` and prints only the code
and its expiry (IST); the token is never printed. Type the code into
the Linktou app within 15 minutes: the app exchanges it via
`POST /pair` (the only unauthenticated route) for `{token, host,
port}` and stores them. The code is single-use, only one is active
at a time (minting a new one invalidates the old), 5 wrong attempts
invalidate it, and every failure returns the same generic
`401 PAIRING_FAILED`. Only a salted HMAC of the code is kept in
memory, never the plaintext. With no token configured (loopback
dev), pairing is unavailable: `/pair/code` returns 503 and `/pair`
the generic 401.

For real speech, install the optional deps
(`requirements-optional.txt`) and set `COCO_VOICE_PIPER_VOICE` to an
`.onnx` voice file. Without them the server still rings, answers, and
returns transcripts; its spoken replies are tones of the right duration.

## Tests

```sh
python3 -m unittest test_server -v
```

30 tests, stdlib only: auth, trigger validation, full call flow with
voice allow, decline, push-to-talk, Tier 3 PIN rule, reply truncation,
and pairing (success/reuse, wrong code, expiry, 5-attempt lockout,
new code invalidates old, auth boundaries, the `pair_code.py` script,
tokenless dev mode). They start the real server on loopback ports and
drive it with a raw-socket phone client.

## Files

| File | What it is |
| --- | --- |
| `server.py` | The server: HTTP API, TCP voice, VAD, STT/TTS adapters, tiers |
| `test_server.py` | Unit + end-to-end tests (stdlib `unittest`) |
| `fake_phone.py` | Test client that answers rings like the Android app will |
| `pair_code.py` | Admin helper: mint a 6-digit pairing code on the running server |
| `config.example.env` | Every setting, with the production values explained |
| `requirements-optional.txt` | faster-whisper, Piper (both optional) |
| `ring.py` / `ring_remote.py` | Ring helper (VM renders, VPS triggers) |
| `speak.py` / `speak_remote.py` | Free-form reply push into a live call |
| `make_reply_pack.py` | Renders the standard reply pack in Coco's voice |
| `replies/` | Reply pack PCM + manifest (deploy to VPS, restart) |

## What it is not

- It is not a Linktou peer, so it cannot drive `call.audio` itself:
  that needs an active telecom call and a Linktou peer PC (see
  `docs/protocol/coco-call.md` §1). The virtual Coco call uses the
  in-app VoIP path with identical PCM framing.
- It does not store audio, transcripts in logs, or tokens. Call
  records live in memory only and are returned to the trigger caller.

## Automatic brain loop v1 (2026-12-12)

`brain_loop.py` runs on the VM and makes calls responsive without
chat. It holds one persistent SSH session to the VPS running
`brain_poll_remote.py`, which polls `GET /calls` locally every 2 s
and streams changes (token never leaves the VPS, read-only). When a
transcript turn got only the generic pack reply ("Noted. I will
send you the details in chat."), the loop composes a real answer
and pushes it in Coco's exact voice via `speak.py`. Standard-pack
turns (allow, hello, BTC, stocks, cancel, PIN, thanks) are ignored.

Safety: answers only, no actions (send/buy/delete/post/message
requests get a polite "I will do that in chat"); kill switch file
`~/workspace/coco-call/BRAIN_LOOP_OFF`; max 6 brain replies per
call; dedupe by call_id + transcript index; active calls only;
decisions logged to `~/workspace/coco-call/brain_loop.log`.

Brain source: `OPENROUTER_API_KEY` in the environment switches to
an LLM under a tight spoken-answer prompt. No key is configured on
the VM as of 2026-12-12, so the data/template brain runs: BTC spot
(Coinbase public API, Binance is geo-blocked), time/date IST,
wake-model presence, small talk, Hindi feminine replies, honest
specific echo otherwise. Latency: reply starts roughly 6-12 s
after Pollar finishes speaking (poll 2 s + render 3-4 s + push).

Run: `~/workspace/coco-call/brain_loop_ctl.sh start|stop|status`
(symlink to this folder's `brain_loop.py`). A systemd user unit is
at `~/.config/systemd/user/coco-brain-loop.service`, but the VM
session has no systemd user bus, so after a VM restart start it
with the ctl script until that is sorted. Tests:
`python3 -m unittest test_brain_loop` (15 tests, fake call data).
