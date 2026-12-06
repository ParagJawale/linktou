// SPDX-License-Identifier: MPL-2.0
//! What each action does. Every handler gets checked arguments and a context
//! with the device already chosen and allowed; it calls the node or the host
//! and returns plain JSON. Outside text goes through `untrusted`.

use std::path::PathBuf;

use nectarlink_core::{CallCommand, LinkState, MediaAction};
use schemars::JsonSchema;
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::{Value, json};

use crate::{
    def::HandlerFuture,
    error::ActionError,
    gateway::Ctx,
    untrusted::{FIELD_MAX, clean, clean_message, clean_opt, search_query, shown_contains},
};

fn parse<T: DeserializeOwned>(args: Value) -> Result<T, ActionError> {
    serde_json::from_value(args).map_err(|e| ActionError::invalid(format!("Invalid arguments: {e}")))
}

fn ok() -> Value {
    json!({ "ok": true })
}

macro_rules! handler {
    ($name:ident, $input:ty, |$ctx:ident, $a:ident| $body:expr) => {
        pub fn $name(ctx: Ctx, args: Value) -> HandlerFuture {
            Box::pin(async move {
                let $ctx = ctx;
                let $a: $input = parse(args)?;
                $body
            })
        }
    };
}

// ---- Inputs ----

/// Only picks the device.
#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct DeviceOnly {
    /// Device id, id prefix or name. Optional when only one device is paired.
    pub device: Option<String>,
}

/// No arguments.
#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct NoArgs {}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct ListArgs {
    pub device: Option<String>,
    /// Filter text.
    pub query: Option<String>,
    /// How many to return, 1 to 100.
    #[schemars(range(min = 1, max = 100))]
    pub limit: Option<u32>,
}

