// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.nectarlink.android.R
import app.nectarlink.android.ui.Preferences
import app.nectarlink.android.ui.theme.NectarlinkTheme
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

/**
 * The full-screen Coco call screen: ringing, in-call, and first-run setup.
 *
 * Ringing shows Coco's avatar, the update in one short line, Answer and
 * Decline. In-call shows the live line, a timer, End, Mute and Speaker.
 * When the voice server is not set up yet, it shows the setup form
 * instead: pair with a 6-digit code from Coco, or enter the token by
 * hand, so the phone test is self-contained.
 */
class CocoCallActivity : ComponentActivity() {
    // Talkback recognizer lives here, in the foreground Activity;
    // the service only posts a CocoListenRequest and receives
    // partial/final/error callbacks. (The 2026-12-11 crashes were a
    // shadowed onError callback recursing, not the service context;
    // see CocoSpeechRecognizer.)
    private var talkRecognizer: CocoSpeechRecognizer? = null
    private var activeListenNonce: Long = -1L

    // Microphone permission for talkback, requested in-app so a fresh
    // install never hits a dead "Microphone permission needed" status
    // with no way to grant it (2026-12-11 device test: Pollar had to
    // grant it by hand in Android Settings).
    private var micGranted by mutableStateOf(false)

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            micGranted = granted
            if (granted) {
                // If a call is waiting on talkback, listen right away.
                CocoCallService.talkNow()
            } else if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                // Permanently denied: the dialog will not show again,
                // so send Pollar to the app permission settings.
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName"),
                        ),
                    )
                }
            }
        }

    private fun refreshMicGranted() {
        micGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestMicPermission() {
        refreshMicGranted()
        if (!micGranted) {
            runCatching { micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CocoCrashLog.install(this)
        refreshMicGranted()
        lifecycleScope.launch {
            CocoCallState.listenRequest.collect { request ->
                runCatching { onListenRequest(request) }
                    .onFailure { CocoCrashLog.record(this@CocoCallActivity, "listen-request", it) }
            }
        }
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
        )
        val preferences = Preferences(this)
        val activity = this
        // Setup is shown when asked for (Settings entry, bridge
        // notification) or when no host is configured yet. It is never
        // an endless Connecting screen.
        val openSetup = intent?.getBooleanExtra(EXTRA_SETUP, false) == true ||
            !CocoSettings(this).configured
        setContent {
            val appearance by preferences.appearance.collectAsStateWithLifecycle()
            NectarlinkTheme(appearance = appearance) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val state by CocoCallState.state.collectAsStateWithLifecycle()
                    val bridge by CocoCallState.bridge.collectAsStateWithLifecycle()
                    var showSetup by remember { mutableStateOf(openSetup) }
                    var showStatus by remember { mutableStateOf(false) }
                    when (val s = state) {
                        is CocoCallUiState.Ringing -> RingingScreen(
                            ring = s.ring,
                            onAnswer = { CocoCallService.answer(activity) },
                            onDecline = { CocoCallService.decline(activity) },
                        )
                        is CocoCallUiState.Answering -> AnsweringScreen()
                        is CocoCallUiState.InCall -> InCallScreen(
                            state = s,
                            micGranted = micGranted,
                            onAllowMic = { requestMicPermission() },
                            onEnd = { CocoCallService.end(activity) },
                        )
                        else -> when {
                            showSetup || s is CocoCallUiState.NeedsSetup -> {
                                val settings = CocoSettings(activity)
                                SetupScreen(
                                    reason = (s as? CocoCallUiState.NeedsSetup)?.reason ?: "edit",
                                    initialHost = settings.host,
                                    initialPort = settings.port,
                                    initialToken = settings.token,
                                    onSave = { host, port, token ->
                                        CocoSettings(activity).apply {
                                            this.host = host
                                            this.port = port
                                            this.token = token
                                        }
                                        CocoCallState.set(CocoCallUiState.Idle)
                                        // Bridge starts now; stay on screen
                                        // showing its real status, with Close.
                                        CocoCallService.restartBridge(activity)
                                        showSetup = false
                                        showStatus = true
                                    },
                                    micGranted = micGranted,
                                    onAllowMic = { requestMicPermission() },
                                    onClose = { finish() },
                                )
                            }
                            s is CocoCallUiState.Ended && !showStatus -> EndedScreen(
                                reason = s.reason,
                                onClose = { finish() },
                            )
                            else -> BridgeStatusScreen(
                                status = bridge,
                                onEditSetup = { showSetup = true },
                                onClose = { finish() },
                            )
                        }
                    }
                }
            }
        }
    }

    private fun onListenRequest(request: CocoListenRequest?) {
        if (request == null) {
            activeListenNonce = -1L
            talkRecognizer?.stop()
            return
        }
        if (isFinishing || isDestroyed) return
        if (request.nonce == activeListenNonce) return
        activeListenNonce = request.nonce
        // Fresh recognizer per request so callbacks bind to this
        // callId/language, never a stale one. Old one is stopped.
        talkRecognizer?.stop()
        talkRecognizer = CocoSpeechRecognizer(
            context = this,
            onPartialResult = { CocoCallService.onTalkPartial(it) },
            onFinalResult = { text, usedLanguage ->
                CocoCallService.onTalkFinal(request.callId, text, usedLanguage)
            },
            onListenError = { CocoCallService.onTalkError(it) },
            onStatusResult = { CocoCallService.onTalkStatus(it) },
            onReadyResult = { CocoCallService.onTalkReady() },
            onRmsResult = { CocoCallService.onTalkRms(it) },
        )
        talkRecognizer?.start(request.language)
    }

    override fun onStop() {
        // Screen off / backgrounded mid-call: listening stops
        // gracefully; the request stays posted and onStart retries.
        talkRecognizer?.stop()
        activeListenNonce = -1L
        super.onStop()
    }

    override fun onStart() {
        super.onStart()
        refreshMicGranted()
        CocoCallState.listenRequest.value?.let { onListenRequest(it) }
    }

    override fun onDestroy() {
        talkRecognizer?.stop()
        talkRecognizer = null
        // No ringtone may outlive a closed, already-ended call screen.
        CocoCallService.onCallScreenDestroyed()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_SETUP, false)) recreate()
    }

    companion object {
        private const val EXTRA_SETUP = "coco_setup"
        private const val EXTRA_CALL_ID = "call_id"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_SOURCE = "source"
        private const val EXTRA_TIER = "tier"

        fun intent(context: Context, ring: CocoVoiceProtocol.Ring? = null): Intent {
            return Intent(context, CocoCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                ring?.let {
                    putExtra(EXTRA_CALL_ID, it.callId)
                    putExtra(EXTRA_TEXT, it.text)
                    putExtra(EXTRA_SOURCE, it.source)
                    putExtra(EXTRA_TIER, it.tier)
                }
            }
        }

        /** Opens the one-time setup / bridge status screen. */
        fun setupIntent(context: Context): Intent {
            return intent(context).putExtra(EXTRA_SETUP, true)
        }
    }
}

