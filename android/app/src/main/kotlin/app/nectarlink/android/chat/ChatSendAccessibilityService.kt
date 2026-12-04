// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.chat

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.nectarlink.android.mirror.SendButton
import app.nectarlink.core.ChatSendResult
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Sends one message in a chat app for the paired PC (`chat.send`,
 * docs/protocol/chat-send.md). Opt-in: off by default, the user turns it
 * on once in Android's accessibility settings, and it only ever sees the
 * three allow-listed apps (WhatsApp, Telegram, Instagram, in
 * `res/xml/chat_send_accessibility_service.xml`).
 *
 * Allow-listed to exactly four things: open the conversation, type the
 * text, tap Send, read the thread back to verify. No free-form screen
 * control, no gestures outside the conversation, and nothing it does
 * logs the recipient or the text.
 */
class ChatSendAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Polling drives the send; events only wake the waiter. */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        lock.withLock { changed.signalAll() }
    }

    override fun onInterrupt() {}

    companion object {
        private const val TAG = "ChatSendAccessibility"
        private val lock = ReentrantLock()
        private val changed = lock.newCondition()

        @Volatile private var instance: ChatSendAccessibilityService? = null

        /** Whether the user turned it on in Settings (it may not be running yet). */
        fun enabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            val me = ComponentName(context, ChatSendAccessibilityService::class.java)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }

        /** Android's accessibility settings, where the user turns it on. */
        fun settingsIntent(): Intent =
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        /**
         * Sends one message. Called on a blocking thread from the core, so
         * waiting here is fine; never call it on the main thread.
         */
        fun send(context: Context, app: String, recipient: String, text: String): ChatSendResult {
            val service = instance ?: return ChatSendResult(false, "accessibility", false, "service-unavailable")
            return service.sendNow(context, app, recipient, text)
        }

        /** How long to wait for the app to open, and for the send to show. */
        private const val OPEN_TIMEOUT_MS = 10_000L
        private const val VERIFY_TIMEOUT_MS = 5_000L
        private const val POLL_MS = 300L
    }

    private fun sendNow(context: Context, app: String, recipient: String, text: String): ChatSendResult {
        val pkg = ChatSender.APPS[app] ?: return ChatSendResult(false, "accessibility", false, "unknown-app")
        if (!ChatSender.openConversation(context, app, pkg, recipient)) {
            return ChatSendResult(false, "accessibility", false, "could-not-open-conversation")
        }
        val field = waitForField(pkg, OPEN_TIMEOUT_MS)
            ?: return ChatSendResult(false, "accessibility", false, "no-field")
        if (!setText(field, text)) {
            return ChatSendResult(false, "accessibility", false, "could-not-type")
        }
        val root = rootInActiveWindow
        if (!SendButton.press(field, root)) {
            return ChatSendResult(false, "accessibility", false, "no-send-button")
        }
        Log.i(TAG, "send pressed for $app")
        if (verify(pkg, text, VERIFY_TIMEOUT_MS)) {
            return ChatSendResult(true, "accessibility", false, "")
        }
        return ChatSendResult(false, "accessibility", false, "unverified")
    }

    /** The message box in [pkg]'s window, waiting up to [timeoutMs]. */
    private fun waitForField(pkg: String, timeoutMs: Long): AccessibilityNodeInfo? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val root = rootInActiveWindow
            if (root != null && root.packageName?.toString() == pkg) {
                findEditable(root)?.let { return it }
            }
            lock.withLock { changed.await(POLL_MS, TimeUnit.MILLISECONDS) }
        }
        return null
    }

    /** The sent message shows in the thread and the box is empty again. */
    private fun verify(pkg: String, text: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val root = rootInActiveWindow
            if (root != null && root.packageName?.toString() == pkg) {
                val field = findEditable(root)
                val boxEmpty = field?.text.isNullOrEmpty()
                if (boxEmpty && findText(root, text)) return true
            }
            lock.withLock { changed.await(POLL_MS, TimeUnit.MILLISECONDS) }
        }
        return false
    }

    private fun setText(field: AccessibilityNodeInfo, text: String): Boolean =
        field.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            },
        )

    private fun isEditable(node: AccessibilityNodeInfo): Boolean =
        node.isEditable ||
            node.className == "android.widget.EditText" ||
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (isEditable(node)) return node
        for (i in 0 until node.childCount) {
            findEditable(node.getChild(i))?.let { return it }
        }
        return null
    }

    private fun findText(node: AccessibilityNodeInfo?, text: String): Boolean {
        if (node == null) return false
        // The box itself holds the text until it sends; only a message in
        // the thread counts, so skip editable nodes.
        if (!isEditable(node) && node.text?.toString() == text) return true
        for (i in 0 until node.childCount) {
            if (findText(node.getChild(i), text)) return true
        }
        return false
    }
}
