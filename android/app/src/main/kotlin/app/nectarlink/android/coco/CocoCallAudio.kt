// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import android.os.Build
import app.nectarlink.android.elevated.Elevated

/**
 * Which audio path a Coco call uses, and why.
 *
 * There are two transports with the same 16 kHz PCM framing:
 *
 * - VoIP (used): the voice session runs straight between this app and
 *   the Coco voice server (see [CocoVoiceSession]). This is the path for
 *   a virtual Coco call, because there is no telecom call to intercept.
 * - `call.audio` (not used for virtual calls): the sound of a real
 *   telecom call in progress, carried to a Linktou peer PC
 *   (`docs/protocol/calls.md` §2.6). It only exists while a telecom
 *   call is active, and only a Linktou peer can open its streams, so
 *   the standalone voice server cannot drive it. The desktop NectarLink
 *   app would be that peer.
 *
 * This object only reports availability. The phone test must confirm
 * `isCallAudioAvailable` is true before anyone relies on the telecom
 * path: it needs Android 13+ and Elevated mode, and the phone's audio
 * HAL must offer the telephony Rx/Tx devices.
 */
object CocoCallAudio {
    /** Android 13 (Tiramisu) is the floor for `call.audio`. */
    val meetsAndroidFloor: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    /**
     * True when this phone offers `call.audio` right now: Android 13+,
     * Elevated mode on, and the helper confirmed the audio HAL can
     * intercept a call. Checked each time the helper starts; false
     * until then, even on a phone that supports it.
     */
    val isCallAudioAvailable: Boolean
        get() = meetsAndroidFloor && Elevated.callAudioSupported

    /** The transport a Coco call takes. Virtual calls are always VoIP. */
    enum class Transport { VOIP, CALL_AUDIO }

    fun transportForCall(): Transport {
        // A virtual Coco call has no telecom call behind it, so there is
        // no call.audio stream to open, even when the phone supports it.
        // CALL_AUDIO is returned only by the desktop-peer path, which is
        // not built here; keep the branch explicit so it is not silently
        // re-added for virtual calls.
        return Transport.VOIP
    }
}