// Modern caller UI, 2026-12-13: Coco face, warm dark gradient,
// pulsing rings while ringing, state ring in call. Logic unchanged.
// Motion values from better-motion: press scale 0.96 over 150ms
// ease-out; image outline white 0.1 in dark (better-ui).

private val CocoBgTop = Color(0xFF2A1B12)
private val CocoBgBottom = Color(0xFF14100D)
private val CocoOrange = Color(0xFFF97316)
private val CocoCream = Color(0xFFFFF7ED)
private val CocoMuted = Color(0xFFD6C7B8)
private val CocoGreen = Color(0xFF22C55E)
private val CocoRed = Color(0xFFEF4444)
private val CocoCard = Color(0xFF2E211A)

@Composable
private fun CocoCallBackground(content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(CocoBgTop, CocoBgBottom))),
    ) { content() }
}


@Composable
private fun CocoFullBackground(dim: Float = 0f, content: @Composable () -> Unit) {
    Box(modifier = Modifier.fillMaxSize().background(CocoBgBottom)) {
        Image(
            painter = painterResource(R.drawable.coco_full),
            contentDescription = "Coco",
            contentScale = ContentScale.Crop,
            alignment = Alignment.TopCenter,
            modifier = Modifier.fillMaxSize(),
        )
        if (dim > 0f) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim)))
        }
        // Top scrim for status pill legibility.
        Box(
            modifier = Modifier.fillMaxWidth().height(220.dp).align(Alignment.TopCenter)
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.55f), Color.Transparent))),
        )
        // Bottom scrim for name, card and controls.
        Box(
            modifier = Modifier.fillMaxWidth().height(560.dp).align(Alignment.BottomCenter)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.88f)))),
        )
        content()
    }
}

