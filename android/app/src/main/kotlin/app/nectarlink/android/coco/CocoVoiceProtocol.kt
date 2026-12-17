// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

/**
 * Coco call wire protocol (docs/protocol/coco-call.md).
 *
 * One TCP connection, phone to the Coco voice server. No new dependency:
 * plain [java.net.Socket]. Framing is the same shape as `call.audio`:
 * PCM s16le, 16 kHz, mono, 20 ms frames, config first.
 */
object CocoVoiceProtocol {
    /** Default voice-server port. HTTP is on this port, voice TCP on +1. */
    const val DEFAULT_PORT = 53330

    /** 16 kHz mono 16-bit PCM, the same rate as `call.audio`. */
    const val SAMPLE_RATE = 16_000

    /** 20 ms of 16-bit mono. */
    const val CHUNK_BYTES = SAMPLE_RATE / 50 * 2

    const val FRAME_JSON: Byte = 0x01
    const val FRAME_PCM: Byte = 0x02

    /** Ring unanswered this long is a miss; the server never re-rings. */
    const val RING_TIMEOUT_SECONDS = 60

    /** A call's spoken reply stays under ~10 seconds (see server). */
    const val CALL_REPLY_MAX_WORDS = 25

    // Message types, phone -> server.
    const val HELLO = "hello"
    const val ANSWER = "answer"
    const val DECLINE = "decline"
    const val TALK_START = "talk_start"
    const val TALK_END = "talk_end"
    const val END = "end"
    const val AUDIO_CONFIG = "audio_config"
    /** Phone -> server: on-device STT final transcript for the active call. */
    const val TRANSCRIPT_UP = "transcript"
    /** Phone -> server: non-fatal client error code, no personal data. */
    const val CLIENT_ERROR = "client_error"

    // Message types, server -> phone.
    const val HELLO_OK = "hello_ok"
    const val RING = "ring"
    const val CALL_STARTED = "call_started"
    const val SPEAKING = "speaking"
    const val SPEAKING_END = "speaking_end"
    const val TRANSCRIPT = "transcript"
    const val VOICE_ALLOW = "voice_allow"
    const val ERROR = "error"

    /** One pending action, from a trigger. A voice "allow" covers only this. */
    data class PendingAction(val actionId: String, val tier: Int)

    data class Ring(
        val callId: String,
        val text: String,
        val source: String,
        val tier: Int,
    )
}
