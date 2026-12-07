# Direct chat send (protocol v0)

> Status: **draft.** Builds on [protocol v0](v0.md); breaking changes are
> allowed until v1. License: CC BY 4.0.

A PC asks a paired phone to send one message in a chat app — WhatsApp,
Telegram, Instagram or SMS — starting a new conversation when needed.
Unlike `chat.reply` ([notifications](notifications.md)), which answers a
thread the PC has already seen in a notification, this starts from just
an app and a recipient. The phone picks the transport and answers with
the verified result, so the PC can tell a real send from a prefill that
still needs the user's tap.

## 1. Capability

| ID | Offered by | Meaning |
|---|---|---|
| `chat.send` | phone | Sends one message in a chat app when a PC asks |

Both devices must allow it: the `messages` device toggle, on by default,
on each side. The phone offers the capability when it can attempt a
direct send: the Linktou Accessibility sender is on, Elevated input is
available, or the mirror input service is running.

## 2. Messages

On the control stream. The request is answered with the verified result,
never with a bare `ok`, so a prefill can never read as a send.

```
t = "chat.send"   id = n   b = { app: text, recipient: text, text: text }
t = "chat.send"   re = n   b = { sent: bool, transport: text, needs_user_tap: bool, ? detail: text }
```

`app` is one of `whatsapp`, `telegram`, `instagram`, `sms`. `recipient`
is a phone number, username or chat id, at most 128 characters.
`text` is 1 to 4000 characters, at most 8 KiB. The phone rejects
anything else with `error` (`BadMessage`).

`sent` is true only when the phone confirmed the message reached the
thread. `transport` says how: `notification-reply`, `accessibility`,
`elevated`, `prefill` or `sms`. `needs_user_tap` is true when the
message is only prefilled and the user must tap Send. `detail` is a
short machine-readable reason (`no-thread`, `accessibility-off`,
`unverified`, …), never message content.

A phone that doesn't offer the capability answers `error`
(`Unsupported`); the PC then falls back to opening the app with the
message prefilled (see §4) and reports that honestly.

The PC waits up to 60 seconds for the answer: opening an app, typing
and tapping Send through Accessibility can take that long.

## 3. Transports, in order

The phone tries them in this order, first success wins:

1. **Notification reply.** Not done here: the PC checks its stored
   chat threads first and uses `chat.reply` when the conversation is
   one it has already seen.
2. **Accessibility** (`ChatSendAccessibilityService`). Opt-in, off by
   default, allow-listed by Android to WhatsApp, Telegram and
   Instagram only. Opens the conversation, types the text, taps Send
   (reusing the mirror service's Send-button finder), and verifies by
   seeing the message in the thread with the box empty again.
3. **Elevated input.** The Elevated helper types the text and taps
   Send at the button's place. Verified through the mirror service's
   window content when it is running; without anything to verify
   against, the attempt is reported as not sent (`unverified`), never
   as a send that may not have happened.
4. **Prefill fallback.** Done by the PC, not the phone: it opens the
   app's share link (`wa.me`, `t.me`, `ig.me`) with the message
   prefilled. Always reported as `sent: false, needs_user_tap: true`.

## 4. What is not built

- No unofficial WhatsApp / Telegram client library, no scraping of
  WhatsApp Web, no third-party "send API" that logs into the user's
  account. Those get numbers banned.
- No bulk / broadcast mode. One recipient, one message, one audit row.
- No free-form screen control. The Accessibility route is allow-listed
  to: open conversation, type text, tap Send, read back. Nothing else.

## 5. Confirmation and audit

`chat.send` is a High-risk `Always` action in the agent registry, so a
trusted client sends without a popup and anyone else is always asked
first. Every send is written to the activity log with the app, the
recipient, the time and the result, and never the message text. Three
denials pause the client, as for every other sensitive action.

## 6. Known limits

- Verification matches the message text in the thread by exact, containing
  or 20-character prefix match (2026-12-07). A message the app reformats
  in its bubble no longer reports `unverified` for that alone, but a
  message split across several bubble nodes still can; the user sees the
  message in the app either way.
- The Elevated tap coordinates are a best-effort guess when the mirror
  service isn't running to find the Send button.
- Instagram DMs are the most fragile of the three: its notification
  replies are unreliable and its UI changes often, so it needs its own
  testing pass on every app update.

## 7. Field finding (2026-12-07)

A fresh `wa.me` open shows the chat but the message box may not be
editable until it is tapped: five `chat.send` tries to one contact all
returned `no-field` while another contact's older thread sent on the
second try. The Accessibility sender now waits up to 25 s over three
attempts, taps the message area to focus the box between attempts,
prefers a focused box, then one whose hint says it is the message box,
and falls back to the mirror service's Send press and the keyboard's
Enter when no Send button is found. When the Accessibility route gives
up with `no-field`, `no-send-button` or `could-not-type`, the phone
tries Elevated input into the same open chat before reporting failure;
`unverified` still returns at once, so a message that did send is never
typed twice. When there is no Elevated fallback, the Accessibility
route's own outcome is reported as-is (2026-12-08): collapsing it to
`no-transport` hid the real reason on two retests, where the service was
on and the 25 s field wait had run. `no-transport` now only means the
Accessibility route was never attempted at all.

Never a search box (2026-12-08): a Telegram send typed the message
into the Search field, so the finder excludes nodes whose hint, text,
content description or view id suggests search, prefers the lowest
editable field on screen (the message box sits at the bottom, a search
box at the top), and after typing checks the text landed in the message
field before pressing Send (`typed-in-search` when it landed in a
search box instead).

## 8. Return to previous app (2026-12-08)

A send opens the chat app in front of whatever the user had open, and
the app stayed there afterwards, interrupting what they were doing.
Before the chat opens, the phone records the app in front (the
Accessibility service's active window first, usage stats second for
Elevated-only sends); after the send's outcome is final, success and
failure both, that app is brought back to the front with its normal
launcher intent, which brings an already-running task forward instead
of starting a new one. Never before the outcome is recorded, so
verification cannot break, and never a retry or retype. When the user
was already in the chat app, or there was no previous app, or it cannot
be resumed, the chat app stays in front. Which app the user was in is
never logged.
