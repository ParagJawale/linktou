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
    data class InCall(
        val callId: String,
        val mode: String, // "call" (Coco rang) or "talk" (push-to-talk)
        val speakingText: String = "",
        val transcript: String = "",
        val muted: Boolean = false,
        val speaker: Boolean = false,
        val seconds: Long = 0,
    ) : CocoCallUiState
    data class Ended(val reason: String) : CocoCallUiState
    data class NeedsSetup(val reason: String) : CocoCallUiState
}

/** Process-local call state, shared by the service and the call screen. */
object CocoCallState {
    private val _state = MutableStateFlow<CocoCallUiState>(CocoCallUiState.Idle)
    val state: StateFlow<CocoCallUiState> = _state.asStateFlow()

    fun set(next: CocoCallUiState) {
        _state.value = next
    }
}
