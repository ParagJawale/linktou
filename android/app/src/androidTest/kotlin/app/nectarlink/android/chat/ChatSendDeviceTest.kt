// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.chat

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Drives the phone side of `chat.send` (docs/protocol/chat-send.md) without a
 * paired PC: calls [ChatSender.send] exactly as the Rust core does, so the
 * Accessibility sender really opens the conversation, types, taps Send and
 * reads the thread back.
 *
 * It sends a real message, so the recipient and text are never baked in here;
 * they come from instrumentation arguments and the test skips without them:
 *
 *   -Pandroid.testInstrumentationRunnerArguments.chatRecipient=+10000000000
 *   -Pandroid.testInstrumentationRunnerArguments.chatText=hello
 *   -Pandroid.testInstrumentationRunnerArguments.chatApp=whatsapp
 */
class ChatSendDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val args = InstrumentationRegistry.getArguments()

    @Test
    fun sendsOneMessageAndReportsAVerifiedResult() {
        val recipient = args.getString("chatRecipient")
        val text = args.getString("chatText")
        val app = args.getString("chatApp") ?: "whatsapp"
        assumeTrue("chatRecipient and chatText are required", recipient != null && text != null)

        // What the core checks before it offers the chat.send capability.
        val canSend = ChatSender.canSend(context)
        val accessibilityOn = ChatSendAccessibilityService.enabled(context)
        println("chat.send: canSend=$canSend accessibilityEnabled=$accessibilityOn app=$app")

        val result = ChatSender.send(context, app, recipient!!, text!!)
        println(
            "chat.send result: sent=${result.sent} transport=${result.transport} " +
                "needsUserTap=${result.needsUserTap} detail=${result.detail}",
        )

        assertTrue(
            "not sent: transport=${result.transport} needsUserTap=${result.needsUserTap} detail=${result.detail}",
            result.sent,
        )
    }
}
