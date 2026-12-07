// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.chat

import app.nectarlink.core.ChatSendResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatSenderTest {
    @Test
    fun prefillLinksAreHonestAboutWhatEachAppSupports() {
        assertEquals(
            "https://wa.me/918087953268?text=hi%20there",
            ChatSender.prefillUri("whatsapp", "+91 80879 53268", "hi there"),
        )
        assertEquals(
            "https://t.me/coco?text=hi%20%26%20bye%3F",
            ChatSender.prefillUri("telegram", "@coco", "hi & bye?"),
        )
        // A Telegram phone number opens the chat but takes no prefilled text.
        assertEquals(
            "https://t.me/+918087953268",
            ChatSender.prefillUri("telegram", "+918087953268", "hi"),
        )
        assertEquals(
            "https://ig.me/m/coco",
            ChatSender.prefillUri("instagram", "@coco", "hi"),
        )
        // Instagram needs a username, not a number; WhatsApp needs digits.
        assertNull(ChatSender.prefillUri("instagram", "+918087953268", "hi"))
        assertNull(ChatSender.prefillUri("whatsapp", "coco", "hi"))
        assertNull(ChatSender.prefillUri("sms", "+918087953268", "hi"))
        assertNull(ChatSender.prefillUri("signal", "someone", "hi"))
    }

    @Test
    fun conversationLinksOpenTheRightChat() {
        assertEquals(
            "https://wa.me/918087953268",
            ChatSender.conversationUri("whatsapp", "+91 80879 53268"),
        )
        assertEquals("https://t.me/coco", ChatSender.conversationUri("telegram", "@coco"))
        assertEquals(
            "tg://resolve?phone=918087953268",
            ChatSender.conversationUri("telegram", "+918087953268"),
        )
        assertEquals("https://ig.me/m/coco", ChatSender.conversationUri("instagram", "coco"))
        assertNull(ChatSender.conversationUri("instagram", "+918087953268"))
        assertNull(ChatSender.conversationUri("whatsapp", "coco"))
    }

    @Test
    fun onlyTheAllowListedAppsHavePackages() {
        assertEquals("com.whatsapp", ChatSender.APPS["whatsapp"])
        assertEquals("org.telegram.messenger", ChatSender.APPS["telegram"])
        assertEquals("com.instagram.android", ChatSender.APPS["instagram"])
        assertNull(ChatSender.APPS["signal"])
        assertNull(ChatSender.APPS["sms"])
    }

    /**
     * `failureWithoutElevated`: when the Accessibility route tried and
     * failed and there is no Elevated fallback, the route's own outcome
     * is reported, not a blanket no-transport. 2026-12-08: two retests
     * to Christy both answered no-transport while the send service was
     * on and the 25 s field wait had run, so the real reason (no-field,
     * most likely) was invisible to everyone debugging it.
     */
    private fun failed(detail: String) =
        ChatSendResult(false, "accessibility", false, detail)

    @Test
    fun aNoFieldFailureIsReportedAsNoFieldNotNoTransport() {
        val result = ChatSender.failureWithoutElevated(failed("no-field"))
        assertEquals(false, result.sent)
        assertEquals("accessibility", result.transport)
        assertEquals("no-field", result.detail)
    }

    @Test
    fun aNoSendButtonFailureKeepsItsOwnDetail() {
        assertEquals(
            "no-send-button",
            ChatSender.failureWithoutElevated(failed("no-send-button")).detail,
        )
    }

    @Test
    fun aCouldNotTypeFailureKeepsItsOwnDetail() {
        assertEquals(
            "could-not-type",
            ChatSender.failureWithoutElevated(failed("could-not-type")).detail,
        )
    }

    @Test
    fun aServiceUnavailableFailureIsStillPreserved() {
        assertEquals(
            "service-unavailable",
            ChatSender.failureWithoutElevated(failed("service-unavailable")).detail,
        )
    }

    @Test
    fun noTransportOnlyWhenTheRouteWasNeverAttempted() {
        val result = ChatSender.failureWithoutElevated(null)
        assertEquals(false, result.sent)
        assertEquals("unsupported", result.transport)
        assertEquals("no-transport", result.detail)
    }

    /**
     * `resolveReturnTarget`: after a send, the user goes back to the app
     * they had in front before the chat opened (2026-12-08: the Apurva
     * send arrived but left WhatsApp open on top of what Pollar was
     * doing). Null when there was no previous app, and when they were
     * already in the chat app, where returning would push them out of it.
     */
    @Test
    fun returnTargetIsThePreviousAppWhenItDiffersFromTheChatApp() {
        assertEquals(
            "com.example.mail",
            ChatSender.resolveReturnTarget("com.example.mail", "com.whatsapp"),
        )
    }

    @Test
    fun returnTargetIsNullWhenTheUserWasAlreadyInTheChatApp() {
        assertNull(ChatSender.resolveReturnTarget("com.whatsapp", "com.whatsapp"))
    }

    @Test
    fun returnTargetIsNullWhenThereWasNoPreviousApp() {
        assertNull(ChatSender.resolveReturnTarget(null, "com.whatsapp"))
        assertNull(ChatSender.resolveReturnTarget("   ", "com.whatsapp"))
    }
}
