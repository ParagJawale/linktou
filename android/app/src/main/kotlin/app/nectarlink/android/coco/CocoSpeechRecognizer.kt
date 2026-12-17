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
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.Executor

/**
 * Talkback speech-to-text for a Coco call.
 *
 * Language fallback (2026-12-11 device test, Nothing A063 sdk35):
 * en-IN returned ERROR_LANGUAGE_UNAVAILABLE (13) because the en-IN
 * on-device model is not downloaded, and the old code also set
 * PREFER_OFFLINE on the default service, so the online fallback
 * failed the same way and talkback stopped. Now each listen walks a
 * bounded attempt plan: for every language in the chain, on-device
 * first, then the default service with online recognition allowed.
 * Chains: en-IN -> en-US -> device locale; hi-IN -> hi -> en-US;
 * mr-IN -> mr -> hi-IN -> en-US.
 *
 * Privacy: on-device recognition is preferred and stays on the
 * phone. If the on-device model for a language is missing, the
 * default recognition service (usually Google) may process the
 * audio online. That trade-off is stated in Setup; the alternative
 * on this phone was talkback not working at all.
 *
 * SpeechRecognizer must be created and driven on the main thread;
 * CocoCallActivity owns this and the service only requests listening
 * via CocoCallState.listenRequest. Callback names must never match
 * RecognitionListener members: a constructor callback named onError
 * shadowed the listener's onError and recursed to StackOverflowError
 * on 2026-12-11 (proven by Last error screenshot). Hence
 * onPartialResult/onFinalResult/onListenError/onStatusResult/
 * onReadyResult/onRmsResult.
 *
 * Reliability (2026-12-11 late tests): two calls transcribed
 * perfectly, the next two returned NO_MATCH four times each. Every
 * listen restarted the chain at the failing en-IN on-device
 * attempt, so seconds passed before a working recognizer was ready
 * and speech in that window was lost, while the UI already said
 * Listening. Now the last language+service that produced a
 * transcript is persisted and tried first, the UI only says
 * "Listening, speak now" after onReadyForSpeech (Preparing before
 * that), and onRmsChanged drives a mic level indicator.
 * Every transition is posted, never recursive, generation-guarded,
 * and wrapped so a recognizer failure never kills the app.
 * One utterance per start(). Nothing is recorded to disk.
 */
