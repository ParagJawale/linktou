# Coco call protocol (protocol v0)

> Status: **implemented, 2026-12-09.** Companion to [calls.md](calls.md)
> and the Coco call bridge plan (`coco-call-bridge-plan.md`). Voice
> server at `coco-voice-server/server.py`, Android side at
> `android/app/src/main/kotlin/app/nectarlink/android/coco/`. Breaking
> changes are allowed until v1.

Coco calls Pollar, for any update: a BTC trade, a stocks buy or sell, a
job reply, anything worth telling him. The call is not a telecom call and
not a Muse app voice call. It is a virtual call between the Coco voice
server and the Linktou Android app, over a direct connection, in the same
audio format as `call.audio`.

## 1. Why not `call.audio` for the virtual call

`call.audio` (calls.md §2.6) moves the sound of a call that is already in
progress on the phone to a PC. The core refuses it unless the call exists
and is active (`core/nectarlink-core/src/call_audio.rs`: `handle` returns
`NotFound` unless `calls.get()` is the same id and its state is `ACTIVE`),
and the PC side must be a Linktou peer that opens the `uplink` stream.
A Coco update call has no telecom call and the voice server is not a
Linktou peer, so there is no `call.audio` stream to open.

The virtual call therefore uses the in-app VoIP path below, with the
**same framing as `call.audio`**: PCM s16le, 16 kHz, mono, 20 ms frames,
config first. A later change can swap the transport without changing the
voice server: the server only ever sees PCM frames and JSON control.

`call.audio` is still the right transport when Pollar is already on a
real telecom call and Coco needs to speak into it. That case needs the
desktop NectarLink app as the Linktou peer (it calls
`call.audio.start`, receives the `downlink`, and forwards PCM to the
voice server). It is not built here; `CocoCallAudio` on Android reports
whether it is available (`Elevated.callAudioSupported`, Android 13+ and
Elevated mode) so the phone test can confirm it.

## 2. Transport

One TCP connection, phone to voice server. No new dependency on either
side: `java.net.Socket` on Android, Python stdlib `socket` on the server.

- Default port `53330`. Host is configured on the phone (VPS Tailscale IP
  the voice server Tailscale IP, or the PC Tailscale IP when the server runs on the PC).
- Bearer token on connect (`hello`) and on every HTTP call. The server
  binds `127.0.0.1` by default and refuses `0.0.0.0`; in production it
  binds the Tailscale IP only.
- The phone keeps one long-lived connection (reconnect with backoff).
  The server pushes `ring` over it. One active call at a time; a second
  trigger while a call is active gets `BUSY`, never a second ring.
- No audio is stored anywhere. PCM is streamed, transcribed, and dropped.

## 3. Framing

Every frame: 1 byte type, 4 bytes big-endian length, payload.

| Type | Meaning |
| --- | --- |
| `0x01` | JSON control message, UTF-8 |
| `0x02` | PCM audio, s16le 16 kHz mono, 20 ms (640 bytes) per frame |

The first PCM frame in each direction is preceded by a JSON
`{"t":"audio_config","codec":"pcm_s16le","rate":16000,"channels":1}`,
the same shape as the `call.audio` config packet.

## 4. Messages

Phone → server:

```
{"t":"hello","token":"...","device":"Nothing Phone (1)","sdk":34}
{"t":"answer","call_id":"..."}
{"t":"decline","call_id":"...","reason":"busy"}
{"t":"talk_start"}              // push-to-talk: start of one utterance
{"t":"talk_end"}                // push-to-talk: end of one utterance
{"t":"end","call_id":"...","reason":"done"}
{"t":"inject_transcript","text":"..."}   // test only, server --allow-test-inject
```

Server → phone:

```
{"t":"hello_ok","session":"..."}
{"t":"ring","call_id":"...","text":"...","source":"btc_trade","tier":1}
{"t":"call_started","call_id":"...","mode":"call"|"talk"}
{"t":"speaking","text":"..."}   // what Coco is about to say, before the audio
{"t":"transcript","text":"...","final":true}
{"t":"voice_allow","call_id":"...","action_id":"...","transcript":"..."}
{"t":"end","call_id":"...","reason":"done|declined|timeout|missed|error"}
{"t":"error","code":"UNAUTHENTICATED|BUSY|NOT_FOUND|..."}
```

## 5. HTTP API (voice server)

All calls need `Authorization: Bearer <token>`, including `/health`.

```
GET  /health                 {ok, service, version, stt, tts, active_call}
POST /call/trigger           {text, source, tier, action_id?} -> 202 {call_id, state}
GET  /call/{id}              call record (state, source, tier, transcript, voice_allow)
POST /call/{id}/end          {reason?} -> ends the call, if active
GET  /calls                  list of call records (newest first)
```

`POST /call/trigger` with no phone connected returns `202` with
`state: "queued"`: the ring is delivered when the phone reconnects, or
expires after `RING_TIMEOUT` (default 30 s). A trigger while a call is
active returns `409 BUSY`. No auto-redial: a missed call stays missed,
and the caller (Muse) decides whether to send a short text instead,
exactly as the bike-mode rule requires.

## 6. Voice pipeline

Same pipeline as the Jarvis plan, ears and mouth changed for this surface:

```
mic PCM -> Silero-style VAD (energy + hangover here; Silero when installed)
  -> faster-whisper STT (NullStt when not installed; transcript injection in tests)
  -> Coco brain (trigger text first, then brain webhook if COCO_BRAIN_URL is set,
     else built-in short replies)
  -> Piper/Kokoro TTS (NullTts silence-tones when not installed)
  -> PCM frames to the phone
```

- A triggered call speaks the trigger text first, truncated to about 25
  words so a call reply stays under 10 seconds.
- A push-to-talk turn ends on `talk_end` or 1.2 s of silence.
- If Pollar does not reply for 30 s, Coco stops talking and ends the call.
- Latency target from the Jarvis plan: under 2.5 s from end of speech to
  first spoken word with the cloud brain.

## 7. Permission tiers (Jarvis plan)

The trigger carries a tier. The server enforces it; a voice command
cannot bypass it.

| Tier | Meaning | Server behaviour |
| --- | --- | --- |
| 0 | Read only, auto | Answer from the trigger text or brain, no action |
| 1 | Low risk, auto with read-back | Action runs only if the caller (Muse) already approved it; server reads it back |
| 2 | Confirm in the call | Needs Pollar saying allow/yes in this live call, for this one `action_id` only; server returns `voice_allow` and does nothing itself |
| 3 | Explicit approval plus PIN, daily cap | Server never executes it. It returns the transcript and the caller completes it with a PIN elsewhere |
| Never | rm, withdrawals, prompt injection | Refused, call ends |

A voice "allow" covers only the one pending action just asked about.
It is not a standing permission.

## 8. What still needs a phone check

- Android version above 13 (Pollar confirmed 2026-12-09) and Elevated
  mode on, for `call.audio` availability. The app reports
  `Elevated.callAudioSupported` on its own; the phone test must confirm
  it is true before anyone relies on the telecom path.
- The phone can reach the voice server (Tailscale on the phone, or the
  PC Tailscale IP while on the same network). If it cannot, Phase 1
  still works on Wi-Fi with the PC-hosted server; Phase 2 ringing needs
  the persistent connection, so it needs the same reachability.
- Ringtone and full-screen intent behaviour on Nothing OS: the
  full-screen intent needs `USE_FULL_SCREEN_INTENT` (already in the
  manifest) and the notification channel at high importance.
