// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Talkback speech-to-text for a Coco call: Android SpeechRecognizer,
 * on-device preferred (same pattern as RemoteScreen voice typing),
 * falling back once to the default recognition service if the
 * on-device recognizer fails before speech begins.
 *
 * SpeechRecognizer must be created and driven on the main thread AND
 * owned by a foreground Activity context. Creating it from the call
 * Service closed the app on the 2026-12-11 device test (Listening
 * appeared, app closed ~1-2 s later, no transcript), so
 * CocoCallActivity owns this; the service only requests listening via
 * CocoCallState.listenRequest. Every create/start/stop/destroy and
 * callback is guarded: a recognizer failure must never kill the app.
 * One utterance per start(). Nothing is recorded to disk.
 */
class CocoSpeechRecognizer(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (Int) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var generation = 0
    private var preferOnDevice = true
    private var language = "en-IN"

    @Volatile
    var listening = false
        private set

    fun start(languageTag: String) {
        main.post {
            runCatching { startOnMain(languageTag, allowOnDevice = preferOnDevice) }
                .onFailure { fail(it) }
        }
    }

    fun stop() {
        main.post {
            listening = false
            generation++
            runCatching { destroyOnMain() }
        }
    }

    private fun fail(error: Throwable) {
        listening = false
        runCatching { destroyOnMain() }
        CocoCrashLog.record(context, "recognizer", error)
        runCatching { onError(SpeechRecognizer.ERROR_CLIENT) }
    }

    private fun destroyOnMain() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun startOnMain(languageTag: String, allowOnDevice: Boolean) {
        val gen = ++generation
        language = languageTag
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            listening = false
            onError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            return
        }
        destroyOnMain()
        val useOnDevice = allowOnDevice &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }
                .getOrDefault(false)
        val defaultAvailable =
            runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
        if (!useOnDevice && !defaultAvailable) {
            listening = false
            onError(SpeechRecognizer.ERROR_CLIENT)
            return
        }
        val sr = runCatching {
            if (useOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        }.getOrNull()
        if (sr == null) {
            listening = false
            onError(SpeechRecognizer.ERROR_CLIENT)
            return
        }
        var readyForSpeech = false
        var latestPartial = ""
        sr.setRecognitionListener(object : RecognitionListener {
            private fun stale() = gen != generation
            override fun onReadyForSpeech(params: Bundle?) {
                readyForSpeech = true
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (stale()) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (partial.isNotEmpty()) {
                    latestPartial = partial
                    onPartial(partial)
                }
            }

            override fun onResults(results: Bundle?) {
                if (stale()) return
                listening = false
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: latestPartial
                // Destroy after this callback returns, never inside it.
                main.post { if (gen == generation) runCatching { destroyOnMain() } }
                runCatching {
                    if (text.isNotEmpty()) onFinal(text)
                    else onError(SpeechRecognizer.ERROR_NO_MATCH)
                }.onFailure { CocoCrashLog.record(context, "recognizer-final", it) }
            }

            override fun onError(error: Int) {
                if (stale()) return
                // On-device model missing/not downloaded: fall back once
                // to the default service, like RemoteScreen does.
                if (useOnDevice && !readyForSpeech && defaultAvailable) {
                    preferOnDevice = false
                    Log.w(TAG, "on-device recognizer failed ($error), using default service")
                    // Posted, not recursive inside the error callback.
                    main.post {
                        runCatching { startOnMain(language, allowOnDevice = false) }
                            .onFailure { fail(it) }
                    }
                    return
                }
                listening = false
                main.post { if (gen == generation) runCatching { destroyOnMain() } }
                if (latestPartial.isNotBlank() &&
                    (error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                ) {
                    onFinal(latestPartial)
                } else {
                    onError(error)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Prefer on-device where the platform honours it (API 33+ extra
            // is a no-op string key on older versions via putExtra).
            putExtra("android.speech.extra.PREFER_OFFLINE", true)
        }
        recognizer = sr
        listening = true
        runCatching { sr.startListening(intent) }.onFailure {
            listening = false
            destroyOnMain()
            Log.w(TAG, "startListening failed", it)
            CocoCrashLog.record(context, "recognizer-start", it)
            runCatching { onError(SpeechRecognizer.ERROR_CLIENT) }
        }
    }

    companion object {
        private const val TAG = "CocoSpeechRecognizer"
    }
}