class CocoSpeechRecognizer(
    private val context: Context,
    private val onPartialResult: (String) -> Unit,
    private val onFinalResult: (String, String) -> Unit,
    private val onListenError: (Int) -> Unit,
    private val onStatusResult: (String) -> Unit = {},
    private val onReadyResult: () -> Unit = {},
    private val onRmsResult: (Float) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var generation = 0

    @Volatile
    var listening = false
        private set

    private data class Attempt(val languageTag: String, val onDevice: Boolean)

    fun start(languageTag: String) {
        main.post {
            runCatching { startPlan(languageTag) }.onFailure { fail(it) }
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
        recordError(SpeechRecognizer.ERROR_CLIENT)
        runCatching { onListenError(SpeechRecognizer.ERROR_CLIENT) }
    }

    private fun destroyOnMain() {
        runCatching { recognizer?.cancel() }
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun recordError(code: Int) {
        runCatching {
            CocoSettings(context).lastSpeechError =
                "${errorName(code)} (error $code)"
        }
    }

    /** Persist the setup that produced a transcript; tried first next listen. */
    private fun recordWorking(attempt: Attempt, selectedTag: String) {
        runCatching {
            CocoSettings(context).apply {
                lastWorkingSpeechLanguage = attempt.languageTag
                lastWorkingSpeechOnDevice = attempt.onDevice
                lastWorkingSpeechForLanguage = selectedTag
                lastSpeechLanguageUsed = attempt.languageTag +
                    if (attempt.onDevice) " (on-device)" else " (online service)"
            }
        }
    }

    /**
     * Preferred first attempt: last working language+service for this
     * selected language. Before this build recorded one, seed from
     * lastSpeechLanguageUsed ("en-US (online service)") if it is in
     * the chain, so the setup that worked on 2026-12-11 is reused
     * immediately after upgrade instead of re-walking failures.
     */
    private fun preferredAttempt(
        selectedTag: String,
        chain: List<String>,
        onDeviceAvailable: Boolean,
        defaultAvailable: Boolean,
    ): Attempt? {
        val settings = runCatching { CocoSettings(context) }.getOrNull() ?: return null
        fun usable(attempt: Attempt): Boolean =
            attempt.languageTag in chain &&
                if (attempt.onDevice) onDeviceAvailable else defaultAvailable
        val working = settings.lastWorkingSpeechLanguage
        if (working.isNotBlank() &&
            settings.lastWorkingSpeechForLanguage == selectedTag
        ) {
            val attempt = Attempt(working, settings.lastWorkingSpeechOnDevice)
            if (usable(attempt)) return attempt
        }
        val used = settings.lastSpeechLanguageUsed
        val tag = used.substringBefore(" (").trim()
        if (tag.isNotBlank()) {
            val attempt = Attempt(tag, onDevice = used.contains("(on-device)"))
            if (usable(attempt)) return attempt
        }
        return null
    }

    private fun startPlan(selectedTag: String) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            listening = false
            recordError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            onListenError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            return
        }
        val onDeviceAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }
                .getOrDefault(false)
        val defaultAvailable =
            runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
        if (!onDeviceAvailable && !defaultAvailable) {
            listening = false
            recordError(SpeechRecognizer.ERROR_CLIENT)
            onListenError(SpeechRecognizer.ERROR_CLIENT)
            return
        }
        val chain = languageChain(selectedTag)
        val plan = mutableListOf<Attempt>()
        // Last working setup first; the rest of the chain follows
        // deduplicated and is only walked on language/service errors.
        preferredAttempt(selectedTag, chain, onDeviceAvailable, defaultAvailable)
            ?.let { plan += it }
        for (tag in chain) {
            if (onDeviceAvailable) plan += Attempt(tag, onDevice = true)
            if (defaultAvailable) plan += Attempt(tag, onDevice = false)
        }
        val bounded = plan.distinct().take(MAX_ATTEMPTS)
        Log.i(TAG, "talkback plan for $selectedTag: $bounded")
        startAttempt(bounded, index = 0, selectedTag = selectedTag)
    }

    private fun startAttempt(plan: List<Attempt>, index: Int, selectedTag: String) {
        val attempt = plan.getOrNull(index)
        if (attempt == null) {
            listening = false
            destroyOnMain()
            val tried = plan.map { it.languageTag }.distinct().joinToString(", ")
            runCatching {
                CocoSettings(context).speechModelState =
                    "No speech language worked. Tried: $tried"
            }
            recordError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
            onStatusResult("Speech language unavailable. Tried $tried")
            onListenError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
            return
        }
        val gen = ++generation
        destroyOnMain()
        if (index > 0) {
            onStatusResult(
                "Trying ${languageLabel(attempt.languageTag)} speech" +
                    if (attempt.onDevice) " on this phone…" else "…",
            )
        }
        val sr = runCatching {
            if (attempt.onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        }.getOrNull()
        if (sr == null) {
            main.post {
                if (gen == generation) {
                    runCatching { startAttempt(plan, index + 1, selectedTag) }
                        .onFailure { fail(it) }
                }
            }
            return
        }
        var readyForSpeech = false
        var latestPartial = ""
        var lastRmsBucket = -1
        var lastRmsAtMs = 0L
        sr.setRecognitionListener(object : RecognitionListener {
            private fun stale() = gen != generation
            override fun onReadyForSpeech(params: Bundle?) {
                if (stale()) return
                readyForSpeech = true
                // Ready is not "worked": lastSpeechLanguageUsed and
                // the preferred attempt are only recorded on a final
                // transcript (recordWorking), never here.
                runCatching {
                    CocoSettings(context).speechModelState =
                        "${languageLabel(attempt.languageTag)} speech ready" +
                            if (attempt.onDevice) " on this phone" else " via online service"
                }
                runCatching { onReadyResult() }
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                if (stale()) return
                // Throttle: only forward when the displayed bucket
                // changes or 150 ms passed, so state updates stay
                // cheap. rmsdB is roughly -2..10 on Android.
                val level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                val bucket = (level * 12).toInt()
                val now = System.currentTimeMillis()
                if (bucket != lastRmsBucket || now - lastRmsAtMs >= 150L) {
                    lastRmsBucket = bucket
                    lastRmsAtMs = now
                    runCatching { onRmsResult(level) }
                }
            }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onPartialResults(partialResults: Bundle?) {
                if (stale()) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (partial.isNotEmpty()) {
                    latestPartial = partial
                    runCatching { onPartialResult(partial) }
                }
            }

            override fun onResults(results: Bundle?) {
                if (stale()) return
                listening = false
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: latestPartial
                main.post { if (gen == generation) runCatching { destroyOnMain() } }
                runCatching {
                    if (text.isNotEmpty()) {
                        recordWorking(attempt, selectedTag)
                        onFinalResult(text, attempt.languageTag)
                    } else {
                        recordError(SpeechRecognizer.ERROR_NO_MATCH)
                        onListenError(SpeechRecognizer.ERROR_NO_MATCH)
                    }
                }.onFailure { CocoCrashLog.record(context, "recognizer-final", it) }
            }

            override fun onError(error: Int) {
                if (stale()) return
                Log.w(
                    TAG,
                    "talkback attempt ${index + 1}/${plan.size} " +
                        "${attempt.languageTag} onDevice=${attempt.onDevice} " +
                        "ready=$readyForSpeech error=$error",
                )
                // Partial speech already heard wins over an error.
                if (latestPartial.isNotBlank() &&
                    (error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                ) {
                    listening = false
                    main.post { if (gen == generation) runCatching { destroyOnMain() } }
                    recordWorking(attempt, selectedTag)
                    runCatching { onFinalResult(latestPartial, attempt.languageTag) }
                        .onFailure { CocoCrashLog.record(context, "recognizer-error", it) }
                    return
                }
                val languageError =
                    error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
                val serviceError = !readyForSpeech && (
                    error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_NETWORK ||
                        error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                        error == SpeechRecognizer.ERROR_SERVER ||
                        error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                    )
                if ((languageError || serviceError) && index + 1 < plan.size) {
                    // Next language / service combination. Posted,
                    // never recursive inside this callback.
                    main.post {
                        if (gen == generation) {
                            runCatching { startAttempt(plan, index + 1, selectedTag) }
                                .onFailure { fail(it) }
                        }
                    }
                    return
                }
                listening = false
                main.post { if (gen == generation) runCatching { destroyOnMain() } }
                recordError(error)
                runCatching { onListenError(error) }
                    .onFailure { CocoCrashLog.record(context, "recognizer-error", it) }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, attempt.languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, attempt.languageTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Longer, sentence-friendly listen window: wait through
            // short pauses instead of ending on the first silence,
            // without holding a one-word "allow" for long. Bounded
            // values; recognizers may clamp them.
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                1_800L,
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                1_200L,
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                1_500L,
            )
            // No PREFER_OFFLINE: the on-device recognizer is offline
            // by construction, and forcing offline on the default
            // service made it fail LANGUAGE_UNAVAILABLE on
            // 2026-12-11 when the en-IN model was not downloaded.
            // The default service is allowed online recognition.
        }
        recognizer = sr
        listening = true
        runCatching { sr.startListening(intent) }.onFailure {
            Log.w(TAG, "startListening failed for $attempt", it)
            CocoCrashLog.record(context, "recognizer-start", it)
            main.post {
                if (gen == generation) {
                    runCatching { startAttempt(plan, index + 1, selectedTag) }
                        .onFailure { fail(it) }
                }
            }
        }
    }

    companion object {
        private const val TAG = "CocoSpeechRecognizer"
        private const val MAX_ATTEMPTS = 8

        /** Fallback chain per selected talkback language. */
        fun languageChain(selectedTag: String): List<String> {
            val deviceTag = runCatching { Locale.getDefault().toLanguageTag() }
                .getOrDefault("")
            val chain = when (selectedTag) {
                "en-IN" -> listOf("en-IN", "en-US", deviceTag, "en")
                "hi-IN" -> listOf("hi-IN", "hi", "en-US")
                "mr-IN" -> listOf("mr-IN", "mr", "hi-IN", "en-US")
                else -> listOf(selectedTag, "en-US", deviceTag)
            }
            return chain.filter { it.isNotBlank() }.distinct()
        }

        fun languageLabel(tag: String): String = when (tag) {
            "en-IN" -> "English (India)"
            "en-US" -> "English (US)"
            "en" -> "English"
            "hi-IN", "hi" -> "Hindi"
            "mr-IN", "mr" -> "Marathi"
            else -> tag
        }

        fun errorName(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
            SpeechRecognizer.ERROR_CLIENT -> "Speech recogniser error"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission needed"
            SpeechRecognizer.ERROR_NETWORK -> "Network error during speech recognition"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition network timeout"
            SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recogniser busy"
            SpeechRecognizer.ERROR_SERVER -> "Speech service error"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "Speech language not supported"
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Speech language unavailable on this phone"
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "Speech service disconnected"
            else -> "Speech recognition failed"
        }
    }
}

/**
 * On-device speech model readiness for Setup (API 34+).
 * checkRecognitionSupport reports installed/supported/pending
 * on-device languages; triggerModelDownload starts the download in
 * the background so future calls can stay on-device. Never blocks a
 * call: the fallback chain above works immediately either way.
 * Call from the main thread (Activity). Result is a plain sentence.
 */
object CocoSpeechSupport {
    fun checkAndDownload(
        context: Context,
        languageTag: String,
        onResult: (String) -> Unit,
    ) {
        val label = CocoSpeechRecognizer.languageLabel(languageTag)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            onResult("$label speech: on-device model check needs Android 14+, online fallback will be used if needed")
            return
        }
        val onDeviceAvailable =
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }
                .getOrDefault(false)
        if (!onDeviceAvailable) {
            onResult("$label speech: no on-device recogniser on this phone, online service fallback will be used")
            return
        }
        val sr = runCatching {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        }.getOrNull()
        if (sr == null) {
            onResult("$label speech: on-device recogniser unavailable, online fallback will be used")
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
        }
        val mainExecutor = Executor { command ->
            Handler(Looper.getMainLooper()).post(command)
        }
        var finished = false
        fun finish(message: String) {
            if (finished) return
            finished = true
            runCatching { CocoSettings(context).speechModelState = message }
            runCatching { sr.destroy() }
            runCatching { onResult(message) }
        }
        runCatching {
            sr.checkRecognitionSupport(
                intent,
                mainExecutor,
                object : RecognitionSupportCallback {
                    override fun onSupportResult(support: RecognitionSupport) {
                        runCatching {
                            val wanted = Locale.forLanguageTag(languageTag)
                            fun matches(tags: List<String>): Boolean =
                                tags.map { Locale.forLanguageTag(it) }.any {
                                    it.language == wanted.language &&
                                        (wanted.country.isEmpty() ||
                                            it.country.isEmpty() ||
                                            it.country == wanted.country)
                                }
                            when {
                                matches(support.installedOnDeviceLanguages) ->
                                    finish("$label speech model ready on this phone")
                                matches(support.pendingOnDeviceLanguages) ->
                                    finish("$label speech model downloading, online fallback until ready")
                                matches(support.supportedOnDeviceLanguages) -> {
                                    runCatching { sr.triggerModelDownload(intent) }
                                    finish(
                                        "$label speech model downloading for future calls, " +
                                            "online fallback until ready",
                                    )
                                }
                                else ->
                                    finish(
                                        "$label on-device model not available on this phone, " +
                                            "online fallback will be used",
                                    )
                            }
                        }.onFailure {
                            finish("$label speech model state unknown, fallback chain will be used")
                        }
                    }

                    override fun onError(error: Int) {
                        finish(
                            "$label speech model check failed " +
                                "(${CocoSpeechRecognizer.errorName(error)}), fallback chain will be used",
                        )
                    }
                },
            )
        }.onFailure {
            finish("$label speech model state unknown, fallback chain will be used")
        }
    }
}