@Composable
private fun EndPillButton(label: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = tween(durationMillis = 150),
        label = "press-end",
    )
    Box(
        modifier = Modifier.width(220.dp).height(68.dp).scale(scale)
            .shadow(16.dp, RoundedCornerShape(999.dp)).clip(RoundedCornerShape(999.dp))
            .background(CocoRed)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_coco_phone),
            contentDescription = label,
            tint = Color.White,
            modifier = Modifier.size(32.dp).rotate(135f),
        )
    }
}

@Composable
private fun CocoFace(size: androidx.compose.ui.unit.Dp, ringColor: Color, pulsing: Boolean) {
    val transition = rememberInfiniteTransition(label = "coco-rings")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "pulse",
    )
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(size + 56.dp)) {
        if (pulsing) {
            listOf(0f, 0.5f).forEach { offset ->
                val phase = (pulse + offset) % 1f
                Box(
                    modifier = Modifier
                        .size(size)
                        .scale(1f + phase * 0.45f)
                        .clip(CircleShape)
                        .border(2.dp, ringColor.copy(alpha = (1f - phase) * 0.55f), CircleShape),
                )
            }
        }
        Box(
            modifier = Modifier
                .size(size + 10.dp)
                .clip(CircleShape)
                .background(ringColor.copy(alpha = 0.18f)),
        )
        Image(
            painter = painterResource(R.drawable.coco_face),
            contentDescription = "Coco",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(size)
                .shadow(24.dp, CircleShape)
                .clip(CircleShape)
                .border(1.dp, Color.White.copy(alpha = 0.1f), CircleShape),
        )
    }
}

@Composable
private fun Avatar() {
    CocoFace(size = 120.dp, ringColor = CocoOrange, pulsing = false)
}

