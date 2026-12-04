// SPDX-License-Identifier: MPL-2.0
//! Direct send in a chat app (docs/protocol/chat-send.md): a PC asks a
//! paired phone to send one message in WhatsApp, Telegram, Instagram or
//! SMS, and the phone answers with the verified result. Unlike
//! `chat.reply`, this starts a new conversation: the phone picks the
//! transport (notification reply, Accessibility, Elevated input) and only
//! reports `sent: true` when it confirmed the message reached the thread.
//!
//! The phone side runs the send on a blocking thread: opening an app and
//! tapping Send can take tens of seconds, far longer than a normal
//! request, so the PC waits up to [`CHAT_SEND_TIMEOUT`].

use std::{sync::Arc, time::Duration};

use nectarlink_protocol::{
    DeviceId, Envelope, ErrorCode,
    messages::{ChatSend, ChatSendResult, chat_send, types},
};

use crate::{Error, Result, node::Shared, session::Session};

/// The device toggle that allows messages for a device.
pub(crate) const TOGGLE: &str = "messages";

/// How long the PC waits for the phone to send: opening an app, typing
/// and tapping Send through Accessibility can take this long.
const CHAT_SEND_TIMEOUT: Duration = Duration::from_secs(60);

fn allowed(shared: &Shared, peer: &DeviceId) -> Result<()> {
    if shared.toggle_on(peer, TOGGLE) { Ok(()) } else { Err(Error::Denied) }
}

fn peer_offers(shared: &Shared, session: &Session, cap: &str) -> bool {
    shared.store.peer_has_cap(&session.peer, cap).unwrap_or(false)
}

// ---- A PC asking ----

/// Asks `session`'s phone to send one message in `app` to `recipient`.
/// Returns the phone's verified result. `Unsupported` from a phone that
/// doesn't offer `chat.send`: the caller falls back to opening the app
/// with the message prefilled, and must say so honestly.
pub(crate) async fn send(
    shared: &Shared,
    session: &Session,
    app: &str,
    recipient: &str,
    text: &str,
) -> Result<ChatSendResult> {
    allowed(shared, &session.peer)?;
    if !peer_offers(shared, session, chat_send::SEND) {
        return Err(Error::Unsupported);
    }
    let send = ChatSend { app: app.to_owned(), recipient: recipient.to_owned(), text: text.to_owned() };
    if !send.is_valid() {
        return Err(Error::Protocol("invalid chat send".into()));
    }
    let env = Envelope::new(types::CHAT_SEND, &send)?;
    let result: ChatSendResult =
        session.request(env, CHAT_SEND_TIMEOUT).await?.expect_body(types::CHAT_SEND)?;
    Ok(result)
}

// ---- The phone answering ----

/// Handles `chat.send`. Returns false for other types.
pub(crate) async fn handle(shared: &Arc<Shared>, session: &Arc<Session>, env: &Envelope) -> Result<bool> {
    if env.t != types::CHAT_SEND {
        return Ok(false);
    }
    // Sending through an app takes a while: not on the session's loop.
    let (shared, session, env) = (shared.clone(), session.clone(), env.clone());
    tokio::spawn(async move {
        let reply = answer(&shared, &session, &env).await.unwrap_or_else(|e| {
            tracing::debug!(error = %e, "bad chat send request");
            Envelope::error(ErrorCode::BadMessage, "invalid request")
        });
        let _ = session.send(reply.reply_to(env.id)).await;
    });
    Ok(true)
}

async fn answer(shared: &Arc<Shared>, session: &Session, env: &Envelope) -> Result<Envelope> {
    if !shared.toggle_on(&session.peer, TOGGLE) {
        return Ok(Envelope::error(ErrorCode::Denied, "messages are off for this device"));
    }
    if !shared.we_offer(chat_send::SEND) {
        return Ok(Envelope::error(ErrorCode::Unsupported, "this phone doesn't send chat messages"));
    }
    let send: ChatSend = env.body()?;
    if !send.is_valid() {
        return Ok(Envelope::error(ErrorCode::BadMessage, "invalid chat send"));
    }
    let platform = shared.platform.clone();
    let result =
        tokio::task::spawn_blocking(move || platform.chat_send(&send.app, &send.recipient, &send.text))
            .await
            .map_err(|e| Error::Internal(e.to_string()))?
            .map_err(Error::Internal)?;
    Ok(Envelope::new(types::CHAT_SEND, &result)?)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn send_timeout_leaves_room_for_accessibility() {
        // Opening WhatsApp cold, typing and tapping Send takes seconds;
        // the 10 s request timeout would cut it off mid-send.
        assert!(CHAT_SEND_TIMEOUT.as_secs() >= 60);
    }
}
