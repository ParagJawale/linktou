// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.chat

/**
 * Finding a chat app's message box, and checking a sent message shows in
 * the thread, without any Android classes, so it can be unit tested on
 * the JVM (`ChatSendFieldTest`).
 *
 * Why this exists: on a fresh `wa.me` open the chat opens but the message
 * box is not there yet, or not yet editable until it is tapped. The old
 * sender waited 10 s for any editable node and gave up with `no-field`,
 * which is what Apurva's chat did five times in a row on 2026-12-07 while
 * Christy's older thread worked on the second try. The service now retries
 * with a tap to focus in between, and prefers a focused box, then one
 * whose hint says it is the message box, then any editable node.
 *
 * Nothing here sees the recipient or the message text beyond matching it
 * for verification; callers must not log either.
 */
object ChatSendField {

    /** One node of an accessibility tree, in testable form. */
    data class Node(
        val editable: Boolean,
        val focused: Boolean,
        val hint: String?,
        val text: String?,
        val className: String?,
        val children: List<Node> = emptyList(),
    )

    /** Hints a chat app puts on its message box. */
    private val MESSAGE_HINTS = setOf(
        "message",
        "type a message",
        "type message",
        "write a message",
        "send a message",
    )

    /** Whether [node] can take text: editable, an EditText, or it takes ACTION_SET_TEXT. */
    fun isEditableNode(editable: Boolean, hasSetTextAction: Boolean, className: String?): Boolean =
        editable || hasSetTextAction || className == "android.widget.EditText"

    /** Whether [hint] says this is the message box. */
    fun isMessageHint(hint: String?): Boolean {
        val clean = hint?.trim()?.lowercase().orEmpty()
        if (clean.isEmpty()) return false
        if (clean in MESSAGE_HINTS) return true
        return clean.startsWith("type a message") || clean.startsWith("write a message")
    }

    /**
     * The message box in [root], or null: a focused editable box first,
     * then one whose hint says it is the message box, then any editable
     * node, depth first.
     */
    fun findField(root: Node?): Node? {
        if (root == null) return null
        val all = ArrayList<Node>()
        collectEditable(root, all)
        return all.firstOrNull { it.focused }
            ?: all.firstOrNull { isMessageHint(it.hint) }
            ?: all.firstOrNull()
    }

    private fun collectEditable(node: Node, out: MutableList<Node>) {
        if (node.editable) out += node
        for (child in node.children) collectEditable(child, out)
    }

    /**
     * Whether a message bubble shows [sentText]: exact, containing it, or
     * starting with its first 20 characters. WhatsApp can reformat a
     * message (trailing space, line break) so an exact match alone calls
     * a message that did arrive `unverified`, which is what Christy's
     * second try did on 2026-12-07.
     */
    fun matchesSentText(nodeText: String?, sentText: String): Boolean {
        val shown = nodeText?.trim().orEmpty()
        val sent = sentText.trim()
        if (shown.isEmpty() || sent.isEmpty()) return false
        if (shown == sent) return true
        if (shown.contains(sent)) return true
        val prefix = sent.take(PREFIX_CHARS)
        return prefix.length >= PREFIX_CHARS && shown.startsWith(prefix)
    }

    /** Whether [root] shows [sentText] in a message bubble (never the box itself). */
    fun threadShowsText(root: Node?, sentText: String): Boolean {
        if (root == null) return false
        if (!root.editable && matchesSentText(root.text, sentText)) return true
        return root.children.any { threadShowsText(it, sentText) }
    }

    /** Whether a message box is empty: no text, or only its hint showing. */
    fun boxIsEmpty(text: String?, showingHint: Boolean): Boolean =
        showingHint || text.isNullOrEmpty()

    private const val PREFIX_CHARS = 20
}
