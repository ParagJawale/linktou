// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.chat

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.nectarlink.android.mirror.InputService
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
 *
 * Field finding (2026-12-07): a fresh `wa.me` open shows the chat but
 * the message box may not be editable until it is tapped, and the old
 * sender gave up after one 10 s wait with `no-field`. It now waits up
 * to 25 s over three attempts, taps the message area to focus the box
 * between attempts, prefers a focused box, then one whose hint says it
 * is the message box, and falls back to the mirror service's Send
 * press and the keyboard's Enter when no Send button is found.
 * Verification matches a message bubble by exact, containing or
 * 20-character prefix match, so a message that did arrive is not
 * reported `unverified` for a reformatted bubble.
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

        /** The package in the active window right now, for returning to it after a send. Null when the service is not running. */
        fun foregroundPackage(): String? =
            runCatching { instance?.rootInActiveWindow?.packageName?.toString() }.getOrNull()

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

        /**
         * How long to wait for the app to open and the box to appear, and
         * for the send to show. A fresh chat open is slow: the app, the
         * thread and the keyboard all load before the box is editable.
         */
        private const val OPEN_TIMEOUT_MS = 25_000L
        private const val VERIFY_TIMEOUT_MS = 10_000L
        private const val POLL_MS = 300L

        /** Field-finding attempts before giving up with `no-field`. */
        private const val FIELD_ATTEMPTS = 3
        private const val TAP_MS = 40L
    }

    private fun sendNow(context: Context, app: String, recipient: String, text: String): ChatSendResult {
        val pkg = ChatSender.APPS[app] ?: return ChatSendResult(false, "accessibility", false, "unknown-app")
        if (!ChatSender.openConversation(context, app, pkg, recipient)) {
            return ChatSendResult(false, "accessibility", false, "could-not-open-conversation")
        }
        // The box may only become editable after a tap: try, tap the
        // message area to focus it, and try again, instead of one wait.
        var field: AccessibilityNodeInfo? = null
        for (attempt in 0 until FIELD_ATTEMPTS) {
            field = waitForField(pkg, OPEN_TIMEOUT_MS / FIELD_ATTEMPTS)
            if (field != null) break
            if (attempt + 1 < FIELD_ATTEMPTS) tapMessageArea(pkg)
        }
        val box = field ?: return ChatSendResult(false, "accessibility", false, "no-field")
        if (!setText(box, text)) {
            return ChatSendResult(false, "accessibility", false, "could-not-type")
        }
        // Guard: the typed text must be in the message field, not a
        // search box. A fresh chat can leave a search field as the first
        // editable node (2026-12-08: a Telegram send typed into Search),
        // so re-find the field on a fresh tree and check before Send.
        typedIntoMessageField(pkg, text)?.let { return it }
        // The keyboard opening changes the window: re-read the root before
        // looking for Send, or the press runs on a stale tree.
        if (!pressSend(box)) {
            return ChatSendResult(false, "accessibility", false, "no-send-button")
        }
        Log.i(TAG, "send pressed for $app")
        if (verify(pkg, text, VERIFY_TIMEOUT_MS)) {
            return ChatSendResult(true, "accessibility", false, "")
        }
        return ChatSendResult(false, "accessibility", false, "unverified")
    }

    /** Send by the box: its Send button, the mirror service's press, then the keyboard's Enter. */
    private fun pressSend(field: AccessibilityNodeInfo): Boolean {
        val root = rootInActiveWindow
        if (SendButton.press(field, root)) return true
        if (InputService.pressSend()) return true
        return field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    }

    /** The message box in [pkg]'s window, waiting up to [timeoutMs]. */
    private fun waitForField(pkg: String, timeoutMs: Long): AccessibilityNodeInfo? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val root = windowRoot(pkg)
            if (root != null) {
                findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                    ?.takeIf { isEditable(it) && !isSearchNode(it) }?.let { return it }
                findEditable(root)?.let { return it }
            }
            lock.withLock { changed.await(POLL_MS, TimeUnit.MILLISECONDS) }
        }
        return null
    }

    /**
     * [pkg]'s window: the active one when it is the app's, else any window
     * the service can see for that package. A `wa.me` open can leave a
     * chooser or the chat list in front first, so the active window alone
     * is not the chat yet.
     */
    private fun windowRoot(pkg: String): AccessibilityNodeInfo? {
        rootInActiveWindow?.takeIf { it.packageName?.toString() == pkg }?.let { return it }
        for (window in windows.orEmpty()) {
            window.root?.takeIf { it.packageName?.toString() == pkg }?.let { return it }
        }
        return null
    }

    /**
     * One tap where the message box sits, to focus it: centre across, near
     * the bottom of the chat window. Only ever inside the chat app's window.
     */
    private fun tapMessageArea(pkg: String) {
        val root = windowRoot(pkg) ?: return
        val bounds = Rect().also(root::getBoundsInScreen)
        if (bounds.width() <= 0 || bounds.height() <= 0) return
        val x = bounds.left + bounds.width() / 2f
        val y = bounds.top + bounds.height() * 0.88f
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, TAP_MS))
            .build()
        dispatchGesture(gesture, null, null)
        lock.withLock { changed.await(800, TimeUnit.MILLISECONDS) }
    }

    /** The sent message shows in the thread and the box is empty again. */
    private fun verify(pkg: String, text: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val root = windowRoot(pkg)
            if (root != null) {
                val field = findEditable(root)
                val boxEmpty = field?.let {
                    ChatSendField.boxIsEmpty(it.text?.toString(), it.isShowingHintText)
                } ?: true
                if (boxEmpty && findSentText(root, text)) return true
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
        ChatSendField.isEditableNode(
            node.isEditable,
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT },
            node.className?.toString(),
        )

    /** The message box: never a search box, then focused, hinted, lowest on screen. */
    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val editables = ArrayList<AccessibilityNodeInfo>()
        collectEditable(node, editables)
        val candidates = editables.filterNot { isSearchNode(it) }
        if (candidates.isEmpty()) return null
        return candidates.firstOrNull { it.isFocused }
            ?: candidates.firstOrNull { ChatSendField.isMessageHint(it.hintText?.toString()) }
            ?: candidates.maxByOrNull { boundsBottom(it) }
            ?: candidates.firstOrNull()
    }

    /** Whether this node is a search box: hint, text, description or view id says so. */
    private fun isSearchNode(node: AccessibilityNodeInfo): Boolean =
        ChatSendField.isSearchNode(
            node.hintText?.toString(),
            node.text?.toString(),
            node.contentDescription?.toString(),
            node.viewIdResourceName,
        )

    /** The bottom edge of a node on screen, for preferring the lowest field. */
    private fun boundsBottom(node: AccessibilityNodeInfo): Int =
        Rect().also(node::getBoundsInScreen).bottom

    /**
     * The typed text is in the message field, or the reason it is not:
     * null when it is there, `typed-in-search` when it landed in a
     * search box, `could-not-type` otherwise. Re-reads the tree so the
     * check never runs on the stale node from before typing.
     */
    private fun typedIntoMessageField(pkg: String, text: String): ChatSendResult? {
        val root = windowRoot(pkg)
            ?: return ChatSendResult(false, "accessibility", false, "could-not-type")
        val field = findEditable(root)
        if (field != null && ChatSendField.matchesSentText(field.text?.toString(), text)) return null
        if (findTextInSearchBox(root, text)) {
            return ChatSendResult(false, "accessibility", false, "typed-in-search")
        }
        return ChatSendResult(false, "accessibility", false, "could-not-type")
    }

    /** The text sitting in a search box anywhere in the tree. */
    private fun findTextInSearchBox(node: AccessibilityNodeInfo?, text: String): Boolean {
        if (node == null) return false
        if (isEditable(node) && isSearchNode(node) &&
            ChatSendField.matchesSentText(node.text?.toString(), text)
        ) return true
        for (i in 0 until node.childCount) {
            if (findTextInSearchBox(node.getChild(i), text)) return true
        }
        return false
    }

    private fun collectEditable(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (isEditable(node)) out += node
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectEditable(it, out) }
        }
    }

    /** A sent message in the thread: a non-editable node showing the text. */
    private fun findSentText(node: AccessibilityNodeInfo?, text: String): Boolean {
        if (node == null) return false
        if (!isEditable(node) && ChatSendField.matchesSentText(node.text?.toString(), text)) return true
        for (i in 0 until node.childCount) {
            if (findSentText(node.getChild(i), text)) return true
        }
        return false
    }
}