@Composable
private fun CallActionButton(
    label: String,
    container: Color,
    content: Color,
    rotateIcon: Float = 0f,
    outlined: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = tween(durationMillis = 150),
        label = "press",
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(76.dp)
                .scale(scale)
                .shadow(if (outlined) 0.dp else 16.dp, CircleShape)
                .clip(CircleShape)
                .background(container)
                .then(
                    if (outlined) Modifier.border(2.dp, CocoRed.copy(alpha = 0.8f), CircleShape)
                    else Modifier,
                )
                .clickable(interactionSource = interaction, indication = null, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_coco_phone),
                contentDescription = label,
                tint = content,
                modifier = Modifier.size(34.dp).rotate(rotateIcon),
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(text = label, color = CocoCream, style = MaterialTheme.typography.titleSmall)
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
            .padding(horizontal = 16.dp, vertical = 7.dp),
    ) {
        Text(
            text = text,
            color = color,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun RingingScreen(ring: CocoVoiceProtocol.Ring, onAnswer: () -> Unit, onDecline: () -> Unit) {
    CocoFullBackground {
        Column(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 28.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StatusPill(text = stringResource(R.string.coco_call_title), color = CocoOrange)
            Spacer(Modifier.weight(1f))
            Text(text = "Coco", color = CocoCream, style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(14.dp))
            Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(28.dp))
                    .padding(16.dp),
            ) {
                Text(
                    text = ring.text.ifEmpty { stringResource(R.string.coco_call_text) },
                    color = CocoCream, style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(28.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(88.dp), verticalAlignment = Alignment.CenterVertically) {
                CallActionButton(label = stringResource(R.string.coco_decline), container = CocoRed, content = Color.White, rotateIcon = 135f, onClick = onDecline)
                CallActionButton(label = stringResource(R.string.coco_answer), container = CocoGreen, content = Color.White, onClick = onAnswer)
            }
            Spacer(Modifier.height(10.dp))
        }
    }
}

@Composable
private fun AnsweringScreen() {
    CocoFullBackground(dim = 0.15f) {
        Column(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StatusPill(text = stringResource(R.string.coco_connecting), color = CocoOrange)
            Spacer(Modifier.weight(1f))
            Text(text = "Coco", color = CocoCream, style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun InCallScreen(
    state: CocoCallUiState.InCall,
    micGranted: Boolean,
    onAllowMic: () -> Unit,
    onEnd: () -> Unit,
) {
    // Single status source, fixed priority, one Text only. This
    // kills the Preparing/Listening overlap: status never renders
    // twice and never changes layout height between states.
    val speaking = state.speakingText.isNotEmpty() && !state.listening
    val statusText = when {
        state.routeError.isNotEmpty() -> state.routeError
        state.listenReady -> "Listening, speak now"
        state.statusText.isNotEmpty() -> state.statusText
        state.listening -> "Preparing to listen"
        speaking -> "Coco is speaking"
        else -> "Connected"
    }
    val statusColor = when {
        state.routeError.isNotEmpty() -> CocoRed
        state.listenReady -> CocoGreen
        speaking -> CocoOrange
        else -> CocoMuted
    }
    CocoFullBackground(dim = 0.28f) {
        Column(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StatusPill(
                text = statusText + "  " + "%02d:%02d".format(state.seconds / 60, state.seconds % 60),
                color = statusColor,
            )
            Spacer(Modifier.weight(1f))
            Text(text = "Coco", color = CocoCream, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(14.dp))
            if (state.speakingText.isNotEmpty() || state.transcript.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(28.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(28.dp))
                        .padding(16.dp),
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        if (state.speakingText.isNotEmpty()) {
                            Text(
                                text = state.speakingText,
                                color = CocoCream,
                                style = MaterialTheme.typography.bodyLarge,
                                textAlign = TextAlign.Center,
                            )
                        }
                        if (state.transcript.isNotEmpty()) {
                            if (state.speakingText.isNotEmpty()) Spacer(Modifier.height(10.dp))
                            Text(
                                text = "You: ${state.transcript}",
                                color = CocoOrange,
                                style = MaterialTheme.typography.bodyLarge,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
            if (state.listening) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = "Mic", color = CocoMuted, style = MaterialTheme.typography.bodySmall)
                    val filled = (state.micLevel * 12).toInt().coerceIn(0, 12)
                    repeat(12) { index ->
                        Box(
                            modifier = Modifier
                                .size(width = 14.dp, height = 8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (index < filled) {
                                        if (state.listenReady) CocoGreen else CocoMuted
                                    } else {
                                        Color.White.copy(alpha = 0.14f)
                                    },
                                ),
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
            if (!micGranted && state.statusText.contains("Microphone permission")) {
                Button(onClick = onAllowMic) { Text("Allow microphone") }
                Spacer(Modifier.height(16.dp))
            }
            Column(
                modifier = Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp, bottomStart = 32.dp, bottomEnd = 32.dp))
                    .background(Color.Black.copy(alpha = 0.62f))
                    .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(32.dp))
                    .padding(horizontal = 16.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton(onClick = { CocoCallService.setMuted(!state.muted) }) {
                        Text(stringResource(if (state.muted) R.string.coco_unmute else R.string.coco_mute))
                    }
                    FilledTonalButton(onClick = { CocoCallService.setSpeaker(!state.speaker) }) {
                        Text(stringResource(if (state.speaker) R.string.coco_earpiece else R.string.coco_speaker))
                    }
                    FilledTonalButton(
                        onClick = { CocoCallService.talkNow() },
                        enabled = !state.listening && !state.muted,
                    ) {
                        Text(stringResource(R.string.coco_talk_now))
                    }
                }
                Spacer(Modifier.height(18.dp))
                EndPillButton(label = stringResource(R.string.coco_end), onClick = onEnd)
            }
        }
    }
}


@Composable
private fun EndedScreen(reason: String, onClose: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = when (reason) {
                "declined" -> stringResource(R.string.coco_call_declined)
                "missed" -> stringResource(R.string.coco_call_missed)
                "disconnected" -> stringResource(R.string.coco_call_dropped)
                "answer_failed" -> stringResource(R.string.coco_answer_failed)
                else -> stringResource(R.string.coco_call_ended)
            },
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onClose) {
            Text(stringResource(R.string.coco_close))
        }
    }
}

@Composable
private fun BridgeStatusScreen(
    status: CocoBridgeStatus,
    onEditSetup: () -> Unit,
    onClose: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Avatar()
        Spacer(Modifier.height(24.dp))
        Text(
            text = stringResource(
                when (status) {
                    CocoBridgeStatus.Connected -> R.string.coco_bridge_connected
                    CocoBridgeStatus.Connecting -> R.string.coco_bridge_connecting
                    CocoBridgeStatus.Unreachable -> R.string.coco_bridge_unreachable
                    CocoBridgeStatus.Off -> R.string.coco_bridge_off
                },
            ),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        FilledTonalButton(onClick = onEditSetup) {
            Text(stringResource(R.string.coco_setup_edit))
        }
        TextButton(onClick = onClose) {
            Text(stringResource(R.string.coco_close))
        }
    }
}

@Composable
private fun SetupScreen(
    reason: String,
    initialHost: String,
    initialPort: Int,
    initialToken: String,
    onSave: (String, Int, String) -> Unit,
    micGranted: Boolean,
    onAllowMic: () -> Unit,
    onClose: () -> Unit,
) {
    var host by remember(initialHost) {
        mutableStateOf(initialHost.ifBlank { DEFAULT_COCO_HOST })
    }
    var port by remember(initialPort) {
        mutableStateOf(
            (if (initialPort in 1..65535) initialPort else CocoVoiceProtocol.DEFAULT_PORT).toString(),
        )
    }
    var token by remember(initialToken) { mutableStateOf(initialToken) }
    var code by remember { mutableStateOf("") }
    var pairing by remember { mutableStateOf(false) }
    var pairError by remember { mutableStateOf<Int?>(null) }
    var showManual by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(32.dp)
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Avatar()
        Spacer(Modifier.height(24.dp))
        Text(text = stringResource(R.string.coco_setup_title), style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            text = if (reason == "no_server") {
                stringResource(R.string.coco_setup_no_server)
            } else {
                stringResource(R.string.coco_setup_text)
            },
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = host,
            onValueChange = {
                host = it
                pairError = null
            },
            label = { Text(stringResource(R.string.coco_setup_host)) },
            singleLine = true,
            enabled = !pairing,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = port,
            onValueChange = {
                port = it.filter(Char::isDigit)
                pairError = null
            },
            label = { Text(stringResource(R.string.coco_setup_port)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            enabled = !pairing,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(24.dp))
        // Talkback recognition language, saved immediately.
        val settingsContext = androidx.compose.ui.platform.LocalContext.current
        var speechLanguage by remember {
            mutableStateOf(CocoSettings(settingsContext).speechLanguage)
        }
        Text(
            text = stringResource(R.string.coco_speech_language),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("en-IN" to "English", "hi-IN" to "Hindi", "mr-IN" to "Marathi")
                .forEach { (tag, label) ->
                    if (speechLanguage == tag) {
                        Button(onClick = {}) { Text(label) }
                    } else {
                        FilledTonalButton(onClick = {
                            speechLanguage = tag
                            CocoSettings(settingsContext).speechLanguage = tag
                        }) { Text(label) }
                    }
                }
        }
        Spacer(Modifier.height(16.dp))
        if (micGranted) {
            Text(
                text = "Microphone allowed for talkback",
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        } else {
            Button(onClick = onAllowMic) {
                Text("Allow microphone")
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Coco needs the microphone to hear your reply on a call.",
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center,
            )
        }
        // Talkback readiness: model state (API 34+ check + background
        // download), last language that worked, last error in plain
        // words. Checking never blocks a call; the recognizer
        // fallback chain works immediately either way.
        var modelState by remember(speechLanguage) {
            mutableStateOf(CocoSettings(settingsContext).speechModelState)
        }
        // Model check/download runs only here in Setup, never
        // during a call, so it cannot interfere with listening.
        LaunchedEffect(speechLanguage) {
            CocoSpeechSupport.checkAndDownload(settingsContext, speechLanguage) { message ->
                modelState = message
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = "Talkback readiness",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = buildString {
                append("Language: ")
                append(CocoSpeechRecognizer.languageLabel(speechLanguage))
                append(" (fallbacks: ")
                append(
                    CocoSpeechRecognizer.languageChain(speechLanguage)
                        .drop(1).joinToString(", ") {
                            CocoSpeechRecognizer.languageLabel(it)
                        },
                )
                append(")")
                if (modelState.isNotEmpty()) {
                    append("\n")
                    append(modelState)
                }
                val used = CocoSettings(settingsContext).lastSpeechLanguageUsed
                if (used.isNotEmpty()) {
                    append("\nLast worked: ")
                    append(used)
                    append(" (tried first next listen)")
                }
                val speechError = CocoSettings(settingsContext).lastSpeechError
                if (speechError.isNotEmpty()) {
                    append("\nLast speech error: ")
                    append(speechError)
                }
                append(
                    "\nThe last speech setup that worked is tried first. " +
                        "Otherwise on-device speech is tried first; if the " +
                        "model is missing, the phone speech service may " +
                        "process audio online so talkback still works.",
                )
            },
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
        )
        val lastError = CocoCrashLog.lastError(settingsContext)
        if (lastError.isNotEmpty()) {
            Spacer(Modifier.height(24.dp))
            Text(
                text = "Last error:\n$lastError",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.height(24.dp))
        Text(
            text = stringResource(R.string.coco_setup_pair_text),
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        val pairErrorRes = pairError
        OutlinedTextField(
            value = code,
            onValueChange = {
                code = it.filter(Char::isDigit).take(6)
                pairError = null
            },
            label = { Text(stringResource(R.string.coco_pair_code)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            enabled = !pairing,
            isError = pairErrorRes != null,
            supportingText = if (pairErrorRes != null) {
                {
                    Text(
                        text = stringResource(pairErrorRes),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            } else {
                null
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = {
                if (pairing) return@Button
                val pairHost = host.trim()
                val pairPort = port.toIntOrNull() ?: CocoVoiceProtocol.DEFAULT_PORT
                val pairCode = code
                pairing = true
                pairError = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        pairWithCoco(pairHost, pairPort, pairCode)
                    }
                    pairing = false
                    when (result) {
                        is CocoPairResult.Success -> onSave(result.host, result.port, result.token)
                        CocoPairResult.WrongCode -> pairError = R.string.coco_pair_failed
                        CocoPairResult.Unreachable -> pairError = R.string.coco_pair_unreachable
                        CocoPairResult.Failed -> pairError = R.string.coco_pair_failed
                    }
                }
            },
            enabled = code.length == 6 && host.isNotBlank() && !pairing,
        ) {
            if (pairing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    color = MaterialTheme.colorScheme.onPrimary,
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.size(8.dp))
                Text(stringResource(R.string.coco_pairing))
            } else {
                Text(stringResource(R.string.coco_pair_button))
            }
        }
        Spacer(Modifier.height(8.dp))
        TextButton(
            onClick = { showManual = !showManual },
            enabled = !pairing,
        ) {
            Text(
                stringResource(
                    if (showManual) R.string.coco_setup_manual_hide else R.string.coco_setup_manual,
                ),
            )
        }
        if (showManual) {
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text(stringResource(R.string.coco_setup_token)) },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                enabled = !pairing,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
            Button(
                onClick = {
                    onSave(
                        host.trim(),
                        port.toIntOrNull() ?: CocoVoiceProtocol.DEFAULT_PORT,
                        token.trim(),
                    )
                },
                enabled = host.isNotBlank() && !pairing,
            ) {
                Text(stringResource(R.string.coco_setup_save))
            }
        }
        TextButton(onClick = onClose, enabled = !pairing) {
            Text(stringResource(R.string.coco_close))
        }
    }
}

/** The production voice server (VPS Tailscale address), prefilled on first setup. */
// No built-in host: the setup screen starts blank and pairing
// provisioning fills in the voice server host for this install.
private const val DEFAULT_COCO_HOST = ""

private sealed interface CocoPairResult {
    data class Success(val host: String, val port: Int, val token: String) : CocoPairResult
    data object WrongCode : CocoPairResult
    data object Unreachable : CocoPairResult
    data object Failed : CocoPairResult
}

/**
 * Exchanges a 6-digit pairing code for the server token:
 * POST http://host:port/pair {"code":"123456"} answers
 * {"ok":true,"token":...,"host":...,"port":...}, or a generic 401 for a
 * wrong or expired code. Blocking; call on an IO dispatcher.
 */
private fun pairWithCoco(host: String, port: Int, code: String): CocoPairResult {
    val cleanHost = host.trim()
        .removePrefix("http://")
        .removePrefix("https://")
        .substringBefore('/')
        .trim()
    if (cleanHost.isEmpty()) return CocoPairResult.Unreachable
    // Security fix (2026-12-15): pairing is plain HTTP and returns the
    // bearer token, so only tailnet/private hosts may be paired with.
    if (!isPrivateCocoHost(cleanHost)) return CocoPairResult.Unreachable
    val connection = try {
        (URL("http", cleanHost, port, "/pair").openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            instanceFollowRedirects = false
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
        }
    } catch (_: IOException) {
        return CocoPairResult.Unreachable
    }
    try {
        val body = JSONObject().put("code", code).toString().toByteArray(Charsets.UTF_8)
        connection.setFixedLengthStreamingMode(body.size)
        connection.outputStream.use { it.write(body) }
        return when (connection.responseCode) {
            HttpURLConnection.HTTP_OK -> {
                val text = connection.inputStream.use { input ->
                    String(input.readBytes(), Charsets.UTF_8)
                }
                val json = JSONObject(text)
                val token = json.optString("token")
                if (!json.optBoolean("ok", true) || token.isBlank()) {
                    CocoPairResult.Failed
                } else {
                    val answerPort = json.optInt("port", port)
                    CocoPairResult.Success(
                        host = json.optString("host").ifBlank { cleanHost },
                        port = if (answerPort in 1..65535) answerPort else port,
                        token = token,
                    )
                }
            }
            HttpURLConnection.HTTP_UNAUTHORIZED -> CocoPairResult.WrongCode
            else -> CocoPairResult.Failed
        }
    } catch (_: JSONException) {
        return CocoPairResult.Failed
    } catch (_: IOException) {
        return CocoPairResult.Unreachable
    } finally {
        connection.disconnect()
    }
}
