// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import android.os.Build
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * The phone's side of the Coco voice connection: one long-lived TCP
 * socket to the voice server, JSON control plus PCM audio frames.
 * No new dependency: plain [Socket], the same framing as `call.audio`.
 *
 * The caller (usually [CocoCallService]) owns reconnecting: this client
 * reports a disconnect and stops; it never silently re-rings anything.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CocoVoiceClient(
    private val host: String,
    private val port: Int,
    private val token: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onConnected()
        fun onRing(ring: CocoVoiceProtocol.Ring)
        fun onCallStarted(callId: String, mode: String)
        fun onSpeaking(text: String)
        fun onSpeakingEnd()
        fun onTranscript(text: String, final: Boolean)
        fun onVoiceAllow(actionId: String, transcript: String)
        fun onAudio(pcm: ByteArray)
        fun onEnd(callId: String, reason: String)
        fun onError(code: String)
        fun onDisconnected()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Every socket write after connect() runs here, in order, off the
    // caller's thread. Answer/Decline/End arrive from the Android main
    // thread (Activity tap -> Service.onStartCommand); writing to a
    // socket there throws NetworkOnMainThreadException, which is why
    // Answer used to stop the ringtone locally and never reach the
    // server. A single-threaded IO dispatcher keeps control frames and
    // PCM in the order they were queued.
    private val writeScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private var readJob: Job? = null

    @Volatile
    var connected = false
        private set

    /** Connects and says hello. Returns false when the server says no. */
    fun connect(): Boolean {
        // Security fix (2026-12-15): token and audio go over this plain
        // socket, so only tailnet/private hosts are allowed. A public
        // host is refused before anything is sent.
        if (!isPrivateCocoHost(host)) {
            Log.w(TAG, "refusing Coco voice host outside the private/tailnet ranges")
            listener.onError("HOST_NOT_PRIVATE")
            return false
        }
        return try {
            val socket = Socket()
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            // The hello reply gets the same bound: a server that accepts
            // then never answers must not hold the attempt (and the
            // radio) forever. Cleared once hello succeeds, below.
            socket.soTimeout = CONNECT_TIMEOUT_MS
            socket.tcpNoDelay = true
            this.socket = socket
            input = DataInputStream(socket.getInputStream())
            output = DataOutputStream(socket.getOutputStream())
            sendJsonBlocking(JSONObject().apply {
                put("t", CocoVoiceProtocol.HELLO)
                put("token", token)
                put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                put("sdk", Build.VERSION.SDK_INT)
            })
            val (kind, payload) = readFrame() ?: return disconnect().let { false }
            if (kind != CocoVoiceProtocol.FRAME_JSON) return disconnect().let { false }
            val hello = JSONObject(String(payload, Charsets.UTF_8))
            if (hello.optString("t") != CocoVoiceProtocol.HELLO_OK) {
                listener.onError(hello.optString("code", "UNAUTHENTICATED"))
                return disconnect().let { false }
            }
            connected = true
            socket.soTimeout = 0
            // Config first, same shape as the call.audio config packet.
            sendJsonBlocking(JSONObject().apply {
                put("t", CocoVoiceProtocol.AUDIO_CONFIG)
                put("codec", "pcm_s16le")
                put("rate", CocoVoiceProtocol.SAMPLE_RATE)
                put("channels", 1)
            })
            readJob = scope.launch { readLoop() }
            listener.onConnected()
            true
        } catch (e: Exception) {
            Log.w(TAG, "can't reach the Coco voice server at $host:$port", e)
            disconnect()
            false
        }
    }

    private fun readLoop() {
        try {
            while (connected) {
                val (kind, payload) = readFrame() ?: break
                when (kind) {
                    CocoVoiceProtocol.FRAME_JSON -> onJson(JSONObject(String(payload, Charsets.UTF_8)))
                    CocoVoiceProtocol.FRAME_PCM -> listener.onAudio(payload)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Coco voice connection ended", e)
        } finally {
            disconnect()
            listener.onDisconnected()
        }
    }

    private fun onJson(msg: JSONObject) {
        when (msg.optString("t")) {
            CocoVoiceProtocol.RING -> listener.onRing(
                CocoVoiceProtocol.Ring(
                    callId = msg.optString("call_id"),
                    text = msg.optString("text"),
                    source = msg.optString("source"),
                    tier = msg.optInt("tier"),
                ),
            )
            CocoVoiceProtocol.CALL_STARTED -> listener.onCallStarted(
                msg.optString("call_id"), msg.optString("mode"),
            )
            CocoVoiceProtocol.SPEAKING -> listener.onSpeaking(msg.optString("text"))
            CocoVoiceProtocol.SPEAKING_END -> listener.onSpeakingEnd()
            CocoVoiceProtocol.TRANSCRIPT -> listener.onTranscript(
                msg.optString("text"), msg.optBoolean("final"),
            )
            CocoVoiceProtocol.VOICE_ALLOW -> listener.onVoiceAllow(
                msg.optString("action_id"), msg.optString("transcript"),
            )
            CocoVoiceProtocol.END -> listener.onEnd(
                msg.optString("call_id"), msg.optString("reason"),
            )
            CocoVoiceProtocol.ERROR -> listener.onError(msg.optString("code"))
        }
    }

    fun answer(callId: String) = sendJson(JSONObject().apply {
        put("t", CocoVoiceProtocol.ANSWER)
        put("call_id", callId)
    })

    fun decline(callId: String, reason: String = "busy") = sendJson(JSONObject().apply {
        put("t", CocoVoiceProtocol.DECLINE)
        put("call_id", callId)
        put("reason", reason)
    })

    /** Final on-device STT transcript for the active call (talkback). */
    fun sendTranscript(callId: String, text: String, language: String) =
        sendJson(JSONObject().apply {
            put("t", CocoVoiceProtocol.TRANSCRIPT_UP)
            put("call_id", callId)
            put("text", text)
            put("language", language)
            put("final", true)
        })

    fun sendClientError(code: String) = sendJson(JSONObject().apply {
        put("t", CocoVoiceProtocol.CLIENT_ERROR)
        put("code", code.take(64))
    })

    fun talkStart() = sendJson(JSONObject().apply { put("t", CocoVoiceProtocol.TALK_START) })
    fun talkEnd() = sendJson(JSONObject().apply { put("t", CocoVoiceProtocol.TALK_END) })

    fun end(callId: String, reason: String = "done") = sendJson(JSONObject().apply {
        put("t", CocoVoiceProtocol.END)
        put("call_id", callId)
        put("reason", reason)
    })

    /** One PCM frame (20 ms), queued on the ordered write thread. */
    fun sendPcm(pcm: ByteArray) {
        writeScope.launch { writeFrame(CocoVoiceProtocol.FRAME_PCM, pcm, "pcm") }
    }

    /**
     * Queue a control frame on the ordered write thread. Safe to call
     * from any thread, including the Android main thread. Failures are
     * surfaced via [Listener.onError], never swallowed silently.
     */
    private fun sendJson(obj: JSONObject) {
        val type = obj.optString("t", "unknown")
        val payload = obj.toString().toByteArray(Charsets.UTF_8)
        writeScope.launch { writeFrame(CocoVoiceProtocol.FRAME_JSON, payload, type) }
    }

    /** Connect-path only: hello/config, already on an IO thread. */
    private fun sendJsonBlocking(obj: JSONObject) {
        writeFrame(
            CocoVoiceProtocol.FRAME_JSON,
            obj.toString().toByteArray(Charsets.UTF_8),
            obj.optString("t", "unknown"),
        )
    }

    private fun writeFrame(kind: Byte, payload: ByteArray, label: String) {
        val out = output
        if (out == null) {
            Log.e(TAG, "can't send Coco voice $label: not connected")
            if (label != "pcm") listener.onError("SEND_FAILED:$label")
            return
        }
        try {
            synchronized(out) {
                out.writeByte(kind.toInt())
                out.writeInt(payload.size)
                out.write(payload)
                out.flush()
            }
        } catch (e: Exception) {
            Log.e(TAG, "can't send Coco voice $label", e)
            if (label != "pcm") listener.onError("SEND_FAILED:$label")
        }
    }

    private fun readFrame(): Pair<Byte, ByteArray>? {
        val input = input ?: return null
        val kind = input.readByte()
        val length = input.readInt()
        if (length < 0 || length > MAX_FRAME_BYTES) return null
        val payload = ByteArray(length)
        input.readFully(payload)
        return kind to payload
    }

    fun disconnect() {
        if (!connected && socket == null) return
        connected = false
        readJob?.cancel()
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }

    fun close() {
        disconnect()
        writeScope.cancel()
        scope.cancel()
    }

    companion object {
        private const val TAG = "CocoVoiceClient"
        // 4 s (was 10 s): the server is on the tailnet/LAN, so a connect
        // or hello taking longer is a dead path; failing sooner lets the
        // radio sleep between backoff attempts.
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val MAX_FRAME_BYTES = 1_000_000
    }
}
