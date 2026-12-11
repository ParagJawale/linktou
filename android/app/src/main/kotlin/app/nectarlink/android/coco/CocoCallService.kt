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
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.nectarlink.android.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_BRIDGE -> startBridge()
            ACTION_RESTART_BRIDGE -> restartBridge()
            ACTION_ANSWER -> currentRing?.let { answer(it) }
            ACTION_DECLINE -> currentRing?.let { decline(it) }
            ACTION_END -> currentCallId?.let { endCall(it, "done") }
            ACTION_STOP -> stopBridge()
            else -> if (client == null && connectJob?.isActive != true) startBridge()
        }
        return START_STICKY
    }

    // ---- Bridge lifecycle ----

    private fun startBridge() {
        val settings = CocoSettings(this)
        if (!settings.configured) {
            CocoCallState.setBridge(CocoBridgeStatus.Off)
            CocoCallState.set(CocoCallUiState.NeedsSetup("no_host"))
            // Nothing to keep alive before setup; do not sit in foreground.
            stopSelf()
            return
        }
        if (client != null) {
            CocoCallState.setBridge(CocoBridgeStatus.Connected)
            startForegroundQuiet()
            return
        }
        CocoCallState.setBridge(CocoBridgeStatus.Connecting)
        startForegroundQuiet()
        connect()
    }

    /** After setup is saved: drop any old connection and reconnect fresh. */
    private fun restartBridge() {
        connectJob?.cancel()
        client?.close()
        client = null
        startBridge()
    }

    private fun connect() {
        connectJob?.cancel()
        connectJob = scope.launch {
            var delayMs = 1_000L
            while (isActive && client == null) {
                val settings = CocoSettings(this@CocoCallService)
                val next = CocoVoiceClient(settings.host, settings.voicePort, settings.token, this@CocoCallService)
                if (next.connect()) {
                    client = next
                    return@launch
                }
                // Honest status: unreachable right now, still retrying.
                CocoCallState.setBridge(CocoBridgeStatus.Unreachable)
                delay(delayMs)
                delayMs = minOf(delayMs * 2, 30_000L)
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
        endCall(currentCallId, "done")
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
        ringExpiryJob?.cancel()
        answerTimeoutJob?.cancel()
        currentRing = null
        currentCallId = callId
        callStartMs = System.currentTimeMillis()
        val sess = CocoVoiceSession(this, client ?: return).also { session = it }
        sess.startCapture()
        CocoCallState.set(CocoCallUiState.InCall(callId, mode))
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
        val state = CocoCallState.state.value
        if (state is CocoCallUiState.InCall) {
            CocoCallState.set(state.copy(speakingText = text))
        }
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
    }

    override fun onConnected() {
        CocoCallState.setBridge(CocoBridgeStatus.Connected)
        if (CocoCallState.state.value is CocoCallUiState.Connecting) {
            CocoCallState.set(CocoCallUiState.Idle)
        }
    }

    override fun onDisconnected() {
        client = null
        CocoCallState.setBridge(CocoBridgeStatus.Connecting)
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
        if (currentCallId == null) {
            connect() // The bridge reconnects; a call never re-rings.
        }
    }

    private fun endCall(callId: String?, reason: String) {
        if (callId == null) return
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

    private fun stopRingtone() {
        runCatching { ringtone?.stop() }
        ringtone = null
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
        stopRingtone()
        session?.stop()
        client?.close()
        scope.cancel()
        instance = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CocoCallService"
        private const val CHANNEL_BRIDGE = "coco_bridge"
        private const val CHANNEL_CALL = "coco_call"
        private const val NOTIFICATION_ID = 31
        private const val NOTIFICATION_CALL_ID = 32
        private const val ANSWER_CONFIRM_TIMEOUT_MS = 5_000L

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

        fun answer(context: Context) = startAction(context, ACTION_ANSWER)
        fun decline(context: Context) = startAction(context, ACTION_DECLINE)
        fun end(context: Context) = startAction(context, ACTION_END)

        private fun startAction(context: Context, action: String) {
            val intent = Intent(context, CocoCallService::class.java).setAction(action)
            runCatching {
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
            }.onFailure { Log.e(TAG, "can't deliver Coco call action $action", it) }
        }

        /** Mute / speaker are session-local; the call screen calls these. */
        fun setMuted(muted: Boolean) {
            instance?.session?.setMuted(muted)
            val state = CocoCallState.state.value
            if (state is CocoCallUiState.InCall) CocoCallState.set(state.copy(muted = muted))
        }

        fun setSpeaker(on: Boolean) {
            instance?.session?.setSpeaker(on)
            val state = CocoCallState.state.value
            if (state is CocoCallUiState.InCall) CocoCallState.set(state.copy(speaker = on))
        }
    }
}