fn limit(l: Option<u32>) -> u32 {
    l.unwrap_or(20).clamp(1, 100)
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct NotificationKey {
    pub device: Option<String>,
    /// The notification's `key`, from notifications_list.
    pub key: String,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct NotificationActionArgs {
    pub device: Option<String>,
    pub key: String,
    /// The action's `id`, from the notification's `actions`.
    pub action: String,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct NotificationReplyArgs {
    pub device: Option<String>,
    pub key: String,
    /// The reply action's `id`, from the notification's `actions` (one with `takes_text`).
    pub action: String,
    #[schemars(length(min = 1, max = 4000))]
    pub text: String,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct PhoneNotifyArgs {
    pub device: Option<String>,
    /// What the notice says.
    #[schemars(length(min = 1, max = 200))]
    pub title: String,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct ThreadArgs {
    pub device: Option<String>,
    /// The thread's `id`, from sms_threads or chat_threads.
    pub thread: String,
    #[schemars(range(min = 1, max = 100))]
    pub limit: Option<u32>,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct SmsSendArgs {
    pub device: Option<String>,
    /// Phone numbers, 1 to 10.
    #[schemars(length(min = 1, max = 10))]
    pub to: Vec<String>,
    #[schemars(length(min = 1, max = 1600))]
    pub body: String,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct ChatReplyArgs {
    pub device: Option<String>,
    pub thread: String,
    #[schemars(length(min = 1, max = 4000))]
    pub text: String,
}

/// One message to one person in a chat app. `chat.send` starts a new
/// conversation; `chat.reply` answers one the PC has already seen.
#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct ChatSendArgs {
    pub device: Option<String>,
    /// The chat app: `whatsapp`, `telegram`, `instagram` or `sms`.
    pub app: String,
    /// Phone number, username or chat id, as the app expects it.
    pub recipient: String,
    #[schemars(length(min = 1, max = 4000))]
    pub text: String,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct DialArgs {
    pub device: Option<String>,
    pub number: String,
    /// A SIM id from call_sims, when the phone has more than one.
    pub sim: Option<String>,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(rename_all = "snake_case")]
pub enum CallKind {
    Answer,
    Decline,
    Silence,
    Mute,
    Unmute,
    Speaker,
    Earpiece,
    Hold,
    Unhold,
    Dtmf,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct CallControlArgs {
    pub device: Option<String>,
    /// The call's id, from call_state.
    pub call: String,
    pub command: CallKind,
    /// For `dtmf`: one of 0-9, * or #.
    pub digit: Option<String>,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct QueryArgs {
    pub query: Option<String>,
    #[schemars(range(min = 1, max = 100))]
    pub limit: Option<u32>,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct ClipboardSetArgs {
    #[schemars(length(min = 1, max = 100000))]
    pub text: String,
    /// Also put it on this device's clipboard.
    pub device: Option<String>,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct HistoryPinArgs {
    /// The entry's `id`, from clipboard_history.
    pub id: String,
    pub pinned: bool,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct IdArgs {
    pub id: String,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct FilesSendArgs {
    pub device: Option<String>,
    /// Absolute paths of files or folders on this PC.
    #[schemars(length(min = 1, max = 100))]
    pub paths: Vec<String>,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct LinkArgs {
    pub device: Option<String>,
    /// An http or https address.
    pub url: String,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(rename_all = "snake_case")]
pub enum TransferAction {
    Pause,
    Resume,
    Cancel,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct TransferControlArgs {
    /// The transfer's id, from transfers_list or files_send.
    pub id: String,
    pub action: TransferAction,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(rename_all = "snake_case")]
pub enum MediaKind {
    Play,
    Pause,
    Next,
    Previous,
    Seek,
}

#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct MediaControlArgs {
    pub device: Option<String>,
    /// The player's id, from media_players.
    pub player: String,
    pub action: MediaKind,
    /// For `seek`, in milliseconds.
    pub position_ms: Option<u64>,
}

// ---- Core ----

handler!(devices_list, NoArgs, |ctx, _a| {
    let node = ctx.node()?;
    let devices = node.paired_devices()?;
    Ok(json!({ "devices": devices.iter().map(|d| {
        let (online, link) = match &d.link {
            LinkState::Online { path, .. } => (true, format!("{path:?}").to_lowercase()),
            LinkState::Connecting => (false, "connecting".to_owned()),
            LinkState::Offline { .. } => (false, "offline".to_owned()),
        };
        json!({
            "id": d.id.to_string(),
            "name": clean(&d.info.name, 80),
            "kind": format!("{:?}", d.info.kind).to_lowercase(),
            "os": clean(&d.info.os, 40),
            "online": online,
            "link": link,
        })
    }).collect::<Vec<_>>(), "_untrusted": ["devices[].name"] }))
});

handler!(device_get, DeviceOnly, |ctx, _a| {
    let node = ctx.node()?;
    let id = ctx.device()?;
    let matrix = node.capabilities(id)?;
    let toggles = node.device_toggles(id)?;
    Ok(json!({
        "id": id.to_string(),
        "features": matrix.features.iter().map(|(k, v)| (k.to_string(), json!(feature_state(v)))).collect::<serde_json::Map<_, _>>(),
        "permissions": toggles.iter().map(|(k, v)| (k.to_string(), json!(v))).collect::<serde_json::Map<_, _>>(),
    }))
});

fn feature_state(s: &nectarlink_core::FeatureState) -> &'static str {
    use nectarlink_core::FeatureState as F;
    match s {
        F::Available => "available",
        F::Partial { .. } => "partial",
        F::Locked { .. } => "locked",
        _ => "unsupported",
    }
}

handler!(device_ring, DeviceOnly, |ctx, _a| {
    ctx.node()?.ring(ctx.device()?, true).await?;
    Ok(ok())
});

handler!(device_ring_stop, DeviceOnly, |ctx, _a| {
    ctx.node()?.ring(ctx.device()?, false).await?;
    Ok(ok())
});

// ---- Notifications ----

handler!(notifications_list, ListArgs, |ctx, a| {
    let device = ctx.device()?;
    let query = search_query(a.query.as_deref());
    let items: Vec<Value> = ctx
        .host
        .notifications()
        .into_iter()
        .filter(|(d, _)| *d == device)
        .map(|(_, n)| n)
        .filter(|n| query.as_deref().is_none_or(|q| notification_matches(n, q, ctx.show_codes)))
        .take(limit(a.limit) as usize)
        .map(|n| notification_json(&n, ctx.show_codes))
        .collect();
    Ok(
        json!({ "notifications": items, "_untrusted": ["notifications[].title", "notifications[].body", "notifications[].app_name", "notifications[].actions[].label"] }),
    )
});

/// The longest notification title an agent is shown.
const NOTIFICATION_TITLE_MAX: usize = 300;

fn notification_json(n: &nectarlink_protocol::messages::Notification, show_codes: bool) -> Value {
    json!({
        "key": n.key,
        "app": n.app,
        "app_name": clean(&n.app_name, 80),
        "title": n.title.as_deref().map(|t| clean_message(t, NOTIFICATION_TITLE_MAX, show_codes)),
        "body": n.text.as_deref().map(|t| clean_message(t, FIELD_MAX, show_codes)),
        "posted": n.when,
        "ongoing": n.ongoing,
        "actions": n.actions.iter().map(|a| json!({ "id": a.id, "label": clean(&a.title, 80), "takes_text": a.reply })).collect::<Vec<_>>(),
    })
}

/// Whether `query` (from [`search_query`]) occurs in a notification as
/// [`notification_json`] shows it, so a search can't find a hidden code.
fn notification_matches(
    n: &nectarlink_protocol::messages::Notification,
    query: &str,
    show_codes: bool,
) -> bool {
    n.app.to_lowercase().contains(query)
        || clean(&n.app_name, 80).to_lowercase().contains(query)
        || n.title.as_deref().is_some_and(|t| shown_contains(t, NOTIFICATION_TITLE_MAX, show_codes, query))
        || n.text.as_deref().is_some_and(|t| shown_contains(t, FIELD_MAX, show_codes, query))
}

handler!(notifications_history, ListArgs, |ctx, a| {
    let node = ctx.node()?;
    let query = search_query(a.query.as_deref());
    // Searched here rather than by the node, which matches the raw text.
    let items: Vec<Value> = node
        .notification_history(None, usize::MAX)
        .iter()
        .filter(|n| query.as_deref().is_none_or(|q| notification_matches(n, q, ctx.show_codes)))
        .take(limit(a.limit) as usize)
        .map(|n| notification_json(n, ctx.show_codes))
        .collect();
    Ok(
        json!({ "notifications": items, "_untrusted": ["notifications[].title", "notifications[].body", "notifications[].app_name"] }),
    )
});

handler!(notification_dismiss, NotificationKey, |ctx, a| {
    ctx.node()?.dismiss_notification(ctx.device()?, a.key).await?;
    Ok(ok())
});

handler!(notification_action, NotificationActionArgs, |ctx, a| {
    ctx.node()?.run_notification_action(ctx.device()?, a.key, a.action, None).await?;
    Ok(ok())
});

handler!(notification_reply, NotificationReplyArgs, |ctx, a| {
    ctx.node()?.run_notification_action(ctx.device()?, a.key, a.action, Some(a.text)).await?;
    Ok(ok())
});

handler!(phone_notify, PhoneNotifyArgs, |ctx, a| {
    let id = format!("agent-{}", data_encoding::HEXLOWER.encode(&rand::random::<[u8; 4]>()));
    let task = nectarlink_protocol::messages::TaskNotify {
        id,
        title: a.title,
        active: false,
        elapsed_ms: 0,
        exit_code: Some(0),
    };
    ctx.node()?.task_notify(Some(ctx.device()?), task).await?;
    Ok(ok())
});

// ---- Messages ----

handler!(sms_threads, ListArgs, |ctx, a| {
    let threads = ctx.node()?.sms_threads(ctx.device()?, limit(a.limit)).await?;
    Ok(json!({ "threads": threads.iter().map(|t| json!({
        "id": t.id,
        "addresses": t.addresses,
        "names": t.names.iter().map(|n| clean(n, 80)).collect::<Vec<_>>(),
        "snippet": clean_message(&t.snippet, 300, ctx.show_codes),
        "date": t.date,
        "unread": t.unread,
    })).collect::<Vec<_>>(), "_untrusted": ["threads[].names", "threads[].snippet"] }))
});

handler!(sms_messages, ThreadArgs, |ctx, a| {
    let msgs = ctx.node()?.sms_messages(ctx.device()?, a.thread, None, limit(a.limit)).await?;
    Ok(json!({ "messages": msgs.iter().map(|m| json!({
        "id": m.id,
        "from": if m.outgoing { "me".to_owned() } else { clean(&m.address, 40) },
        "body": clean_message(&m.body, FIELD_MAX, ctx.show_codes),
        "date": m.date,
        "outgoing": m.outgoing,
        "attachments": m.parts.iter().map(|p| json!({ "id": p.id, "mime": p.mime, "size": p.size })).collect::<Vec<_>>(),
    })).collect::<Vec<_>>(), "_untrusted": ["messages[].body"] }))
});

handler!(sms_send, SmsSendArgs, |ctx, a| {
    if a.to.is_empty() || a.to.len() > 10 {
        return Err(ActionError::invalid("Give 1 to 10 phone numbers."));
    }
    for n in &a.to {
        let digits = n.chars().filter(char::is_ascii_digit).count();
        if !(3..=20).contains(&digits) || !n.chars().all(|c| c.is_ascii_digit() || " +-()".contains(c)) {
            return Err(ActionError::invalid(format!("{n:?} isn't a phone number.")));
        }
    }
    if a.body.trim().is_empty() || a.body.chars().count() > 1600 {
        return Err(ActionError::invalid("The text must be 1 to 1600 characters."));
    }
    let count = a.to.len();
    ctx.node()?.send_sms(ctx.device()?, a.to, a.body).await?;
    Ok(json!({ "sent": true, "recipients": count }))
});

handler!(chat_threads, ListArgs, |ctx, a| {
    let threads = ctx.node()?.chat_threads(ctx.device()?);
    Ok(json!({ "threads": threads.iter().take(limit(a.limit) as usize).map(|t| json!({
        "id": t.thread_id,
        "app_name": clean(&t.app_name, 80),
        "title": clean(&t.title, 200),
        "group": t.is_group,
        "snippet": clean_message(&t.snippet, 300, ctx.show_codes),
        "last_sender": clean_opt(t.last_sender.as_deref(), 80),
        "updated_ms": t.updated_ms,
        "unread": t.unread,
        "can_reply": t.active && t.reply_action_id.is_some(),
    })).collect::<Vec<_>>(), "_untrusted": ["threads[].title", "threads[].snippet", "threads[].last_sender"] }))
});

handler!(chat_messages, ThreadArgs, |ctx, a| {
    let msgs = ctx.node()?.chat_messages(ctx.device()?, &a.thread, limit(a.limit));
    Ok(json!({ "messages": msgs.iter().map(|m| json!({
        "from": if m.self_sent { Some("me".to_owned()) } else { clean_opt(m.sender.as_deref(), 80) },
        "text": clean_message(&m.text, FIELD_MAX, ctx.show_codes),
        "time_ms": m.time_ms,
    })).collect::<Vec<_>>(), "_untrusted": ["messages[].from", "messages[].text"] }))
});

handler!(chat_reply, ChatReplyArgs, |ctx, a| {
    ctx.node()?.reply_chat_thread(ctx.device()?, &a.thread, a.text).await?;
    Ok(ok())
});

// ---- Generic direct send (`chat.send`) ----

/// The apps `chat.send` knows, lower case.
const CHAT_SEND_APPS: [&str; 4] = ["whatsapp", "telegram", "instagram", "sms"];

/// Lower-cases and trims an app name; unknown apps stay as they are so the
/// caller gets a clear error naming them.
fn normalize_app(app: &str) -> String {
    app.trim().to_lowercase()
}

/// Percent-encodes `text` for a query value (RFC 3986 unreserved
/// characters pass through, the rest as UTF-8 `%XX`). No new dependency
/// for one query parameter.
fn url_encode(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for b in text.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => out.push(b as char),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// The digits of a recipient, for matching phone numbers regardless of
/// spaces, `+` or dashes.
fn recipient_digits(recipient: &str) -> String {
    recipient.chars().filter(char::is_ascii_digit).collect()
}

/// Whether a stored chat thread is the conversation `chat.send` was asked
/// for: the app must match, and the title must be the recipient's name or
/// number. A miss just falls through to the phone's direct sender.
fn thread_matches(thread: &nectarlink_core::ChatThreadRecord, app: &str, recipient: &str) -> bool {
    if !thread.can_reply() {
        return false;
    }
    let app_name = thread.app_name.to_lowercase();
    if app_name != app && !app_name.contains(app) {
        return false;
    }
    let title = thread.title.trim();
    if title.eq_ignore_ascii_case(recipient.trim()) {
        return true;
    }
    let digits = recipient_digits(recipient);
    !digits.is_empty() && recipient_digits(title) == digits
}

/// Opens the app with the message prefilled, for the last-resort fallback.
/// Returns `None` when the app has no prefill link for this recipient
/// (Instagram needs a username, not a number). The caller must report the
/// result honestly: prefilled is not sent.
fn prefill_url(app: &str, recipient: &str, text: &str) -> Option<String> {
    let encoded = url_encode(text);
    match app {
        "whatsapp" => {
            let digits = recipient_digits(recipient);
            if digits.len() < 3 {
                return None;
            }
            Some(format!("https://wa.me/{digits}?text={encoded}"))
        }
        "telegram" => {
            let user = recipient.trim().trim_start_matches('@');
            if user.is_empty() || user.chars().any(|c| !(c.is_ascii_alphanumeric() || c == '_')) {
                // A phone number opens the chat but takes no prefilled text.
                let digits = recipient_digits(recipient);
                if digits.len() < 3 {
                    return None;
                }
                Some(format!("https://t.me/+{digits}"))
            } else {
                Some(format!("https://t.me/{user}?text={encoded}"))
            }
        }
        "instagram" => {
            let user = recipient.trim().trim_start_matches('@');
            if user.is_empty()
                || user.chars().all(char::is_numeric)
                || user.chars().any(|c| !(c.is_ascii_alphanumeric() || c == '.' || c == '_'))
            {
                return None;
            }
            Some(format!("https://ig.me/m/{user}"))
        }
        _ => None,
    }
}

handler!(chat_send, ChatSendArgs, |ctx, a| {
    let app = normalize_app(&a.app);
    if !CHAT_SEND_APPS.contains(&app.as_str()) {
        return Err(ActionError::invalid(format!(
            "Unknown app {:?}: use whatsapp, telegram, instagram or sms.",
            a.app
        )));
    }
    if a.recipient.trim().is_empty() || a.recipient.chars().count() > 128 {
        return Err(ActionError::invalid("Give one recipient: a phone number, username or chat id."));
    }
    if a.text.trim().is_empty() || a.text.chars().count() > 4000 {
        return Err(ActionError::invalid("The text must be 1 to 4000 characters."));
    }
    let device = ctx.device()?;
    let node = ctx.node()?;
    let result = |sent: bool, transport: &str, needs_user_tap: bool, detail: &str| {
        json!({
            "sent": sent,
            "transport": transport,
            "needs_user_tap": needs_user_tap,
            "detail": detail,
            "app": app,
            "recipient": clean(&a.recipient, 80),
        })
    };
    // SMS already has a direct path: use it, no chat app involved.
    if app == "sms" {
        let digits = recipient_digits(&a.recipient);
        if !(3..=20).contains(&digits.len())
            || !a.recipient.chars().all(|c| c.is_ascii_digit() || " +-()".contains(c))
        {
            return Err(ActionError::invalid(format!("{:?} isn't a phone number.", a.recipient)));
        }
        node.send_sms(device, vec![a.recipient.clone()], a.text).await?;
        return Ok(result(true, "sms", false, ""));
    }
    // 1. A thread the PC has already seen: reply through its notification.
    let threads = node.chat_threads(device);
    if let Some(thread) = threads.iter().find(|t| thread_matches(t, &app, &a.recipient)) {
        node.reply_chat_thread(device, &thread.thread_id, a.text).await?;
        return Ok(result(true, "notification-reply", false, ""));
    }
    // 2. The phone's direct sender: Accessibility, then Elevated input.
    if node.peer_offers_chat_send(device) {
        let sent = node.send_chat_app(device, &app, &a.recipient, &a.text).await?;
        return Ok(json!({
            "sent": sent.sent,
            "transport": sent.transport,
            "needs_user_tap": sent.needs_user_tap,
            "detail": sent.detail,
            "app": app,
            "recipient": clean(&a.recipient, 80),
        }));
    }
    // 3. Last resort: open the app with the message prefilled. Honest
    // result: not sent, the user must tap Send on the phone.
    match prefill_url(&app, &a.recipient, &a.text) {
        Some(url) => {
            node.open_link(device, url).await?;
            Ok(result(false, "prefill", true, "opened with the message prefilled"))
        }
        None => {
            Ok(result(false, "unsupported", false, "no direct send and no prefill link for this recipient"))
        }
    }
});

// ---- Calls and contacts ----

handler!(call_state, DeviceOnly, |ctx, _a| {
    let device = ctx.device()?;
    let calls: Vec<Value> =
        ctx.host.calls().into_iter().filter(|(d, _)| *d == device).map(|(_, c)| c).collect();
    Ok(json!({ "calls": calls, "_untrusted": ["calls[].name"] }))
});

handler!(call_log, ListArgs, |ctx, a| {
    let entries = ctx.node()?.call_log(ctx.device()?, None, limit(a.limit)).await?;
    Ok(json!({ "calls": entries.iter().map(|e| json!({
        "number": clean(&e.number, 40),
        "name": clean_opt(e.name.as_deref(), 80),
        "direction": e.direction,
        "date": e.date,
        "duration_s": e.duration,
    })).collect::<Vec<_>>(), "_untrusted": ["calls[].name"] }))
});

handler!(call_sims, DeviceOnly, |ctx, _a| {
    let sims = ctx.node()?.call_sims(ctx.device()?).await?;
    Ok(serde_json::to_value(sims).unwrap_or_default())
});

handler!(call_dial, DialArgs, |ctx, a| {
    let digits = a.number.chars().filter(char::is_ascii_digit).count();
    if !(2..=20).contains(&digits) || !a.number.chars().all(|c| c.is_ascii_digit() || " +-()*#".contains(c)) {
        return Err(ActionError::invalid("That isn't a phone number."));
    }
    ctx.node()?.call_dial(ctx.device()?, a.number, a.sim).await?;
    Ok(ok())
});

handler!(call_control, CallControlArgs, |ctx, a| {
    let command = match a.command {
        CallKind::Answer => CallCommand::Answer,
        CallKind::Decline => CallCommand::Decline,
        CallKind::Silence => CallCommand::Silence,
        CallKind::Mute => CallCommand::Mute(true),
        CallKind::Unmute => CallCommand::Mute(false),
        CallKind::Speaker => CallCommand::Speaker(true),
        CallKind::Earpiece => CallCommand::Speaker(false),
        CallKind::Hold => CallCommand::Hold(true),
        CallKind::Unhold => CallCommand::Hold(false),
        CallKind::Dtmf => {
            let digit = a.digit.as_deref().and_then(|d| {
                let mut chars = d.chars();
                chars
                    .next()
                    .filter(|c| chars.next().is_none() && (c.is_ascii_digit() || *c == '*' || *c == '#'))
            });
            CallCommand::Dtmf(
                digit.ok_or_else(|| ActionError::invalid("dtmf needs one digit: 0-9, * or #."))?,
            )
        }
    };
    ctx.node()?.call_command(ctx.device()?, a.call, command).await?;
    Ok(ok())
});

handler!(contacts_search, ListArgs, |ctx, a| {
    let list = ctx.node()?.contacts(ctx.device()?, a.query, 0, limit(a.limit)).await?;
    Ok(json!({ "contacts": list.iter().map(|c| json!({
        "id": c.id,
        "name": clean(&c.name, 120),
        "numbers": c.numbers.iter().map(|n| clean(&n.number, 40)).collect::<Vec<_>>(),
        "starred": c.starred,
    })).collect::<Vec<_>>(), "_untrusted": ["contacts[].name"] }))
});

// ---- Clipboard ----

handler!(clipboard_get, NoArgs, |ctx, _a| {
    let text = ctx.host.pc_clipboard_read().map_err(ActionError::internal)?;
    Ok(json!({ "text": clean_message(&text, 20_000, ctx.show_codes), "_untrusted": ["text"] }))
});

handler!(clipboard_history, QueryArgs, |ctx, a| {
    let query = search_query(a.query.as_deref());
    let entries = ctx.node()?.clipboard_history(query.as_deref());
    // The node matched the raw text; keep what still matches as shown, so a
    // search can't find a hidden code. Pictures have no text to hide.
    let shown = entries.iter().filter(|e| {
        query.as_deref().is_none_or(|q| {
            e.kind == nectarlink_core::ClipboardItemKind::Image
                || shown_contains(&e.text, FIELD_MAX, ctx.show_codes, q)
                || e.device_name.to_lowercase().contains(q)
        })
    });
    Ok(json!({ "entries": shown.take(limit(a.limit) as usize).map(|e| json!({
        "id": e.id,
        "text": clean_message(&e.text, FIELD_MAX, ctx.show_codes),
        "pinned": e.pinned,
        "time": e.timestamp,
    })).collect::<Vec<_>>(), "_untrusted": ["entries[].text"] }))
});

handler!(clipboard_set, ClipboardSetArgs, |ctx, a| {
    ctx.host.pc_clipboard_write(&a.text).map_err(ActionError::internal)?;
    if let Some(device) = ctx.device {
        ctx.node()?.send_clipboard(device, a.text).await?;
    }
    Ok(ok())
});

handler!(clipboard_history_pin, HistoryPinArgs, |ctx, a| {
    if !ctx.node()?.pin_clipboard_history(&a.id, a.pinned) {
        return Err(ActionError::new(crate::error::Code::NotFound, "No clipboard entry with that id."));
    }
    Ok(ok())
});

handler!(clipboard_history_delete, IdArgs, |ctx, a| {
    if !ctx.node()?.delete_clipboard_history(&a.id) {
        return Err(ActionError::new(crate::error::Code::NotFound, "No clipboard entry with that id."));
    }
    Ok(ok())
});

// ---- Files ----

handler!(files_send, FilesSendArgs, |ctx, a| {
    let paths = a.paths.iter().map(|p| crate::paths::checked(p)).collect::<Result<Vec<PathBuf>, _>>()?;
    let files = nectarlink_core::outgoing_paths(&paths).map_err(ActionError::from)?;
    crate::paths::check_contents(&files)?;
    if files.is_empty() {
        return Err(ActionError::invalid("Nothing to send there."));
    }
    let count = files.len();
    let id = ctx.node()?.send_files(ctx.device()?, files).await?;
    Ok(json!({ "transfer_id": id, "files": count }))
});

handler!(link_open, LinkArgs, |ctx, a| {
    let url = a.url.trim();
    let lower = url.to_ascii_lowercase();
    if !(lower.starts_with("https://") || lower.starts_with("http://"))
        || url.len() > 2048
        || url.contains(char::is_whitespace)
    {
        return Err(ActionError::invalid("Only http and https addresses can be opened."));
    }
    ctx.node()?.open_link(ctx.device()?, url.to_owned()).await?;
    Ok(ok())
});

handler!(transfers_list, NoArgs, |ctx, _a| {
    Ok(json!({ "transfers": ctx.host.transfers(), "_untrusted": ["transfers[].name"] }))
});

handler!(transfer_control, TransferControlArgs, |ctx, a| {
    let node = ctx.node()?;
    match a.action {
        TransferAction::Pause => node.pause_transfer(&a.id),
        TransferAction::Resume => node.resume_transfer(&a.id),
        TransferAction::Cancel => node.cancel_transfer(&a.id),
    }
    Ok(ok())
});

// ---- Media ----

handler!(media_players, DeviceOnly, |ctx, _a| {
    let device = ctx.device;
    let players: Vec<Value> = ctx
        .host
        .media_players()
        .into_iter()
        .filter(|(d, _)| device.is_none() || *d == device)
        // Across devices, only those this agent may use, with media allowed.
        .filter(|(d, _)| d.is_none_or(|d| ctx.may_see(d, crate::def::Scope::Media)))
        .map(|(d, p)| {
            json!({
                "device": d.map(|d| d.to_string()),
                "player": p.id,
                "app": clean(&p.app, 80),
                "title": clean_opt(p.title.as_deref(), 200),
                "artist": clean_opt(p.artist.as_deref(), 200),
                "playing": p.playing,
                "position_ms": p.position,
                "duration_ms": p.duration,
                "actions": p.actions,
            })
        })
        .collect();
    Ok(json!({ "players": players, "_untrusted": ["players[].title", "players[].artist", "players[].app"] }))
});

handler!(media_control, MediaControlArgs, |ctx, a| {
    let action = match a.action {
        MediaKind::Play => MediaAction::Play,
        MediaKind::Pause => MediaAction::Pause,
        MediaKind::Next => MediaAction::Next,
        MediaKind::Previous => MediaAction::Previous,
        MediaKind::Seek => MediaAction::Seek,
    };
    if matches!(action, MediaAction::Seek) && a.position_ms.is_none() {
        return Err(ActionError::invalid("seek needs position_ms."));
    }
    ctx.node()?.media_command(ctx.device()?, a.player, action, a.position_ms).await?;
    Ok(ok())
});

// ---- This PC ----

/// An app to launch on this PC, from the allowlist in `pc_control`.
#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct PcLaunchArgs {
    /// The app name, such as `notepad` or `code`. No paths.
    pub app: String,
    /// Arguments for the app, at most 500 characters, no shell characters.
    pub args: Option<String>,
}

/// One command to run on this PC, checked by `pc_control` first.
#[derive(Debug, Deserialize, JsonSchema)]
#[serde(deny_unknown_fields)]
pub struct PcRunArgs {
    /// The command, at most 2000 characters, starting with an allowed tool.
    pub command: String,
    /// The folder to run it in, a drive path or `.`. Left out for the app folder.
    pub cwd: Option<String>,
}

handler!(pc_launch_app, PcLaunchArgs, |ctx, a| {
    let exe = crate::pc_control::resolve_app(&a.app).map_err(ActionError::invalid)?;
    let args = crate::pc_control::validate_app_args(a.args.as_deref()).map_err(ActionError::invalid)?;
    ctx.host.pc_launch_app(&exe, args.as_deref()).map_err(|e| {
        if e == crate::host::UNSUPPORTED {
            ActionError::new(crate::error::Code::Unsupported, e)
        } else {
            ActionError::internal(e)
        }
    })?;
    Ok(json!({ "launched": exe }))
});

handler!(pc_run_command, PcRunArgs, |ctx, a| {
    let checked = crate::pc_control::validate_run_command(&a.command, a.cwd.as_deref())
        .map_err(ActionError::invalid)?;
    let out = ctx.host.pc_run_command(&checked.command, checked.cwd.as_deref()).map_err(|e| {
        if e == crate::host::UNSUPPORTED {
            ActionError::new(crate::error::Code::Unsupported, e)
        } else {
            ActionError::internal(e)
        }
    })?;
    Ok(json!({
        "exit_code": out.exit_code,
        "stdout": out.stdout,
        "stderr": out.stderr,
        "timed_out": out.timed_out,
        "truncated": out.truncated,
        "_untrusted": ["stdout", "stderr"],
    }))
});

handler!(pc_lock, NoArgs, |ctx, _a| {
    ctx.host.pc_lock().map_err(ActionError::internal)?;
    Ok(ok())
});

#[cfg(test)]
mod notification_search_tests {
    use nectarlink_protocol::messages::Notification;

    use super::*;

    #[test]
    fn a_hidden_code_cannot_be_found_by_searching() {
        let n = Notification {
            key: "k".into(),
            app: "com.bank".into(),
            app_name: "Bank".into(),
            title: Some("Sign-in".into()),
            text: Some("Your login code is 482913".into()),
            sub: None,
            when: 1,
            actions: Vec::new(),
            silent: false,
            ongoing: false,
            icon: None,
            image: None,
            live: None,
            conversation: None,
        };
        let q = |s: &str| search_query(Some(s)).unwrap();
        for probe in ["4", "48", "482913"] {
            assert!(!notification_matches(&n, &q(probe), false), "{probe}");
            assert!(notification_matches(&n, &q(probe), true), "{probe} with codes allowed");
        }
        for shown in ["bank", "com.bank", "SIGN", "login code"] {
            assert!(notification_matches(&n, &q(shown), false), "{shown}");
        }
    }
}

#[cfg(test)]
mod chat_send_tests {
    use super::*;
    use nectarlink_core::ChatThreadRecord;
    use nectarlink_protocol::DeviceId;

    fn thread(app_name: &str, title: &str, can_reply: bool) -> ChatThreadRecord {
        ChatThreadRecord {
            peer: DeviceId([0u8; 32]),
            thread_id: format!("chat:{app_name}:{title}"),
            app: app_name.to_lowercase(),
            app_name: app_name.into(),
            notification_key: if can_reply { "key".into() } else { String::new() },
            reply_action_id: if can_reply { Some("reply".into()) } else { None },
            title: title.into(),
            is_group: false,
            snippet: String::new(),
            last_sender: None,
            updated_ms: 0,
            unread: 0,
            active: can_reply,
            avatar: None,
            app_icon: None,
        }
    }

    #[test]
    fn app_names_normalize_and_unknown_ones_stay_visible() {
        assert_eq!(normalize_app("  WhatsApp "), "whatsapp");
        assert_eq!(normalize_app("TELEGRAM"), "telegram");
        assert_eq!(normalize_app("signal"), "signal");
        for app in CHAT_SEND_APPS {
            assert!(CHAT_SEND_APPS.contains(&app));
        }
    }

    #[test]
    fn prefill_links_are_honest_about_what_each_app_supports() {
        assert_eq!(
            prefill_url("whatsapp", "+91 80879 53268", "hi there"),
            Some("https://wa.me/918087953268?text=hi%20there".into())
        );
        assert_eq!(
            prefill_url("telegram", "@coco", "hi & bye?"),
            Some("https://t.me/coco?text=hi%20%26%20bye%3F".into())
        );
        // A Telegram phone number opens the chat but takes no prefilled text.
        assert_eq!(prefill_url("telegram", "+918087953268", "hi"), Some("https://t.me/+918087953268".into()));
        assert_eq!(prefill_url("instagram", "@coco", "hi"), Some("https://ig.me/m/coco".into()));
        // Instagram needs a username, not a number; WhatsApp needs digits.
        assert_eq!(prefill_url("instagram", "+918087953268", "hi"), None);
        assert_eq!(prefill_url("whatsapp", "coco", "hi"), None);
        assert_eq!(prefill_url("sms", "+918087953268", "hi"), None);
    }

    #[test]
    fn url_encode_leaves_unreserved_chars_alone() {
        assert_eq!(url_encode("abc-_.~123"), "abc-_.~123");
        assert_eq!(url_encode("a b&c=d?"), "a%20b%26c%3Dd%3F");
        assert_eq!(url_encode("नमस्ते"), "%E0%A4%A8%E0%A4%AE%E0%A4%B8%E0%A5%8D%E0%A4%A4%E0%A5%87");
    }

    #[test]
    fn a_seen_thread_matches_by_name_or_number() {
        let t = thread("WhatsApp", "Varun Dusane", true);
        assert!(thread_matches(&t, "whatsapp", "Varun Dusane"));
        assert!(thread_matches(&t, "whatsapp", "varun dusane"));
        assert!(!thread_matches(&t, "telegram", "Varun Dusane"));
        assert!(!thread_matches(&t, "whatsapp", "Someone Else"));
        let by_number = thread("WhatsApp", "+91 80879 53268", true);
        assert!(thread_matches(&by_number, "whatsapp", "+918087953268"));
        // No reply action, or an inactive thread, never matches.
        assert!(!thread_matches(&thread("WhatsApp", "Varun Dusane", false), "whatsapp", "Varun Dusane"));
    }
}
