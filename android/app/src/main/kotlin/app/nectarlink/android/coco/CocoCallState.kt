// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the Coco call screen shows. Owned by [CocoCallService]. */
sealed interface CocoCallUiState {
    data object Idle : CocoCallUiState
    data object Connecting : CocoCallUiState
    data class Ringing(val ring: CocoVoiceProtocol.Ring) : CocoCallUiState
    /** Answer tapped; waiting for the server's call_started (5 s max). */
    data class Answering(val callId: String) : CocoCallUiState
    data class InCall(
        val callId: String,
        val mode: String, // "call" (Coco rang); legacy "talk" sessions still render
        val speakingText: String = "",
        val transcript: String = "",
        val muted: Boolean = false,
        val speaker: Boolean = false,
        val seconds: Long = 0,
        val listening: Boolean = false,
        /** True only after onReadyForSpeech: speak now, not before. */
        val listenReady: Boolean = false,
        /** Normalised microphone level 0f..1f from onRmsChanged. */
        val micLevel: Float = 0f,
        val statusText: String = "",
        val routeError: String = "",
    ) : CocoCallUiState
    data class Ended(val reason: String) : CocoCallUiState
    data class NeedsSetup(val reason: String) : CocoCallUiState
}

/** Idle bridge connection status, shown honestly on the setup/status screen. */
sealed interface CocoBridgeStatus {
    /** Not configured, or stopped from the notification. */
    data object Off : CocoBridgeStatus
    data object Connecting : CocoBridgeStatus
    /** Connected: Coco can ring this phone. */
    data object Connected : CocoBridgeStatus
    /** Last attempt failed; the bridge keeps retrying with backoff. */
    data object Unreachable : CocoBridgeStatus
}

/** Service asks the foreground call Activity to run speech recognition.
 * SpeechRecognizer must be owned by an Activity context: creating it
 * from the Service closed the app on the 2026-12-11 device test. */
data class CocoListenRequest(val callId: String, val language: String, val nonce: Long)

/** Process-local call state, shared by the service and the call screen. */
object CocoCallState {
    private val _state = MutableStateFlow<CocoCallUiState>(CocoCallUiState.Idle)
    val state: StateFlow<CocoCallUiState> = _state.asStateFlow()

    private val _bridge = MutableStateFlow<CocoBridgeStatus>(CocoBridgeStatus.Off)
    val bridge: StateFlow<CocoBridgeStatus> = _bridge.asStateFlow()

    fun set(next: CocoCallUiState) {
        _state.value = next
    }

    fun setBridge(next: CocoBridgeStatus) {
        _bridge.value = next
    }

    private val _listenRequest = MutableStateFlow<CocoListenRequest?>(null)
    val listenRequest: StateFlow<CocoListenRequest?> = _listenRequest.asStateFlow()

    fun setListenRequest(next: CocoListenRequest?) {
        _listenRequest.value = next
    }
}
