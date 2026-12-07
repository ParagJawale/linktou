// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.chat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import app.nectarlink.android.elevated.Elevated
import app.nectarlink.android.mirror.InputService
import app.nectarlink.core.ChatSendResult
import app.nectarlink.core.MirrorInputEvent
import app.nectarlink.core.TouchPhase
import app.nectarlink.services.client.NectarlinkServiceContract
import java.net.URLEncoder

/**
 * Sends one message in a chat app, on the phone itself (`chat.send`,
 * docs/protocol/chat-send.md).
 *
 * The Rust side already tried the notification-reply path before asking
 * here (a thread the PC has seen). What runs here, in order:
 * 1. The Linktou Accessibility sender ([ChatSendAccessibilityService]):
 *    opens the conversation, types the text, taps Send, and only reports
 *    sent when it sees the message in the thread. Opt-in, off by default.
 * 2. Elevated input: the same job through the Elevated helper's input
 *    injection, verified through the mirror service's window content
 *    when it is running. Without anything to verify against, the attempt
 *    is reported as not sent, never as a send that may not have happened.
 * 3. Nothing: the caller (the Rust handler) falls back to opening the
 *    app with the message prefilled, and says so honestly.
 *
 * No unofficial client library, no scraping, no bulk mode: one recipient,
 * one message, one audit row. Nothing here logs the recipient or the text.
 */
object ChatSender {
    private const val TAG = "ChatSender"

    /** How long Elevated waits for the chat's box to take focus. */
    private const val FOCUSED_WAIT_MS = 8_000L

    /** The apps `chat.send` knows, with their Android packages. */
    val APPS: Map<String, String> = mapOf(
        "whatsapp" to "com.whatsapp",
        "telegram" to "org.telegram.messenger",
        "instagram" to "com.instagram.android",
    )

    /** Whether the phone can attempt a direct send at all. */
    fun canSend(context: Context): Boolean =
        ChatSendAccessibilityService.enabled(context) ||
            Elevated.hasCapability(NectarlinkServiceContract.CAP_INPUT_INJECTION) ||
            InputService.enabled(context)

    /**
     * Sends one message. Called on a blocking thread from the core, so
     * blocking waits are fine; never call it on the main thread.
     */
    fun send(context: Context, app: String, recipient: String, text: String): ChatSendResult {
        val pkg = APPS[app] ?: return ChatSendResult(false, "unsupported", false, "unknown-app")
        if (recipient.isBlank() || text.isBlank()) {
            return ChatSendResult(false, "unsupported", false, "invalid-arguments")
        }
        // Keep the Accessibility route's own outcome: when there is no
        // Elevated fallback, reporting it beats a blanket no-transport,
        // which hides whether the box never appeared (no-field), Send
        // could not be pressed (no-send-button), typing failed
        // (could-not-type), or the service itself was down
        // (service-unavailable). 2026-12-08: two retests to Christy both
        // answered no-transport while the send service was on and the
        // 25 s field wait had run, so the real reason was invisible.
        // no-transport is only correct when the Accessibility route was
        // never attempted at all.
        var accessibilityOutcome: ChatSendResult? = null
        if (ChatSendAccessibilityService.enabled(context)) {
            val outcome = ChatSendAccessibilityService.send(context, app, recipient, text)
            if (outcome.sent) return outcome
            // The box never appeared, or Send could not be pressed: the
            // Accessibility route is out of ideas, but Elevated input may
            // still type into the same open chat, so try it before giving
            // up. A failure to open the conversation at all is the same on
            // both routes, so that one still returns here.
            if (outcome.detail == "service-unavailable" ||
                outcome.detail == "no-field" ||
                outcome.detail == "no-send-button" ||
                outcome.detail == "could-not-type"
            ) {
                accessibilityOutcome = outcome
                Log.i(TAG, "accessibility sender gave up for $app (${outcome.detail}), trying elevated")
            } else {
                return outcome
            }
        }
        if (Elevated.hasCapability(NectarlinkServiceContract.CAP_INPUT_INJECTION)) {
            return sendElevated(context, app, pkg, recipient, text)
        }
        return failureWithoutElevated(accessibilityOutcome)
    }

    /**
     * The result to report when the Accessibility route gave up and
     * there is no Elevated fallback: the route's own outcome when it
     * tried and failed, so the real reason stays visible instead of
     * collapsing to a blanket no-transport. Only when the route was
     * never attempted (service off) is no-transport correct. Pure, so
     * it is unit tested on the JVM (`ChatSenderTest`).
     */
    internal fun failureWithoutElevated(accessibilityOutcome: ChatSendResult?): ChatSendResult =
        accessibilityOutcome ?: ChatSendResult(false, "unsupported", false, "no-transport")

