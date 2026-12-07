// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.chat

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import app.nectarlink.android.banking.BankingPause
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
 * After the outcome is final, the app the user had in front before the
 * send is brought back to the front, so a send does not leave them
 * sitting in the chat app (2026-12-08).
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
     *
     * Returning to what the user was doing (2026-12-08): a send opens
     * the chat app in front of whatever the user had open, and the app
     * stayed there afterwards. Before the chat opens, the app in front
     * is recorded; after the send's outcome is final (success and
     * failure both), that app is brought back to the front. Never
     * before the outcome is recorded, so verification cannot break,
     * and never a retry or retype. If there was no previous app, or it
     * cannot be resumed, the chat app stays in front. Nothing here
     * logs which app the user was in.
     */
    fun send(context: Context, app: String, recipient: String, text: String): ChatSendResult {
        val pkg = APPS[app] ?: return ChatSendResult(false, "unsupported", false, "unknown-app")
        if (recipient.isBlank() || text.isBlank()) {
            return ChatSendResult(false, "unsupported", false, "invalid-arguments")
        }
        val previousPkg = capturePreviousApp(context, pkg)
        return try {
            sendAfterCapture(context, app, pkg, recipient, text)
        } finally {
            resolveReturnTarget(previousPkg, pkg)?.let { returnToApp(context, it) }
        }
    }

    /** The route attempts, after the previous app was recorded. */
    private fun sendAfterCapture(
        context: Context,
        app: String,
        pkg: String,
        recipient: String,
        text: String,
    ): ChatSendResult {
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
     * Pure: which package to return to after a send, or null to stay in
     * the chat app. Null when there was no previous app, and when the
     * user was already in the chat app (returning would push them out
     * of it). Pure, so it is unit tested on the JVM (`ChatSenderTest`).
     */
    internal fun resolveReturnTarget(previousPkg: String?, chatPkg: String): String? =
        previousPkg?.takeIf { it.isNotBlank() && it != chatPkg }

    /** How far back the usage-stats fallback looks for the previous app. */
    private const val USAGE_WINDOW_MS = 120_000L

    /**
     * The app in front before the send opens the chat, or null. The
     * Accessibility service's active window first (no extra permission,
     * exact); usage stats second, for Elevated-only sends when the
     * service is not running (gated on the usage access the banking
     * pause already asks for).
     */
    private fun capturePreviousApp(context: Context, chatPkg: String): String? {
        val viaService = runCatching { ChatSendAccessibilityService.foregroundPackage() }.getOrNull()
        if (!viaService.isNullOrBlank() && viaService != chatPkg) return viaService
        if (!BankingPause.hasUsageAccess(context)) return null
        val usage = context.getSystemService(UsageStatsManager::class.java) ?: return null
        val now = System.currentTimeMillis()
        val stats = runCatching {
            usage.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - USAGE_WINDOW_MS, now)
        }.getOrNull().orEmpty()
        return stats
            .filter {
                it.packageName != chatPkg &&
                    it.packageName != context.packageName &&
                    it.lastTimeUsed > now - USAGE_WINDOW_MS
            }
            .maxByOrNull { it.lastTimeUsed }
            ?.packageName
    }

    /**
     * Brings [pkg] back to the front with its normal launcher intent,
     * which brings an already-running task forward instead of starting
     * a new one. A no-op when it has no launcher intent or cannot be
     * resumed; never kills the chat app or clears recents.
     */
    private fun returnToApp(context: Context, pkg: String) {
        runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            Log.i(TAG, "returned to the app in front before the send")
        }.onFailure {
            Log.w(TAG, "could not return to the app in front before the send", it)
        }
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
