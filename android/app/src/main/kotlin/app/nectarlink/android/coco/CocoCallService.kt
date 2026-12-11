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
 * Coco calls Pollar (Phase 2) and Talk to Coco (Phase 1), in one service.
 *
 * The service keeps one long-lived connection to the Coco voice server.
 * When Coco triggers a call, the server pushes `ring` over it and this
 * service shows the full-screen incoming-call screen with a ringtone.
 * Answer opens the voice session; Decline ends it without redial.
 *
 * The service stays in the foreground with an ongoing notification while
 * the bridge is on, so Android does not kill the connection in the
 * background. Pollar starts it by tapping Talk to Coco and stops it from
 * that notification. It does not start itself on boot: always reachable
 * needs the service running, and that is Pollar's choice, shown on screen.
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

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_TALK -> startTalk()
            ACTION_ANSWER -> currentRing?.let { answer(it) }
            ACTION_DECLINE -> currentRing?.let { decline(it) }
            ACTION_END -> currentCallId?.let { endCall(it, "done") }
            ACTION_STOP -> stopBridge()
            else -> if (client == null) startBridge()
        }
        return START_STICKY
    }

    // ---- Bridge lifecycle ----

    private fun startBridge() {
        val settings = CocoSettings(this)
        if (!settings.configured) {
            CocoCallState.set(CocoCallUiState.NeedsSetup("no_host"))
            startForegroundQuiet()
            return
        }
        CocoCallState.set(CocoCallUiState.Connecting)
        startForegroundQuiet()
        connect()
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
                delay(delayMs)
                delayMs = minOf(delayMs * 2, 30_000L)
            }
        }
    }

    private fun startForegroundQuiet() {
        createChannels()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, idleNotification(), type)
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
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---- Phase 1: Talk to Coco ----

    private fun startTalk() {
        val settings = CocoSettings(this)
        if (!settings.configured) {
            CocoCallState.set(CocoCallUiState.NeedsSetup("no_host"))
            startActivity(CocoCallActivity.setupIntent(this))
            return
        }
        if (client == null) startBridge()
        scope.launch {
            var waited = 0
            while (client == null && waited < 10_000) {
                delay(200)
                waited += 200
            }
            val client = client ?: run {
                CocoCallState.set(CocoCallUiState.NeedsSetup("no_server"))
                return@launch
            }
            client.talkStart()
            startActivity(CocoCallActivity.intent(this@CocoCallService))
        }
    }

    // ---- Phase 2: incoming Coco call ----

    override fun onRing(ring: CocoVoiceProtocol.Ring) {
        currentRing = ring
        CocoCallState.set(CocoCallUiState.Ringing(ring))
        startRingtone()
        showRingNotification(ring)
        scope.launch {
            delay(CocoVoiceProtocol.RING_TIMEOUT_SECONDS * 1_000L)
            if (currentRing?.callId == ring.callId) {
                // Unanswered: a miss, never a re-ring. The server expires it too.
                stopRingtone()
                currentRing = null
                CocoCallState.set(CocoCallUiState.Ended("missed"))
                startForegroundQuiet()
            }
        }
    }

    private fun answer(ring: CocoVoiceProtocol.Ring) {
        stopRingtone()
        currentRing = null
        client?.answer(ring.callId)
    }

    private fun decline(ring: CocoVoiceProtocol.Ring) {
        stopRingtone()
        currentRing = null
        client?.decline(ring.callId)
        CocoCallState.set(CocoCallUiState.Ended("declined"))
        startForegroundQuiet()
    }

    override fun onCallStarted(callId: String, mode: String) {
        currentCallId = callId
        callStartMs = System.currentTimeMillis()
        val sess = CocoVoiceSession(this, client ?: return).also { session = it }
        sess.startCapture()
        CocoCallState.set(CocoCallUiState.InCall(callId, mode))
        startForegroundQuiet()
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
        Log.w(TAG, "Coco voice error: $code")
    }

    override fun onConnected() {
        if (CocoCallState.state.value is CocoCallUiState.Connecting) {
            CocoCallState.set(CocoCallUiState.Idle)
        }
    }

    override fun onDisconnected() {
        client = null
        session?.stop()
        session = null
        if (CocoCallState.state.value is CocoCallUiState.InCall) {
            CocoCallState.set(CocoCallUiState.Ended("disconnected"))
        }
        if (currentCallId == null && currentRing == null) {
            connect() // The bridge reconnects; a call never re-rings.
        }
    }

    private fun endCall(callId: String?, reason: String) {
        if (callId == null) return
        tickerJob?.cancel()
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

        @Volatile
        private var instance: CocoCallService? = null

        const val ACTION_START_TALK = "app.nectarlink.android.coco.START_TALK"
        const val ACTION_ANSWER = "app.nectarlink.android.coco.ANSWER"
        const val ACTION_DECLINE = "app.nectarlink.android.coco.DECLINE"
        const val ACTION_END = "app.nectarlink.android.coco.END"
        const val ACTION_STOP = "app.nectarlink.android.coco.STOP"

        fun startTalk(context: Context) {
            val intent = Intent(context, CocoCallService::class.java).setAction(ACTION_START_TALK)
            runCatching { androidx.core.content.ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "can't start Coco talk", it) }
        }

        fun answer(context: Context) {
            context.startService(Intent(context, CocoCallService::class.java).setAction(ACTION_ANSWER))
        }

        fun decline(context: Context) {
            context.startService(Intent(context, CocoCallService::class.java).setAction(ACTION_DECLINE))
        }

        fun end(context: Context) {
            context.startService(Intent(context, CocoCallService::class.java).setAction(ACTION_END))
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
