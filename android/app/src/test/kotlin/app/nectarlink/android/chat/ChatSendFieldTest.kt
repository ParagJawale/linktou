// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.chat

import app.nectarlink.android.chat.ChatSendField.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSendFieldTest {
    private val box = Node(
        editable = true,
        focused = false,
        hint = "Message",
        text = "",
        className = "android.widget.EditText",
    )
    private val otherBox = Node(
        editable = true,
        focused = false,
        hint = null,
        text = "",
        className = "android.widget.EditText",
    )
    private val bubble = Node(
        editable = false,
        focused = false,
        hint = null,
        text = "Hi Christy, this is a test message",
        className = "android.widget.TextView",
    )
    private val searchBox = Node(
        editable = true,
        focused = false,
        hint = "Search",
        text = "",
        className = "android.widget.EditText",
    )

    @Test
    fun `a focused box wins over a hinted one`() {
        val focused = box.copy(focused = true, hint = null)
        val root = Node(false, false, null, null, "android.widget.FrameLayout", listOf(box, focused))
        assertEquals(focused, ChatSendField.findField(root))
    }

    @Test
    fun `a hinted box wins over a plain editable node`() {
        val root = Node(false, false, null, null, "android.widget.FrameLayout", listOf(otherBox, box))
        assertEquals(box, ChatSendField.findField(root))
    }

    @Test
    fun `any editable node is a field when nothing is hinted or focused`() {
        val root = Node(false, false, null, null, "android.widget.FrameLayout", listOf(otherBox))
        assertEquals(otherBox, ChatSendField.findField(root))
    }

    @Test
    fun `no editable node means no field`() {
        val root = Node(false, false, null, null, "android.widget.FrameLayout", listOf(bubble))
        assertNull(ChatSendField.findField(root))
        assertNull(ChatSendField.findField(null))
    }

    @Test
    fun `message hints match the box and nothing else`() {
        assertTrue(ChatSendField.isMessageHint("Message"))
        assertTrue(ChatSendField.isMessageHint("Type a message"))
        assertTrue(ChatSendField.isMessageHint("  write a message  "))
        assertFalse(ChatSendField.isMessageHint("Search"))
        assertFalse(ChatSendField.isMessageHint(null))
        assertFalse(ChatSendField.isMessageHint(""))
    }

    @Test
    fun `editable means editable, a set-text action, or an EditText`() {
        assertTrue(ChatSendField.isEditableNode(true, false, "android.view.View"))
        assertTrue(ChatSendField.isEditableNode(false, true, "android.view.View"))
        assertTrue(ChatSendField.isEditableNode(false, false, "android.widget.EditText"))
        assertFalse(ChatSendField.isEditableNode(false, false, "android.widget.TextView"))
        assertFalse(ChatSendField.isEditableNode(false, false, null))
    }

    @Test
    fun `a sent message matches exact, contained and prefixed bubbles`() {
        val sent = "Hi Christy, this is a test message"
        assertTrue(ChatSendField.matchesSentText(sent, sent))
        assertTrue(ChatSendField.matchesSentText("Hi Christy, this is a test message ", sent))
        assertTrue(ChatSendField.matchesSentText("Hi Christy, this is a test", sent))
        assertFalse(ChatSendField.matchesSentText("Hi Christy", sent))
        assertFalse(ChatSendField.matchesSentText(null, sent))
        assertFalse(ChatSendField.matchesSentText("something else entirely", sent))
    }

    @Test
    fun `the thread shows a bubble but never the message box itself`() {
        val root = Node(false, false, null, null, "android.widget.FrameLayout", listOf(box, bubble))
        assertTrue(ChatSendField.threadShowsText(root, "Hi Christy, this is a test message"))
        val boxOnly = Node(false, false, null, null, "android.widget.FrameLayout", listOf(box.copy(text = "Hi Christy")))
        assertFalse(ChatSendField.threadShowsText(boxOnly, "Hi Christy"))
    }

    @Test
    fun `an empty box is empty, a hint counts as empty`() {
        assertTrue(ChatSendField.boxIsEmpty(null, false))
        assertTrue(ChatSendField.boxIsEmpty("", false))
        assertTrue(ChatSendField.boxIsEmpty("typed", true))
        assertFalse(ChatSendField.boxIsEmpty("typed", false))
    }

    @Test
    fun `a search box is never picked when a message field is present`() {
        val root = Node(false, false, null, null, "android.widget.FrameLayout", listOf(searchBox, box))
        assertEquals(box, ChatSendField.findField(root))
    }

    @Test
    fun `a search box alone means no field`() {
        val root = Node(false, false, null, null, "android.widget.FrameLayout", listOf(searchBox))
        assertNull(ChatSendField.findField(root))
    }

    @Test
    fun `the lowest editable field wins over a higher one`() {
        val high = otherBox.copy(bottom = 200)
        val low = otherBox.copy(bottom = 1800)
        val root = Node(false, false, null, null, "android.widget.FrameLayout", listOf(low, high))
        assertEquals(low, ChatSendField.findField(root))
    }

    @Test
    fun `search is recognised by hint, description, view id, or exact text`() {
        assertTrue(ChatSendField.isSearchNode("Search", "", null, null))
        assertTrue(ChatSendField.isSearchNode(null, "", "Search messages", null))
        assertTrue(ChatSendField.isSearchNode(null, "", null, "org.telegram.messenger:id/search_text"))
        assertTrue(ChatSendField.isSearchNode(null, "Search", null, null))
        assertFalse(ChatSendField.isSearchNode("Message", "", null, null))
        assertFalse(ChatSendField.isSearchNode(null, "search the web for it", null, null))
        assertFalse(ChatSendField.isSearchNode(null, "", null, "com.whatsapp:id/entry"))
    }
}
