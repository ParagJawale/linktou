// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.net.InetAddress
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Where the Coco voice server lives. Host and port are connection
 * settings, kept in plain SharedPreferences. The token is a bearer token
 * for the voice server only (same token as the server's
 * COCO_VOICE_TOKEN); it is never logged, and since the 2026-12-15
 * security fix it is stored encrypted with an Android Keystore key
 * (same AES-GCM pattern as `core/KeystoreKeyProtector.kt`), not in
 * plaintext prefs. A plaintext token from before the fix is migrated
 * on first read and the plaintext copy deleted, so the current pairing
 * keeps working.
 *
 * Defaults: no host, so the bridge stays off until Pollar enters one.
 * Production host is the voice server's Tailscale IP or the PC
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

    /**
     * The voice-server bearer token, encrypted at rest. Reading migrates
     * a pre-fix plaintext token: encrypt, store under the new key,
     * delete the plaintext. If Keystore is unavailable the token reads
     * as empty (pairing must be redone) rather than falling back to
     * plaintext storage.
     */
    var token: String
        get() {
            prefs.getString(KEY_TOKEN_ENC, null)?.let { sealed ->
                return unsealToken(sealed) ?: ""
            }
            val legacy = prefs.getString(KEY_TOKEN, "") ?: ""
            if (legacy.isNotEmpty()) {
                // Migrate, then drop the plaintext copy either way once
                // the sealed copy exists.
                sealToken(legacy)?.let { sealed ->
                    prefs.edit()
                        .putString(KEY_TOKEN_ENC, sealed)
                        .remove(KEY_TOKEN)
                        .apply()
                }
            }
            return legacy
        }
        set(value) {
            if (value.isEmpty()) {
                prefs.edit().remove(KEY_TOKEN).remove(KEY_TOKEN_ENC).apply()
                return
            }
            val sealed = sealToken(value)
            if (sealed == null) {
                Log.w(TAG, "could not seal the Coco voice token; not storing it in plaintext")
                prefs.edit().remove(KEY_TOKEN).remove(KEY_TOKEN_ENC).apply()
                return
            }
            prefs.edit()
                .putString(KEY_TOKEN_ENC, sealed)
                .remove(KEY_TOKEN)
                .apply()
        }

    /** AES-GCM with a Keystore key; stored as Base64(12-byte IV + ciphertext). */
    private fun sealToken(plaintext: String): String? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, tokenKey())
        Base64.encodeToString(
            cipher.iv + cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP,
        )
    }.onFailure { Log.w(TAG, "sealing the Coco voice token failed", it) }.getOrNull()

    private fun unsealToken(sealed: String): String? = runCatching {
        val bytes = Base64.decode(sealed, Base64.NO_WRAP)
        require(bytes.size > IV_LENGTH) { "sealed token is too short" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE,
            tokenKey(),
            GCMParameterSpec(TAG_BITS, bytes, 0, IV_LENGTH),
        )
        String(cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH), Charsets.UTF_8)
    }.onFailure { Log.w(TAG, "unsealing the Coco voice token failed", it) }.getOrNull()

    // One at a time, across instances, like KeystoreKeyProtector: two
    // first calls would each make a key under the same alias, and what
    // the first one sealed could never be opened again.
    private fun tokenKey(): SecretKey = synchronized(CocoSettings::class.java) {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(TOKEN_ALIAS, null) as? SecretKey)?.let { return@synchronized it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                TOKEN_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generator.generateKey()
    }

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

        /** Pre-fix plaintext token key; migrated away on first read. */
        private const val KEY_TOKEN = "token"
        private const val KEY_TOKEN_ENC = "token_enc_v1"
        private const val TAG = "CocoSettings"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val TOKEN_ALIAS = "linktou.coco.voice.token.v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val TAG_BITS = 128
    }
}

/**
 * Whether [host] is safe for the plaintext Coco voice/pairing traffic:
 * loopback, LAN-private, link-local, IPv6 unique-local, or the
 * Tailscale CGNAT range 100.64.0.0/10. Security fix (2026-12-15): the
 * token and call audio travel over a plain socket, so a public host
 * must be refused outright instead of leaking them in cleartext.
 * Hostnames are resolved and every answer must be private; an
 * unresolvable host is refused. Blocking (DNS); call off the main
 * thread.
 */
internal fun isPrivateCocoHost(host: String): Boolean {
    val clean = host.trim().removeSurrounding("[", "]")
    if (clean.isEmpty()) return false
    val addresses = runCatching { InetAddress.getAllByName(clean) }.getOrNull()
        ?: return false
    return addresses.isNotEmpty() && addresses.all { address ->
        if (address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress
        ) {
            return@all true
        }
        val bytes = address.address
        when (bytes.size) {
            // 100.64.0.0/10, the Tailscale range (Java does not count
            // CGNAT space as site-local).
            4 -> (bytes[0].toInt() and 0xFF) == 100 &&
                (bytes[1].toInt() and 0xC0) == 64
            // fc00::/7 unique-local (isSiteLocalAddress only knows the
            // deprecated fec0::/10 for IPv6).
            16 -> (bytes[0].toInt() and 0xFE) == 0xFC
            else -> false
        }
    }
}
