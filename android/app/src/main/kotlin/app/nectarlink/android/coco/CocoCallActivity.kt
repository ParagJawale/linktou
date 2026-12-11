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

@Composable
private fun Avatar() {
    Box(
        modifier = Modifier
            .size(120.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "C",
            style = MaterialTheme.typography.displayLarge,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}

@Composable
private fun RingingScreen(ring: CocoVoiceProtocol.Ring, onAnswer: () -> Unit, onDecline: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Avatar()
        Spacer(Modifier.height(24.dp))
        Text(text = stringResource(R.string.coco_call_title), style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text(
            text = ring.text.ifEmpty { stringResource(R.string.coco_call_text) },
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(48.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            Button(onClick = onAnswer, modifier = Modifier.size(96.dp), shape = CircleShape) {
                Text(stringResource(R.string.coco_answer))
            }
            FilledTonalButton(onClick = onDecline, modifier = Modifier.size(96.dp), shape = CircleShape) {
                Text(stringResource(R.string.coco_decline))
            }
        }
    }
}

@Composable
private fun AnsweringScreen() {
    Column(
        modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Avatar()
        Spacer(Modifier.height(24.dp))
        Text(text = stringResource(R.string.coco_call_title), style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(16.dp))
        Text(text = stringResource(R.string.coco_connecting), style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun InCallScreen(
    state: CocoCallUiState.InCall,
    micGranted: Boolean,
    onAllowMic: () -> Unit,
    onEnd: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Avatar()
        Spacer(Modifier.height(24.dp))
        Text(text = stringResource(R.string.coco_call_title), style = MaterialTheme.typography.headlineMedium)
        Text(
            text = "%02d:%02d".format(state.seconds / 60, state.seconds % 60),
            style = MaterialTheme.typography.bodyLarge,
        )
        Spacer(Modifier.height(16.dp))
        if (state.speakingText.isNotEmpty()) {
            Text(
                text = state.speakingText,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(12.dp))
        }
        if (state.transcript.isNotEmpty()) {
            Text(
                text = "You: ${state.transcript}",
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(12.dp))
        }
        Text(
            text = when {
                state.routeError.isNotEmpty() -> state.routeError
                state.statusText.isNotEmpty() -> state.statusText
                state.listening -> stringResource(R.string.coco_listening)
                else -> ""
            },
            style = if (state.listenReady) {
                MaterialTheme.typography.titleMedium
            } else {
                MaterialTheme.typography.bodyMedium
            },
            color = when {
                state.routeError.isNotEmpty() -> MaterialTheme.colorScheme.error
                state.listenReady -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            textAlign = TextAlign.Center,
        )
        if (state.listening) {
            Spacer(Modifier.height(12.dp))
            // Mic level from onRmsChanged: segments fill as the
            // microphone hears Pollar, so he can see it is live
            // before speaking. Grey while Preparing, primary once
            // the recognizer is actually ready.
            Row(
                horizontalArrangement = Arrangement.spacedBy(3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Mic",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val filled = (state.micLevel * 12).toInt().coerceIn(0, 12)
                repeat(12) { index ->
                    Box(
                        modifier = Modifier
                            .size(width = 14.dp, height = 8.dp)
                            .clip(CircleShape)
                            .background(
                                if (index < filled) {
                                    if (state.listenReady) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = if (state.listenReady) {
                    "Speak now"
                } else {
                    "Wait for Listening before speaking"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (!micGranted && state.statusText.contains("Microphone permission")) {
            Spacer(Modifier.height(16.dp))
            Button(onClick = onAllowMic) {
                Text("Allow microphone")
            }
        }
        Spacer(Modifier.height(32.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            FilledTonalButton(onClick = { CocoCallService.setMuted(!state.muted) }) {
                Text(stringResource(if (state.muted) R.string.coco_unmute else R.string.coco_mute))
            }
            FilledTonalButton(onClick = { CocoCallService.setSpeaker(!state.speaker) }) {
                Text(stringResource(if (state.speaker) R.string.coco_earpiece else R.string.coco_speaker))
            }
        }
        Spacer(Modifier.height(16.dp))
        FilledTonalButton(
            onClick = { CocoCallService.talkNow() },
            enabled = !state.listening && !state.muted,
        ) {
            Text(stringResource(R.string.coco_talk_now))
        }
        Spacer(Modifier.height(16.dp))
        Button(onClick = onEnd) {
            Text(stringResource(R.string.coco_end))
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
private const val DEFAULT_COCO_HOST = "100.64.242.105"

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
