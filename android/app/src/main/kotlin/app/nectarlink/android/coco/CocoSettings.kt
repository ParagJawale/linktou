// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import android.content.Context

/**
 * Where the Coco voice server lives. Kept in plain SharedPreferences on
 * purpose: host and port are connection settings, not secrets. The token
 * is a bearer token for the voice server only (same token as the server's
 * COCO_VOICE_TOKEN); it is never logged.
 *
 * Defaults: no host, so the bridge stays off until Pollar enters one.
 * Production host is the VPS Tailscale IP (100.64.242.105) or the PC
 * Tailscale IP when the server runs on the PC next to bridge.js.
 */
class CocoSettings(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var host: String
        get() = prefs.getString(KEY_HOST, "") ?: ""
        set(value) { prefs.edit().putString(KEY_HOST, value.trim()).apply() }

    var port: Int
        get() = prefs.getInt(KEY_PORT, CocoVoiceProtocol.DEFAULT_PORT)
        set(value) { prefs.edit().putInt(KEY_PORT, value).apply() }

    /** Talkback recognition language: en-IN, hi-IN or mr-IN. */
    var speechLanguage: String
        get() = prefs.getString(KEY_SPEECH_LANGUAGE, "en-IN")
            ?.takeIf { it in SPEECH_LANGUAGES } ?: "en-IN"
        set(value) {
            if (value in SPEECH_LANGUAGES) {
                prefs.edit().putString(KEY_SPEECH_LANGUAGE, value).apply()
            }
        }

    /** Plain-words last recognizer error, for Setup readiness. */
    var lastSpeechError: String
        get() = prefs.getString(KEY_LAST_SPEECH_ERROR, "") ?: ""
        set(value) { prefs.edit().putString(KEY_LAST_SPEECH_ERROR, value).apply() }

    /** On-device speech model state sentence, for Setup readiness. */
    var speechModelState: String
        get() = prefs.getString(KEY_SPEECH_MODEL_STATE, "") ?: ""
        set(value) { prefs.edit().putString(KEY_SPEECH_MODEL_STATE, value).apply() }

    /** Language/service that last produced a transcript, e.g. en-US (online service). */
    var lastSpeechLanguageUsed: String
        get() = prefs.getString(KEY_LAST_SPEECH_LANGUAGE, "") ?: ""
        set(value) { prefs.edit().putString(KEY_LAST_SPEECH_LANGUAGE, value).apply() }

    /**
     * Last language+service that actually produced a transcript, tried
     * FIRST on the next listen (2026-12-11 NO_MATCH tests: restarting
     * the chain at the failing en-IN on-device attempt every listen
     * wasted the ready window and speech was lost). Only reused when
     * the selected talkback language is unchanged.
     */
    var lastWorkingSpeechLanguage: String
        get() = prefs.getString(KEY_LAST_WORKING_SPEECH_LANGUAGE, "") ?: ""
        set(value) { prefs.edit().putString(KEY_LAST_WORKING_SPEECH_LANGUAGE, value).apply() }

    var lastWorkingSpeechOnDevice: Boolean
        get() = prefs.getBoolean(KEY_LAST_WORKING_SPEECH_ON_DEVICE, false)
        set(value) { prefs.edit().putBoolean(KEY_LAST_WORKING_SPEECH_ON_DEVICE, value).apply() }

    /** Selected language the last working setup belongs to, e.g. en-IN. */
    var lastWorkingSpeechForLanguage: String
        get() = prefs.getString(KEY_LAST_WORKING_SPEECH_FOR, "") ?: ""
        set(value) { prefs.edit().putString(KEY_LAST_WORKING_SPEECH_FOR, value).apply() }

    var token: String
        get() = prefs.getString(KEY_TOKEN, "") ?: ""
        set(value) { prefs.edit().putString(KEY_TOKEN, value).apply() }

    /** True once a host is set; the bridge does nothing before that. */
    val configured: Boolean get() = host.isNotBlank()

    /** The voice TCP port: HTTP is on [port], voice is on port + 1. */
    val voicePort: Int get() = port + 1

    companion object {
        private const val PREFS = "coco_voice"
        private const val KEY_HOST = "host"
        private const val KEY_PORT = "port"
        private const val KEY_SPEECH_LANGUAGE = "speech_language"
        private const val KEY_LAST_SPEECH_ERROR = "last_speech_error"
        private const val KEY_SPEECH_MODEL_STATE = "speech_model_state"
        private const val KEY_LAST_SPEECH_LANGUAGE = "last_speech_language"
        private const val KEY_LAST_WORKING_SPEECH_LANGUAGE = "last_working_speech_language"
        private const val KEY_LAST_WORKING_SPEECH_ON_DEVICE = "last_working_speech_on_device"
        private const val KEY_LAST_WORKING_SPEECH_FOR = "last_working_speech_for"
        val SPEECH_LANGUAGES = setOf("en-IN", "hi-IN", "mr-IN")
        private const val KEY_TOKEN = "token"
    }
}
