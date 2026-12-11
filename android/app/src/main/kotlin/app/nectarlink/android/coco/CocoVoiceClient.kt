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
        fun onTranscript(text: String, final: Boolean)
        fun onVoiceAllow(actionId: String, transcript: String)
        fun onAudio(pcm: ByteArray)
        fun onEnd(callId: String, reason: String)
        fun onError(code: String)
        fun onDisconnected()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private var readJob: Job? = null

    @Volatile
    var connected = false
        private set

    /** Connects and says hello. Returns false when the server says no. */
    fun connect(): Boolean {
        return try {
            val socket = Socket()
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = 0
            socket.tcpNoDelay = true
            this.socket = socket
            input = DataInputStream(socket.getInputStream())
            output = DataOutputStream(socket.getOutputStream())
            sendJson(JSONObject().apply {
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
            // Config first, same shape as the call.audio config packet.
            sendJson(JSONObject().apply {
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

    fun talkStart() = sendJson(JSONObject().apply { put("t", CocoVoiceProtocol.TALK_START) })
    fun talkEnd() = sendJson(JSONObject().apply { put("t", CocoVoiceProtocol.TALK_END) })

    fun end(callId: String, reason: String = "done") = sendJson(JSONObject().apply {
        put("t", CocoVoiceProtocol.END)
        put("call_id", callId)
        put("reason", reason)
    })

    /** One PCM frame (20 ms). Dropped silently when not connected. */
    fun sendPcm(pcm: ByteArray) {
        val out = output ?: return
        try {
            synchronized(out) {
                out.writeByte(CocoVoiceProtocol.FRAME_PCM.toInt())
                out.writeInt(pcm.size)
                out.write(pcm)
                out.flush()
            }
        } catch (e: Exception) {
            Log.w(TAG, "can't send Coco voice audio", e)
        }
    }

    private fun sendJson(obj: JSONObject) {
        val out = output ?: return
        val payload = obj.toString().toByteArray(Charsets.UTF_8)
        try {
            synchronized(out) {
                out.writeByte(CocoVoiceProtocol.FRAME_JSON.toInt())
                out.writeInt(payload.size)
                out.write(payload)
                out.flush()
            }
        } catch (e: Exception) {
            Log.w(TAG, "can't send Coco voice message", e)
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
        scope.cancel()
    }

    companion object {
        private const val TAG = "CocoVoiceClient"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val MAX_FRAME_BYTES = 1_000_000
    }
}
