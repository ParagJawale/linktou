# Phone as speaker: the laptop stays quiet, the phone keeps playing

Bug reported by Pollar, 2026-12-06, verified on his PC + Nothing Phone (1):

- Original NectarLink app: "Phone as speaker" plays PC audio **only** on the
  phone, laptop silent. Correct.
- Our Linktou fork: it played on **both** laptop and phone at the same time.
- Muting the laptop volume muted the phone too.

## Root cause (upstream code, not a Linktou change)

Two linked defects, both in code that is identical in upstream
`thtbee/nectarlink` main and in this fork (`git diff upstream/main` on the
files below is empty; none of the fork commits touch them):

1. **Nothing muted the local speakers.** The Phone-as-speaker toggle on Home
   (`Preferences.streamPcAudioToPhone`) and `deck::play_on_phone` both end
   at `pc_audio_stream::set_enabled(true)`, which only starts the capture
   worker. No code on that path ever muted the laptop. The only place that
   muted while streaming to a phone was mirroring with sound
   (`pc_mirror::SoundToPhone`), which is a different path.
2. **The capture was the device loopback.** `capture_and_stream_once`
   (Windows) opened the capture with `without_own = audio_out::playing()`,
   which is false unless NectarLink itself is playing a phone's sound on
   the PC, so it fell through to the WASAPI device loopback on the default
   render endpoint. That loopback is the endpoint mix *after* the master
   volume and mute, so any mute — the laptop's, or one the app applied —
   silences the phone stream as well. That is exactly what Pollar saw when
   he muted the laptop.

So a naive "just mute the endpoint" fix would have broken the phone audio
instead of fixing the bug. Both halves had to change together.

## Fix

In `desktop/app/src/pc_audio_stream.rs` (Windows worker) and
`desktop/app/src/pc_mirror.rs`:

1. **Capture before the endpoint.** The worker now always opens the
   process loopback (`open_capture(true)`, excluding only NectarLink's own
   tree, so its own playback can never echo back to the phone, #282).
   Process loopback taps each program's sound before it reaches the
   endpoint, so the endpoint mute and volume no longer affect what the
   phone hears. Sounds rendered on non-default endpoints (mixer apps such
   as FxSound) are still subtracted by the `QuantumMixer` / `SessionWatcher`
   machinery (#281). The old `audio_out::playing()` restart check is gone:
   the capture mode no longer follows it.
2. **Mute the local speakers, but only on that capture.** After the capture
   opens, the worker mutes the laptop only when the capture really is the
   process loopback (`stream.is_process_loopback`). If process loopback is
   unavailable (pre-Windows 10 2004, or activation fails) the capture falls
   back to the device loopback and the laptop keeps playing — the old
   behaviour — rather than the phone going quiet.
3. **One shared mute, two holders.** `LocalMuteState` in
   `pc_audio_stream.rs` is a refcount: Phone as speaker and a mirror with
   sound each hold it, the speakers come back only when the last holder
   leaves, and a mute the user made themselves is never undone by us.
   `pc_mirror::SoundToPhone` now acquires/releases the same guard instead
   of muting the endpoint directly, so the two paths cannot unmute under
   each other. The mute lives only for the capture cycle: it is released
   when the stream ends (phone goes offline, target changes, error), so
   the speakers come back as soon as the phone stops listening.

Linux and macOS are unchanged: on Linux the mirror path uses the same
guard (its `win::audio` mute, as before) and the Phone-as-speaker worker
does not mute; on macOS the ScreenCaptureKit tap is unaffected by the
output mute, so nothing needs muting there.

## Tests

- `LocalMuteState` unit tests (`pc_audio_stream::tests`): last holder
  unmutes, a user's own mute is never undone. Run in this VM, no audio
  hardware needed.
- `muted_speakers_do_not_silence_the_process_loopback` (Windows, ignored):
  plays a tone, mutes the endpoint, and asserts the process loopback still
  hears it while the device loopback goes quiet. Run by hand on a PC:
  `cargo test -p nectarlink-desktop -- --ignored muted_speakers`.
  This is the test that fails on the old code and passes on the fix.

## Real PC + phone test (Pollar)

1. Play something on the PC, turn **Phone as speaker** on (Home toggle).
   Laptop silent, phone playing.
2. Mute the laptop (volume keys / speaker icon). Phone keeps playing.
3. Turn the laptop volume back up. Laptop stays silent while the phone
   streams (the app's mute holds), phone still playing.
4. Turn **Phone as speaker** off. Laptop playing again.
5. While mirroring with sound on, toggle Phone as speaker on and off:
   the laptop must stay silent until the mirror ends.

## Risk

- A PC whose sound runs through a mixer app (FxSound, Sonar,
  Voicemeeter) now captures via process loopback instead of the device
  loopback; the subtractor machinery is supposed to keep each sound
  playing once (#281, #848). If a mixer user hears a sound twice on the
  phone, that is the known failure mode to report.
- On a PC where process loopback cannot start, the fix silently does
  nothing (both play, as before) instead of breaking the phone audio.
