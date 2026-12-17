// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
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
    private var previousMode: Int? = null
    private var savedVoiceCallVolume: Int? = null

    /** True when speaker volume was raised to max; UI stays honest. */
    @Volatile
    var speakerVolumeOk = false
        private set
    private var focusRequest: AudioFocusRequest? = null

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
        // Call audio routing: communication mode + focus first, earpiece
        // by default. Speaker is an explicit communication-device switch
        // (setSpeaker), not the deprecated isSpeakerphoneOn flag, which
        // Android 14+ ignores for voice-communication streams.
        if (previousMode == null) previousMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        requestAudioFocus()
        routeTo(speakerOn = false)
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
        runCatching { track.setVolume(1.0f) }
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
     * earpiece, like a phone call. Returns the route actually in
     * effect, so the UI never claims speaker when routing failed.
     * Android 12+: setCommunicationDevice(TYPE_BUILTIN_SPEAKER /
     * TYPE_BUILTIN_EARPIECE); isSpeakerphoneOn is deprecated and
     * ineffective on Android 14+ (the reported bug, sdk 35).
     */
    fun setSpeaker(on: Boolean): Boolean {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        requestAudioFocus()
        val actual = routeTo(on)
        speaker = actual
        // Routing alone was not louder on the 2026-12-11 test: the
        // voice-call stream volume stayed at the earpiece level.
        // Speaker on raises STREAM_VOICE_CALL to max (saved first);
        // earpiece/end restores the user's own volume.
        if (actual) {
            speakerVolumeOk = raiseSpeakerVolume()
        } else {
            restoreVoiceCallVolume()
            speakerVolumeOk = false
        }
        runCatching { player?.setVolume(1.0f) }
        Log.i(TAG, "speaker route requested=$on actual=$actual volumeOk=$speakerVolumeOk")
        return actual
    }

    private fun raiseSpeakerVolume(): Boolean = runCatching {
        val stream = AudioManager.STREAM_VOICE_CALL
        if (savedVoiceCallVolume == null) {
            savedVoiceCallVolume = audioManager.getStreamVolume(stream)
        }
        val max = audioManager.getStreamMaxVolume(stream)
        audioManager.setStreamVolume(stream, max, 0)
        audioManager.getStreamVolume(stream) >= max
    }.getOrDefault(false)

    private fun restoreVoiceCallVolume() {
        val saved = savedVoiceCallVolume ?: return
        savedVoiceCallVolume = null
        runCatching {
            audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, saved, 0)
        }
    }

    /**
     * Route call audio; returns true when loudspeaker is in effect.
     * Speaker off means "private route": a connected earphone/headset
     * wins over the built-in earpiece. Forcing TYPE_BUILTIN_EARPIECE
     * here was the 2026-12-16 bug Pollar reported: he was wearing
     * earphones and Coco's voice went to the phone earpiece instead.
     */
    private fun routeTo(speakerOn: Boolean): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val wantedTypes = if (speakerOn) {
                listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            } else {
                listOf(
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_HEARING_AID,
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                )
            }
            val available = runCatching { audioManager.availableCommunicationDevices }
                .getOrDefault(emptyList())
            if (!speakerOn) {
                // Wired earphones without a mic (Pollar's case, confirmed
                // 2026-12-17) may not appear as a communication device
                // at all. If any external output is plugged in but none
                // of the headset types is selectable, do not force the
                // earpiece: clearing the explicit device lets the
                // platform route voice to the plugged-in earphones.
                val externalOutputTypes = setOf(
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_USB_HEADSET,
                    AudioDeviceInfo.TYPE_USB_DEVICE,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_BLE_HEADSET,
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                )
                val outputs = runCatching {
                    audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                }.getOrDefault(emptyArray())
                val externalPluggedIn = outputs.any { it.type in externalOutputTypes }
                val headsetSelectable = available.any {
                    it.type in externalOutputTypes
                }
                if (externalPluggedIn && !headsetSelectable) {
                    runCatching { audioManager.clearCommunicationDevice() }
                    Log.i(TAG, "external earphone output present, using platform default route")
                    return false
                }
            }
            for (wantedType in wantedTypes) {
                val device = available.firstOrNull { it.type == wantedType }
                    ?: continue
                val ok = runCatching { audioManager.setCommunicationDevice(device) }
                    .getOrDefault(false)
                val current = runCatching { audioManager.communicationDevice }.getOrNull()
                if (ok && current?.type == wantedType) {
                    Log.i(TAG, "call audio routed to device type=$wantedType speaker=$speakerOn")
                    return speakerOn
                }
                Log.w(TAG, "setCommunicationDevice type=$wantedType ok=$ok current=${current?.type}")
            }
            if (!speakerOn) {
                // Private-route fallback: clearing the explicit device
                // returns to the platform default (headset if one is
                // connected, otherwise the earpiece).
                runCatching { audioManager.clearCommunicationDevice() }
                val current = runCatching { audioManager.communicationDevice }.getOrNull()
                if (current == null || current.type in wantedTypes) return false
            }
            // Last resort on modern Android too; harmless if ignored.
            @Suppress("DEPRECATION")
            runCatching { audioManager.isSpeakerphoneOn = speakerOn }
            @Suppress("DEPRECATION")
            return audioManager.isSpeakerphoneOn
        }
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = speakerOn
        @Suppress("DEPRECATION")
        return audioManager.isSpeakerphoneOn
    }

    private fun requestAudioFocus() {
        if (focusRequest != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAcceptsDelayedFocusGain(false)
                .build()
            val result = runCatching { audioManager.requestAudioFocus(request) }
                .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
            if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                focusRequest = request
            } else {
                Log.w(TAG, "audio focus not granted: $result")
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                audioManager.requestAudioFocus(
                    null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN,
                )
            }
        }
    }

    private fun abandonAudioFocus() {
        val request = focusRequest
        focusRequest = null
        if (request != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { audioManager.abandonAudioFocusRequest(request) }
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            runCatching { audioManager.abandonAudioFocus(null) }
        }
    }

    fun stop() {
        stopCapture()
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        speaker = false
        speakerVolumeOk = false
        restoreVoiceCallVolume()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
        }
        @Suppress("DEPRECATION")
        runCatching { audioManager.isSpeakerphoneOn = false }
        abandonAudioFocus()
        previousMode?.let { audioManager.mode = it }
        previousMode = null
        scope.cancel()
    }

    companion object {
        private const val TAG = "CocoVoiceSession"
    }
}
