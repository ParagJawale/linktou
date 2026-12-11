// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One Coco voice session on the phone: microphone in, Coco's voice out.
 * 16 kHz mono PCM both ways, the same format as `call.audio`, so the
 * voice server cannot tell which transport carried a frame.
 *
 * Two modes share this session:
 * - push-to-talk: mic streams only while Pollar holds the button.
 * - call: mic streams for the whole call; the server's VAD ends turns.
 *
 * Nothing is recorded to disk. Audio is streamed to the server and dropped.
 */
class CocoVoiceSession(
    context: Context,
    private val client: CocoVoiceClient,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var captureJob: Job? = null
    private var player: AudioTrack? = null

    private val _speaking = MutableStateFlow(false)
    /** True while Coco's voice is playing on this phone. */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    @Volatile
    var muted = false
        private set

    @Volatile
    var speaker = false
        private set

    /** Starts playback. Idempotent; safe to call before any audio arrives. */
    fun startPlayback() {
        if (player != null) return
        val min = AudioTrack.getMinBufferSize(
            CocoVoiceProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(CocoVoiceProtocol.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(min, CocoVoiceProtocol.CHUNK_BYTES * 8))
            .build()
        track.play()
        player = track
    }

    /** One frame of Coco's voice. Dropped while the player is not started. */
    fun playFrame(pcm: ByteArray) {
        val track = player ?: return
        _speaking.value = true
        runCatching { track.write(pcm, 0, pcm.size) }
        _speaking.value = false
    }

    /** Starts the microphone. Call once per session; [stopCapture] ends it. */
    @SuppressLint("MissingPermission")
    fun startCapture() {
        if (captureJob != null) return
        startPlayback()
        captureJob = scope.launch {
            val min = AudioRecord.getMinBufferSize(
                CocoVoiceProtocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                CocoVoiceProtocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min, CocoVoiceProtocol.CHUNK_BYTES * 4),
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "microphone not available for Coco")
                recorder.release()
                return@launch
            }
            try {
                recorder.startRecording()
                val chunk = ByteArray(CocoVoiceProtocol.CHUNK_BYTES)
                while (captureJob != null) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read <= 0) continue
                    if (!muted) {
                        client.sendPcm(chunk.copyOf(read))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Coco microphone failed", e)
            } finally {
                runCatching { recorder.stop() }
                recorder.release()
            }
        }
    }

    fun stopCapture() {
        captureJob?.cancel()
        captureJob = null
    }

    fun setMuted(muted: Boolean) {
        this.muted = muted
    }

    /**
     * Speaker on: Coco on the loudspeaker, for hands-free. Off: the
     * earpiece, like a phone call. Uses the mode the call is already in.
     */
    fun setSpeaker(on: Boolean) {
        speaker = on
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.isSpeakerphoneOn = on
    }

    fun stop() {
        stopCapture()
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        if (speaker) {
            audioManager.isSpeakerphoneOn = false
            speaker = false
        }
        scope.cancel()
    }

    companion object {
        private const val TAG = "CocoVoiceSession"
    }
}
