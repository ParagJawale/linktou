// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.nectarlink.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coco calls Pollar: Coco-initiated ringing only, no Talk button.
 *
 * The service keeps one long-lived connection to the Coco voice server.
 * When Coco triggers a call, the server pushes `ring` over it and this
 * service shows the full-screen incoming-call screen with a ringtone.
 * Answer opens the voice session; Decline ends it without redial.
 *
 * The service stays in the foreground with an ongoing notification while
 * the bridge is on, so Android does not kill the connection in the
 * background. Once a host is set up it starts itself on app open and on
 * boot (CocoBootReceiver); Pollar stops it from that notification. Coco
 * rings only for urgent help or approval, never routine updates.
 */
class CocoCallService : Service(), CocoVoiceClient.Listener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var client: CocoVoiceClient? = null
    private var session: CocoVoiceSession? = null
    private var ringtone: Ringtone? = null
    private var connectJob: Job? = null
    private var callStartMs: Long = 0
    private var tickerJob: Job? = null
    private var currentRing: CocoVoiceProtocol.Ring? = null
    private var currentCallId: String? = null
    private var ringExpiryJob: Job? = null
    private var answerTimeoutJob: Job? = null
    private var listenJob: Job? = null
    private var listenNonce = 0L
    private var consecutiveListenErrors = 0
    private val mainHandler = Handler(Looper.getMainLooper())

    // Reconnect backoff lives on the service, not in one connect() run
    // (battery fix 2026-12-16): a server that accepts then drops used to
    // restart the delay at 1 s on every disconnect, a tight loop waking
    // the radio. The delay only resets after a connection stayed up for
    // STABLE_CONNECTION_MS, on a default-network change, or when Pollar
    // explicitly starts/restarts the bridge.
    @Volatile private var reconnectDelayMs = RECONNECT_INITIAL_MS
    /** Elapsed-realtime time before which no new attempt may start (backoff). */
    @Volatile private var nextAttemptNotBeforeMs = 0L
    @Volatile private var lastConnectAttemptMs = 0L
    @Volatile private var connectedSinceMs = 0L
    /** Set by Stop/quit: a late onDisconnected must not resurrect the bridge. */
    @Volatile private var bridgeStopped = false
    /** The disconnect caused by restartBridge closing the old client. */
    @Volatile private var ignoreNextDisconnect = false
    /** Ends a backoff wait early (network change, app open). One pending wake is enough. */
    private val reconnectWake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var lastDefaultNetwork: Network? = null
    private var networkCallbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (network == lastDefaultNetwork) return
            lastDefaultNetwork = network
            // A new default network may reach the voice server (back on
            // home Wi-Fi / tailnet): retry now instead of at the end of
            // a long-outage backoff. The minimum attempt interval in
            // connect() still bounds callback bursts.
            if (client == null && !bridgeStopped) {
                reconnectDelayMs = RECONNECT_INITIAL_MS
                nextAttemptNotBeforeMs = 0L
                reconnectWake.trySend(Unit)
            }
        }

        override fun onLost(network: Network) {
            if (network == lastDefaultNetwork) lastDefaultNetwork = null
        }
    }

    override fun onCreate() {
        super.onCreate()
        CocoCrashLog.install(this)
        instance = this
        networkCallbackRegistered = runCatching {
            val manager = getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
            manager.registerDefaultNetworkCallback(networkCallback)
            true
        }.onFailure { Log.w(TAG, "network callback not registered", it) }
            .getOrDefault(false)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_BRIDGE -> startBridge()
            ACTION_RESTART_BRIDGE -> restartBridge()
            ACTION_ANSWER -> currentRing?.let { answer(it) }
            ACTION_DECLINE -> currentRing?.let { decline(it) }
            ACTION_END -> if (currentCallId != null) endCall(currentCallId, "done") else dismissRinging("ended")
            ACTION_STOP -> stopBridge()
            else -> if (client == null && connectJob?.isActive != true) startBridge()
        }
        return START_STICKY
    }

    // ---- Bridge lifecycle ----

    private fun startBridge() {
        val settings = CocoSettings(this)
        if (!settings.configured) {
            bridgeStopped = true
            connectJob?.cancel()
            CocoCallState.setBridge(CocoBridgeStatus.Off)
            CocoCallState.set(CocoCallUiState.NeedsSetup("no_host"))
            // Nothing to keep alive before setup; do not sit in foreground.
            stopSelf()
            return
        }
        if (bridgeStopped) {
            // Explicit start after Stop/quit: fresh backoff, try now.
            bridgeStopped = false
            reconnectDelayMs = RECONNECT_INITIAL_MS
            nextAttemptNotBeforeMs = 0L
            lastConnectAttemptMs = 0L
        }
        if (client != null) {
            CocoCallState.setBridge(CocoBridgeStatus.Connected)
            startForegroundQuiet()
            return
        }
        CocoCallState.setBridge(CocoBridgeStatus.Connecting)
        startForegroundQuiet()
        // App open / boot is a user-present retry signal: do not sit out
        // a long backoff. The delay itself is kept, so a server that
        // keeps refusing still backs off from where it was.
        nextAttemptNotBeforeMs = 0L
        reconnectWake.trySend(Unit)
        connect()
    }

    /** After setup is saved: drop any old connection and reconnect fresh. */
    private fun restartBridge() {
        connectJob?.cancel()
        reconnectDelayMs = RECONNECT_INITIAL_MS
        nextAttemptNotBeforeMs = 0L
        lastConnectAttemptMs = 0L
        if (client != null) ignoreNextDisconnect = true
        client?.close()
        client = null
        startBridge()
    }

    private fun connect() {
        connectJob?.cancel()
        connectJob = scope.launch {
            while (isActive && client == null && !bridgeStopped) {
                // Backoff wait, ended early by a network change / app open.
                val backoffWaitMs = nextAttemptNotBeforeMs - SystemClock.elapsedRealtime()
                if (backoffWaitMs > 0) {
                    withTimeoutOrNull(backoffWaitMs) { reconnectWake.receive() }
                }
                nextAttemptNotBeforeMs = 0L
                // Minimum interval between attempt starts, never bypassed:
                // bounds accept-then-drop and callback bursts alike.
                if (lastConnectAttemptMs != 0L) {
                    val minWaitMs = lastConnectAttemptMs + RECONNECT_MIN_INTERVAL_MS -
                        SystemClock.elapsedRealtime()
                    if (minWaitMs > 0) delay(minWaitMs)
                }
                if (!isActive || client != null || bridgeStopped) break
                lastConnectAttemptMs = SystemClock.elapsedRealtime()
                val settings = CocoSettings(this@CocoCallService)
                val next = CocoVoiceClient(settings.host, settings.voicePort, settings.token, this@CocoCallService)
                if (next.connect()) {
                    // A superseded attempt (restart/app-open cancelled this
                    // job mid-connect) must not install its stale client,
                    // nor let its disconnect disturb the new attempt.
                    if (bridgeStopped || !isActive) {
                        ignoreNextDisconnect = true
                        next.close()
                    } else {
                        client = next
                    }
                    return@launch
                }
                next.close()
                if (bridgeStopped || !isActive) break
                // Honest status: unreachable right now, still retrying.
                // Battery: the delay doubles to a 5-minute cap (was 60 s),
                // so a long outage (off tailnet, server down) wakes the
                // radio at most every 5 minutes; a network change or app
                // open retries at once instead of waiting it out.
                CocoCallState.setBridge(CocoBridgeStatus.Unreachable)
                nextAttemptNotBeforeMs = SystemClock.elapsedRealtime() + reconnectDelayMs
                reconnectDelayMs = minOf(reconnectDelayMs * 2, RECONNECT_MAX_MS)
            }
        }
    }

    /**
     * Idle bridge runs as connectedDevice: phoneCall and microphone
     * foreground services may not be started from a boot receiver on
     * Android 14+, and the idle bridge uses no microphone. In a call the
     * type is upgraded to microphone|phoneCall (see onCallStarted), which
     * is started from the foreground Answer tap. Failures are logged and
     * fall back to connectedDevice, never swallowed silently.
     */
    private fun startForegroundQuiet(inCall: Boolean = false) {
        createChannels()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, idleNotification(), 0) }
                .onFailure { Log.w(TAG, "startForeground failed", it) }
            return
        }
        val wanted = if (inCall) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, idleNotification(), wanted)
        }.onFailure { first ->
            Log.w(TAG, "startForeground type=$wanted failed, falling back", first)
            runCatching {
                ServiceCompat.startForeground(
                    this, NOTIFICATION_ID, idleNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            }.onFailure { Log.w(TAG, "startForeground fallback failed", it) }
        }
    }

    private fun stopBridge() {
        // First, so the disconnect this causes cannot reconnect (and a
        // connect loop sitting in backoff cannot outlive the stop).
        bridgeStopped = true
        connectJob?.cancel()
        tickerJob?.cancel()
        tickerJob = null
        stopListening(cancelScheduled = true)
        endCall(currentCallId, "done")
        currentCallId = null
        client?.close()
        client = null
        stopRingtone()
        session?.stop()
        session = null
        CocoCallState.set(CocoCallUiState.Idle)
        CocoCallState.setBridge(CocoBridgeStatus.Off)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---- Incoming Coco call ----

    override fun onRing(ring: CocoVoiceProtocol.Ring) {
        currentRing = ring
        CocoCallState.set(CocoCallUiState.Ringing(ring))
        startRingtone()
        showRingNotification(ring)
        ringExpiryJob?.cancel()
        ringExpiryJob = scope.launch {
            delay(CocoVoiceProtocol.RING_TIMEOUT_SECONDS * 1_000L)
            val state = CocoCallState.state.value
            val stillPending = currentRing?.callId == ring.callId ||
                (state is CocoCallUiState.Answering && state.callId == ring.callId)
            if (stillPending && currentCallId == null) {
                // Unanswered (or Answer never confirmed): a miss, never
                // a re-ring. The server expires it too. This must fire
                // even after an Answer tap, so answer() does not clear
                // the only expiry guard.
                stopRingtone()
                currentRing = null
                answerTimeoutJob?.cancel()
                CocoCallState.set(CocoCallUiState.Ended("missed"))
                startForegroundQuiet()
            }
        }
    }

    private fun answer(ring: CocoVoiceProtocol.Ring) {
        stopRingtone()
        // Instant UI feedback: leave Ringing at once. currentRing is
        // kept until call_started so ring expiry can still end a
        // failed answer as missed; the 5 s watchdog below ends it
        // sooner with a clear error.
        CocoCallState.set(CocoCallUiState.Answering(ring.callId))
        startForegroundQuiet()
        val c = client
        if (c == null) {
            Log.e(TAG, "Answer tapped but voice client is null")
            failAnswer(ring.callId)
            return
        }
        c.answer(ring.callId) // queued off the main thread in the client
        answerTimeoutJob?.cancel()
        answerTimeoutJob = scope.launch {
            delay(ANSWER_CONFIRM_TIMEOUT_MS)
            val state = CocoCallState.state.value
            if (state is CocoCallUiState.Answering && state.callId == ring.callId) {
                Log.e(TAG, "No call_started within 5s of Answer for ${ring.callId}")
                failAnswer(ring.callId)
            }
        }
    }

    private fun failAnswer(callId: String) {
        stopRinging()
        answerTimeoutJob?.cancel()
        ringExpiryJob?.cancel()
        if (currentRing?.callId == callId) currentRing = null
        CocoCallState.set(CocoCallUiState.Ended("answer_failed"))
        startForegroundQuiet()
    }

    private fun decline(ring: CocoVoiceProtocol.Ring) {
        stopRingtone()
        ringExpiryJob?.cancel()
        answerTimeoutJob?.cancel()
        currentRing = null
        client?.decline(ring.callId) // queued off the main thread
        CocoCallState.set(CocoCallUiState.Ended("declined"))
        startForegroundQuiet()
    }

    override fun onCallStarted(callId: String, mode: String) {
        stopRinging()
        ringExpiryJob?.cancel()
        answerTimeoutJob?.cancel()
        currentRing = null
        currentCallId = callId
        callStartMs = System.currentTimeMillis()
        val sess = CocoVoiceSession(this, client ?: return).also { session = it }
        // Talkback: on-device SpeechRecognizer owns the microphone, so
        // PCM capture does not run (both fighting for the mic breaks
        // recognition). Playback starts now; listening starts when
        // Coco's trigger speech finishes (speaking_end), with a
        // fallback timer in case that message is ever lost.
        sess.startPlayback()
        consecutiveListenErrors = 0
        CocoCallState.set(
            CocoCallUiState.InCall(callId, mode, statusText = "Coco is speaking…"),
        )
        scheduleListening(delayMs = SPEECH_FALLBACK_MS)
        startForegroundQuiet(inCall = true)
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive && currentCallId == callId) {
                delay(1_000)
                val state = CocoCallState.state.value
                if (state is CocoCallUiState.InCall) {
                    CocoCallState.set(state.copy(seconds = (System.currentTimeMillis() - callStartMs) / 1_000))
                }
            }
        }
    }

    override fun onSpeaking(text: String) {
        // Coco is talking: do not listen over her.
        stopListening(cancelScheduled = true)
        val state = CocoCallState.state.value
        if (state is CocoCallUiState.InCall) {
            CocoCallState.set(
                state.copy(speakingText = text, listening = false,
                    listenReady = false, micLevel = 0f,
                    statusText = "Coco is speaking…"),
            )
        }
        // Fallback if speaking_end is lost: listen after a generous
        // window for a short spoken reply.
        scheduleListening(delayMs = SPEECH_FALLBACK_MS)
    }

    override fun onSpeakingEnd() {
        scheduleListening(delayMs = LISTEN_AFTER_SPEECH_MS)
    }

    override fun onTranscript(text: String, final: Boolean) {
        val state = CocoCallState.state.value
        if (state is CocoCallUiState.InCall && final) {
            CocoCallState.set(state.copy(transcript = text))
        }
    }

    override fun onVoiceAllow(actionId: String, transcript: String) {
        // The server returns the allow; this phone does nothing with it.
        // The trigger caller (Muse) completes the one pending action.
        Log.i(TAG, "voice allow for one action in this call")
    }

    override fun onAudio(pcm: ByteArray) {
        session?.playFrame(pcm)
    }

    override fun onEnd(callId: String, reason: String) {
        endCall(callId, reason)
    }

    override fun onError(code: String) {
        Log.e(TAG, "Coco voice error: $code")
        val state = CocoCallState.state.value
        if (state is CocoCallUiState.Answering) failAnswer(state.callId)
        if (state is CocoCallUiState.Ringing) dismissRinging("disconnected")
    }

    override fun onConnected() {
        connectedSinceMs = SystemClock.elapsedRealtime()
        CocoCallState.setBridge(CocoBridgeStatus.Connected)
        if (CocoCallState.state.value is CocoCallUiState.Connecting) {
            CocoCallState.set(CocoCallUiState.Idle)
        }
    }

    override fun onDisconnected() {
        val ignored = ignoreNextDisconnect
        ignoreNextDisconnect = false
        stopRinging()
        stopListening(cancelScheduled = true)
        // The 1 s call ticker must die here too: on a mid-call drop
        // currentCallId stayed set, so it ticked forever and the
        // reconnect below never ran (battery fix 2026-12-16).
        tickerJob?.cancel()
        tickerJob = null
        currentCallId = null
        session?.stop()
        session = null
        val state = CocoCallState.state.value
        if (state is CocoCallUiState.InCall || state is CocoCallUiState.Answering ||
            state is CocoCallUiState.Ringing
        ) {
            ringExpiryJob?.cancel()
            answerTimeoutJob?.cancel()
            currentRing = null
            CocoCallState.set(CocoCallUiState.Ended("disconnected"))
        }
        if (ignored || bridgeStopped) return
        client = null
        // Only a connection that stayed up resets the backoff; a short
        // one (accept-then-drop) waits the current delay, then doubles.
        val now = SystemClock.elapsedRealtime()
        if (connectedSinceMs != 0L && now - connectedSinceMs >= STABLE_CONNECTION_MS) {
            reconnectDelayMs = RECONNECT_INITIAL_MS
            nextAttemptNotBeforeMs = 0L
        } else {
            nextAttemptNotBeforeMs = now + reconnectDelayMs
            reconnectDelayMs = minOf(reconnectDelayMs * 2, RECONNECT_MAX_MS)
        }
        connectedSinceMs = 0L
        CocoCallState.setBridge(CocoBridgeStatus.Connecting)
        connect() // The bridge reconnects; a call never re-rings.
    }

    private fun endCall(callId: String?, reason: String) {
        // Stop ringing even when callId is null or this is a missed
        // ring: server END on missed cancels ringExpiryJob, which was
        // the only stopRingtone path, leaving the loop playing after
        // the screen closed (Pollar, 2026-12-13 17:57 IST).
        stopRinging()
        if (currentRing != null && currentCallId == null) currentRing = null
        if (callId == null) return
        stopListening(cancelScheduled = true)
        tickerJob?.cancel()
        ringExpiryJob?.cancel()
        answerTimeoutJob?.cancel()
        client?.end(callId, reason)
        session?.stop()
        session = null
        currentCallId = null
        CocoCallState.set(CocoCallUiState.Ended(reason))
        startForegroundQuiet()
    }

    // ---- Talkback: on-device speech recognition ----

    private fun scheduleListening(delayMs: Long) {
        listenJob?.cancel()
        listenJob = scope.launch {
            delay(delayMs)
            mainHandler.post { startListening() }
        }
    }

    private fun startListening() {
        val callId = currentCallId ?: return
        val state = CocoCallState.state.value as? CocoCallUiState.InCall ?: return
        if (state.muted) {
            CocoCallState.set(state.copy(listening = false, listenReady = false,
                micLevel = 0f, statusText = "Muted"))
            return
        }
        // The recognizer is owned by CocoCallActivity (foreground
        // Activity context). Creating SpeechRecognizer from this
        // Service is not used; see CocoSpeechRecognizer for the
        // proven 2026-12-11 crash cause and language fallback.
        val language = CocoSettings(this).speechLanguage
        // Honest timing: not "speak now" until the recognizer
        // reports onReadyForSpeech (onTalkReady). Speech during
        // Preparing was lost in the 2026-12-11 NO_MATCH tests.
        CocoCallState.set(
            state.copy(listening = true, listenReady = false, micLevel = 0f,
                statusText = "Preparing to listen… wait for Listening"),
        )
        CocoCallState.setListenRequest(
            CocoListenRequest(callId, language, ++listenNonce),
        )
    }

    private fun stopListening(cancelScheduled: Boolean = false) {
        if (cancelScheduled) listenJob?.cancel()
        CocoCallState.setListenRequest(null)
        val state = CocoCallState.state.value
        if (state is CocoCallUiState.InCall && state.listening) {
            CocoCallState.set(state.copy(listening = false, listenReady = false,
                micLevel = 0f))
        }
    }

    private fun onTalkStatus(text: String) {
        val state = CocoCallState.state.value
        if (state is CocoCallUiState.InCall) {
            CocoCallState.set(state.copy(listening = true, listenReady = false,
                micLevel = 0f, statusText = text))
        }
    }

    /** Recognizer is actually ready: now, and only now, speak. */
    private fun onTalkReady() {
        val state = CocoCallState.state.value
        if (state is CocoCallUiState.InCall && state.listening) {
            CocoCallState.set(state.copy(listening = true, listenReady = true,
                statusText = "Listening — speak now"))
        }
    }

    private fun onTalkRms(level: Float) {
        val state = CocoCallState.state.value
        if (state is CocoCallUiState.InCall && state.listening) {
            CocoCallState.set(state.copy(micLevel = level.coerceIn(0f, 1f)))
        }
    }

    private fun onPartialTranscript(partial: String) {
        val state = CocoCallState.state.value
        if (state is CocoCallUiState.InCall) {
            CocoCallState.set(
                state.copy(transcript = partial, listening = true,
                    listenReady = true, statusText = "Listening — speak now"),
            )
        }
    }

    private fun onFinalTranscript(callId: String, text: String, language: String) {
        CocoCallState.setListenRequest(null)
        if (currentCallId != callId) return
        consecutiveListenErrors = 0
        val clean = text.trim().take(MAX_TRANSCRIPT_CHARS)
        if (clean.isEmpty()) {
            onListenError(SpeechRecognizer.ERROR_NO_MATCH)
            return
        }
        Log.i(TAG, "talkback transcript (${clean.length} chars, $language)")
        client?.sendTranscript(callId, clean, language)
        val state = CocoCallState.state.value
        if (state is CocoCallUiState.InCall) {
            CocoCallState.set(
                state.copy(transcript = clean, listening = false,
                    listenReady = false, micLevel = 0f,
                    statusText = "Heard you. Coco is replying…"),
            )
        }
        // Server reply arrives as speaking/speaking_end, which restarts
        // listening. Fallback: listen again if no reply comes.
        scheduleListening(delayMs = REPLY_FALLBACK_MS)
    }

    private fun onListenError(error: Int) {
        CocoCallState.setListenRequest(null)
        if (currentCallId == null) return
        val state = CocoCallState.state.value as? CocoCallUiState.InCall ?: return
        consecutiveListenErrors += 1
        val message = when (error) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                "Microphone permission needed for talkback"
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                "Didn't catch that. Wait for Listening, then speak again…"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                "Speech language unavailable after trying fallbacks. " +
                    "Tap Talk to retry, or check Setup"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                "Speech recogniser busy. Retrying…"
            else -> "Talkback listening failed. Retrying…"
        }
        Log.w(TAG, "talkback recognizer error $error (x$consecutiveListenErrors)")
        client?.sendClientError("recognizer_error_$error")
        CocoCallState.set(state.copy(listening = false, listenReady = false,
            micLevel = 0f, statusText = message))
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
            error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
        ) return // user action needed; Talk button retries manually
        if (consecutiveListenErrors <= MAX_LISTEN_RETRIES) {
            scheduleListening(delayMs = LISTEN_RETRY_MS)
        } else {
            val s2 = CocoCallState.state.value
            if (s2 is CocoCallUiState.InCall) {
                CocoCallState.set(
                    s2.copy(listening = false, listenReady = false, micLevel = 0f,
                        statusText = "Tap Talk to try listening again"),
                )
            }
        }
    }

    /** Manual Talk button: reset error count and listen now. */
    private fun talkNow() {
        consecutiveListenErrors = 0
        listenJob?.cancel()
        mainHandler.post { startListening() }
    }

    // ---- Ringtone + notifications ----

    private fun startRingtone() {
        stopRingtone()
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        ringtone = RingtoneManager.getRingtone(this, uri)?.apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                isLooping = true
            }
            play()
        }
    }

    private fun stopRingtone() = stopRinging()

    /**
     * Single idempotent ring stop: ringtone, vibration, call
     * notification. Called on EVERY terminal transition (missed,
     * declined, ended, answer_failed, disconnected, destroy).
     * Safe to call repeatedly and from any thread; the captured
     * instance is stopped now and again on the main thread, since
     * Ringtone wraps a MediaPlayer whose stop can race looping
     * playback started on another thread.
     */
    private fun stopRinging() {
        val r = ringtone
        ringtone = null
        runCatching { r?.stop() }
        if (r != null) mainHandler.post { runCatching { r.stop() } }
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION") getSystemService(Vibrator::class.java)
            }
            vibrator?.cancel()
        }
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.cancel(NOTIFICATION_CALL_ID)
        }
    }

    /** Ringing dismissed without answer (close/end/error): terminal. */
    private fun dismissRinging(reason: String) {
        stopRinging()
        ringExpiryJob?.cancel()
        answerTimeoutJob?.cancel()
        val ring = currentRing
        currentRing = null
        if (ring != null) client?.end(ring.callId, reason)
        if (CocoCallState.state.value is CocoCallUiState.Ringing ||
            CocoCallState.state.value is CocoCallUiState.Answering
        ) {
            CocoCallState.set(CocoCallUiState.Ended(reason))
            startForegroundQuiet()
        }
    }

    private fun idleNotification(): Notification {
        val stop = PendingIntent.getService(
            this, 2,
            Intent(this, CocoCallService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_BRIDGE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.coco_bridge_title))
            .setContentText(getString(R.string.coco_bridge_text))
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 4, CocoCallActivity.setupIntent(this),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, getString(R.string.coco_bridge_stop), stop)
            .build()
    }

    private fun showRingNotification(ring: CocoVoiceProtocol.Ring) {
        val fullScreen = PendingIntent.getActivity(
            this, 3,
            CocoCallActivity.intent(this, ring),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_CALL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.coco_call_title))
            .setContentText(ring.text.ifEmpty { getString(R.string.coco_call_text) })
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setFullScreenIntent(fullScreen, true)
            .setAutoCancel(true)
            .setContentIntent(fullScreen)
            .build()
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_CALL_ID, notification)
        startActivity(CocoCallActivity.intent(this, ring))
    }

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_BRIDGE, getString(R.string.channel_coco_bridge), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_CALL, getString(R.string.channel_coco_call), NotificationManager.IMPORTANCE_HIGH)
                .apply {
                    setShowBadge(false)
                    setSound(null, null)
                    enableVibration(true)
                },
        )
    }

    override fun onDestroy() {
        bridgeStopped = true
        if (networkCallbackRegistered) {
            networkCallbackRegistered = false
            runCatching {
                getSystemService(ConnectivityManager::class.java)
                    ?.unregisterNetworkCallback(networkCallback)
            }
        }
        connectJob?.cancel()
        tickerJob?.cancel()
        ringExpiryJob?.cancel()
        answerTimeoutJob?.cancel()
        currentCallId = null
        stopListening(cancelScheduled = true)
        stopRingtone()
        session?.stop()
        session = null
        client?.close()
        client = null
        CocoCallState.setBridge(CocoBridgeStatus.Off)
        scope.cancel()
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CocoCallService"
        private const val CHANNEL_BRIDGE = "coco_bridge"
        private const val CHANNEL_CALL = "coco_call"
        private const val NOTIFICATION_ID = 31
        private const val NOTIFICATION_CALL_ID = 32
        private const val ANSWER_CONFIRM_TIMEOUT_MS = 5_000L
        private const val LISTEN_AFTER_SPEECH_MS = 600L
        private const val SPEECH_FALLBACK_MS = 16_000L
        private const val REPLY_FALLBACK_MS = 10_000L
        // Short gap between NO_MATCH retries so the next ready
        // window comes quickly; Preparing status covers the wait.
        private const val LISTEN_RETRY_MS = 350L
        private const val MAX_LISTEN_RETRIES = 6
        private const val MAX_TRANSCRIPT_CHARS = 500
        // Reconnect backoff: 2 s doubling to 5 min, attempts at least
        // 5 s apart, reset only after 60 s connected (see fields above).
        private const val RECONNECT_INITIAL_MS = 2_000L
        private const val RECONNECT_MAX_MS = 300_000L
        private const val RECONNECT_MIN_INTERVAL_MS = 5_000L
        private const val STABLE_CONNECTION_MS = 60_000L

        @Volatile
        private var instance: CocoCallService? = null

        const val ACTION_START_BRIDGE = "app.nectarlink.android.coco.START_BRIDGE"
        const val ACTION_RESTART_BRIDGE = "app.nectarlink.android.coco.RESTART_BRIDGE"
        const val ACTION_ANSWER = "app.nectarlink.android.coco.ANSWER"
        const val ACTION_DECLINE = "app.nectarlink.android.coco.DECLINE"
        const val ACTION_END = "app.nectarlink.android.coco.END"
        const val ACTION_STOP = "app.nectarlink.android.coco.STOP"

        /**
         * Starts the idle bridge if a host is configured. Safe to call on
         * every app open and from the boot receiver; a no-op before setup.
         * Android may still refuse a background foreground-service start:
         * that is logged, and the next app open retries.
         */
        fun startBridge(context: Context) {
            if (!CocoSettings(context).configured) return
            val intent = Intent(context, CocoCallService::class.java).setAction(ACTION_START_BRIDGE)
            runCatching { androidx.core.content.ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "can't start Coco call bridge", it) }
        }

        /** Reconnects with freshly saved settings; used by the setup form. */
        fun restartBridge(context: Context) {
            val intent = Intent(context, CocoCallService::class.java).setAction(ACTION_RESTART_BRIDGE)
            runCatching { androidx.core.content.ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "can't restart Coco call bridge", it) }
        }

        /** Quit: stop the bridge without starting the service to tell it so. */
        fun stopBridge(context: Context) {
            runCatching { context.stopService(Intent(context, CocoCallService::class.java)) }
                .onFailure { Log.w(TAG, "can't stop Coco call bridge", it) }
        }

        fun answer(context: Context) = startAction(context, ACTION_ANSWER)
        fun decline(context: Context) = startAction(context, ACTION_DECLINE)
        fun end(context: Context) = startAction(context, ACTION_END)

        private fun startAction(context: Context, action: String) {
            val intent = Intent(context, CocoCallService::class.java).setAction(action)
            runCatching {
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
            }.onFailure { Log.e(TAG, "can't deliver Coco call action $action", it) }
        }

        /** Mute / speaker / talk are session-local; call screen calls these. */
        fun setMuted(muted: Boolean) {
            val svc = instance
            svc?.session?.setMuted(muted)
            if (muted) svc?.stopListening(cancelScheduled = true)
            val state = CocoCallState.state.value
            if (state is CocoCallUiState.InCall) {
                CocoCallState.set(
                    state.copy(muted = muted, listening = if (muted) false else state.listening,
                        listenReady = if (muted) false else state.listenReady,
                        micLevel = if (muted) 0f else state.micLevel,
                        statusText = if (muted) "Muted" else state.statusText),
                )
            }
            if (!muted) svc?.talkNow()
        }

        fun setSpeaker(on: Boolean) {
            val sess = instance?.session
            val actual = sess?.setSpeaker(on) ?: false
            val volumeOk = sess?.speakerVolumeOk ?: false
            val state = CocoCallState.state.value
            if (state is CocoCallUiState.InCall) {
                CocoCallState.set(
                    state.copy(
                        speaker = actual,
                        routeError = when {
                            actual != on -> "Speaker routing failed on this phone"
                            actual && !volumeOk ->
                                "Speaker on, volume could not be raised"
                            else -> ""
                        },
                        statusText = if (actual) "Speaker on" else "Earpiece",
                    ),
                )
            }
        }

        fun talkNow() {
            instance?.talkNow()
        }

        /**
         * Call screen destroyed: if the call already ended (or never
         * started), make sure no ringtone outlives the screen. A live
         * Ringing/InCall state keeps ringing; service owns it.
         */
        fun onCallScreenDestroyed() {
            val state = CocoCallState.state.value
            if (state is CocoCallUiState.Ended || state is CocoCallUiState.Idle) {
                instance?.stopRinging()
            }
        }

        /** Talkback callbacks from the Activity-owned recognizer. */
        fun onTalkPartial(partial: String) {
            instance?.onPartialTranscript(partial)
        }

        fun onTalkFinal(callId: String, text: String, language: String) {
            instance?.onFinalTranscript(callId, text, language)
        }

        fun onTalkError(error: Int) {
            instance?.onListenError(error)
        }

        fun onTalkStatus(text: String) {
            instance?.onTalkStatus(text)
        }

        fun onTalkReady() {
            instance?.onTalkReady()
        }

        fun onTalkRms(level: Float) {
            instance?.onTalkRms(level)
        }
    }
}