    /**
     * Elevated input: open the conversation, type the text, tap Send.
     * Verified only when the mirror service can see the window content;
     * without it the attempt is reported as unverified, not as sent.
     */
    private fun sendElevated(
        context: Context,
        app: String,
        pkg: String,
        recipient: String,
        text: String,
    ): ChatSendResult {
        if (!openConversation(context, app, pkg, recipient)) {
            return ChatSendResult(false, "elevated", false, "could-not-open-conversation")
        }
        // Wait for the chat's message box to take focus instead of a fixed
        // sleep: a fresh chat open is slow, and a cold-opened chat may have
        // no focus at all until it is tapped. One tap, then wait.
        Elevated.handle(MirrorInputEvent.Touch(TouchPhase.DOWN, 0.4f, 0.92f))
        Elevated.handle(MirrorInputEvent.Touch(TouchPhase.UP, 0.4f, 0.92f))
        val focusedDeadline = System.currentTimeMillis() + FOCUSED_WAIT_MS
        while (System.currentTimeMillis() < focusedDeadline && !InputService.hasFocusedField()) {
            Thread.sleep(300)
        }
        if (!Elevated.handle(MirrorInputEvent.Text(text))) {
            return ChatSendResult(false, "elevated", false, "could-not-type")
        }
        Thread.sleep(300)
        val pressed = if (InputService.enabled(context)) {
            InputService.pressSend()
        } else {
            // Last ditch: tap where Send usually sits, bottom right above
            // the keyboard. Only a guess; verification below will catch it
            // when the mirror service is not there to check.
            Elevated.handle(MirrorInputEvent.Touch(TouchPhase.DOWN, 0.92f, 0.90f)) &&
                Elevated.handle(MirrorInputEvent.Touch(TouchPhase.UP, 0.92f, 0.90f))
        }
        if (!pressed) return ChatSendResult(false, "elevated", false, "no-send-button")
        if (!InputService.enabled(context)) {
            return ChatSendResult(false, "elevated", false, "unverified")
        }
        // The mirror service sees the window: the message must show in the
        // thread before this counts as sent.
        val deadline = System.currentTimeMillis() + 5000
        while (System.currentTimeMillis() < deadline) {
            if (InputService.findText(text)) {
                return ChatSendResult(true, "elevated", false, "")
            }
            Thread.sleep(300)
        }
        return ChatSendResult(false, "elevated", false, "unverified")
    }

    /** Opens the conversation in its app, or false when it can't. */
    fun openConversation(context: Context, app: String, pkg: String, recipient: String): Boolean {
        val uri = conversationUri(app, recipient) ?: return false
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage(pkg)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    /** The deep link that opens a conversation with [recipient], if any. */
    fun conversationUri(app: String, recipient: String): String? {
        val digits = recipient.filter { it.isDigit() }
        return when (app) {
            "whatsapp" -> if (digits.length >= 3) "https://wa.me/$digits" else null
            "telegram" -> {
                val user = recipient.trim().removePrefix("@")
                if (user.isNotEmpty() && user.all { it.isLetterOrDigit() || it == '_' }) {
                    "https://t.me/$user"
                } else if (digits.length >= 3) {
                    "tg://resolve?phone=$digits"
                } else {
                    null
                }
            }
            "instagram" -> {
                val user = recipient.trim().removePrefix("@")
                if (user.isNotEmpty() && !user.all { it.isDigit() } &&
                    user.all { it.isLetterOrDigit() || it == '.' || it == '_' }
                ) {
                    "https://ig.me/m/$user"
                } else {
                    null
                }
            }
            else -> null
        }
    }

    /**
     * The link that opens the app with the message prefilled, for the
     * last-resort fallback. Null when the app has no prefill link for this
     * recipient. Mirrors the Rust `prefill_url`; keep the two in step.
     */
    fun prefillUri(app: String, recipient: String, text: String): String? {
        val encoded = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
        val digits = recipient.filter { it.isDigit() }
        return when (app) {
            "whatsapp" -> if (digits.length >= 3) "https://wa.me/$digits?text=$encoded" else null
            "telegram" -> {
                val user = recipient.trim().removePrefix("@")
                if (user.isNotEmpty() && user.all { it.isLetterOrDigit() || it == '_' }) {
                    "https://t.me/$user?text=$encoded"
                } else if (digits.length >= 3) {
                    "https://t.me/+$digits"
                } else {
                    null
                }
            }
            "instagram" -> {
                val user = recipient.trim().removePrefix("@")
                if (user.isNotEmpty() && !user.all { it.isDigit() } &&
                    user.all { it.isLetterOrDigit() || it == '.' || it == '_' }
                ) {
                    "https://ig.me/m/$user"
                } else {
                    null
                }
            }
            else -> null
        }
    }
}
