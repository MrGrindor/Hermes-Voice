package com.hermesvoice

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

private val HermesDarkColors = darkColorScheme(
    primary = Color(0xFF7C9EFF),
    onPrimary = Color(0xFF0A1429),
    secondary = Color(0xFF93B2FF),
    background = Color(0xFF111318),
    surface = Color(0xFF1A1E26),
    surfaceVariant = Color(0xFF242A36),
    onBackground = Color(0xFFECEFF4),
    onSurface = Color(0xFFECEFF4),
    onSurfaceVariant = Color(0xFFA7B0C0),
    error = Color(0xFFFF7B7B),
    onError = Color(0xFF2B0909),
)

@Composable
fun HermesTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = HermesDarkColors,
        content = content,
    )
}

/** What a pending RECORD_AUDIO request does once it is answered. */
private enum class PendingMicAction { Listen, IdentifySong }

class MainActivity : ComponentActivity() {
    private val viewModel: VoiceViewModel by viewModels()
    private val launchedFromAssistState = mutableStateOf(false)
    private val assistTriggerSeq = mutableIntStateOf(0)
    private val wakeTriggerSeq = mutableIntStateOf(0)

    /** Opened by the wake word. Saved, because the nonce that proved it cannot be checked again. */
    private var launchedByWakeWord = false
    private val prefillPromptState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.settingsStore.clearLegacyAuthKeys()
        if (savedInstanceState == null) {
            updateAssistState(intent)
        } else {
            // Recreated (e.g. rotation): remember the assist launch but never re-trigger listening.
            launchedByWakeWord = savedInstanceState.getBoolean(STATE_LAUNCHED_BY_WAKE_WORD)
            launchedFromAssistState.value =
                (intent.isAssistAction() || launchedByWakeWord) && intent.prefillPrompt() == null
        }

        setContent {
            HermesTheme {
                AssistantScreen()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        updateAssistState(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_LAUNCHED_BY_WAKE_WORD, launchedByWakeWord)
    }

    override fun onStart() {
        super.onStart()
        viewModel.onCardShown()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshConfiguration()
    }

    override fun onStop() {
        super.onStop()
        viewModel.onCardHidden()
    }

    @Composable
    private fun AssistantScreen() {
        val state by viewModel.uiState.collectAsStateWithLifecycle()
        val launchedFromAssist by launchedFromAssistState
        val triggerSeq by assistTriggerSeq
        val wakeSeq by wakeTriggerSeq
        val prefillPrompt by prefillPromptState

        // Any user interaction cancels the post-reply auto-dismiss of an assist launch.
        var autoDismissCancelled by remember { mutableStateOf(false) }
        // A draft must not be thrown away by it either, nor by the reset after a later exchange.
        var typing by remember { mutableStateOf(false) }
        fun userAction(action: () -> Unit): () -> Unit = {
            autoDismissCancelled = true
            action()
        }

        // What the RECORD_AUDIO request is for, so the song button does not start a voice turn.
        var pendingMicAction by remember { mutableStateOf<PendingMicAction?>(null) }

        val micPermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { granted ->
            val action = pendingMicAction
            pendingMicAction = null
            if (granted) {
                viewModel.onMicPermissionGranted()
                when (action) {
                    PendingMicAction.IdentifySong -> viewModel.identifySongNow()
                    else -> viewModel.startListening()
                }
            } else {
                viewModel.onMicPermissionDenied()
            }
        }

        fun hasMicPermission(): Boolean = hasPermission(Manifest.permission.RECORD_AUDIO)

        fun shouldAutoListen(): Boolean {
            val settings = viewModel.settingsStore
            return launchedFromAssist && settings.isConfigured && settings.autoListen
        }

        fun listenOrAskPermission() {
            if (hasMicPermission()) {
                viewModel.startListening()
            } else {
                pendingMicAction = PendingMicAction.Listen
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        // Auto-start listening only for fresh ACTION_ASSIST launches or onNewIntent, and only
        // when the user enabled "Listen automatically". A prefilled prompt never gets here.
        LaunchedEffect(triggerSeq) {
            if (triggerSeq == 0) return@LaunchedEffect
            if (shouldAutoListen()) listenOrAskPermission()
        }

        // The user said the wake word (proved by the nonce), so this does not depend on that setting.
        LaunchedEffect(wakeSeq) {
            if (wakeSeq > 0) listenOrAskPermission()
        }

        // Don't stack the notification dialog on top of the RECORD_AUDIO request above.
        RequestNotificationPermissionOnce(
            settingsStore = viewModel.settingsStore,
            skip = { (wakeSeq > 0 || triggerSeq > 0 && shouldAutoListen()) && !hasMicPermission() },
        )

        // Reset auto-dismiss cancellation whenever a new successful exchange completes.
        LaunchedEffect(state.completedExchangeSeq) {
            if (state.completedExchangeSeq > 0) {
                autoDismissCancelled = false
            }
        }

        // Auto-finish 6s after returning to Idle after a successful exchange since the ACTION_ASSIST
        // launch (an exchange from before it must not close the window the user just opened).
        LaunchedEffect(
            state.completedExchangeSeq,
            state.assistLaunchSeq,
            state.phase,
            launchedFromAssist,
            autoDismissCancelled,
            typing,
        ) {
            if (launchedFromAssist &&
                state.hasExchangeSinceAssistLaunch &&
                state.phase == VoicePhase.Idle &&
                !autoDismissCancelled &&
                !typing
            ) {
                delay(AUTO_DISMISS_DELAY_MS)
                finish()
            }
        }

        AssistantOverlay(
            state = state,
            micLevel = viewModel.micLevel,
            prefill = prefillPrompt,
            onPrefillConsumed = userAction { prefillPromptState.value = null },
            onUserInteraction = { autoDismissCancelled = true },
            onTypingChanged = { typing = it },
            onDismiss = {
                viewModel.cancelActiveWork()
                finish()
            },
            onNewConversation = userAction { viewModel.newConversation() },
            onOpenSettings = userAction {
                startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
            },
            onOpenAppSettings = userAction { startActivity(appDetailsSettingsIntent()) },
            onMicClick = userAction {
                if (hasMicPermission()) {
                    viewModel.onMicPermissionGranted()
                    viewModel.onMicTapped()
                } else {
                    pendingMicAction = PendingMicAction.Listen
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            onSongClick = userAction {
                if (hasMicPermission()) {
                    viewModel.onMicPermissionGranted()
                    viewModel.identifySongNow()
                } else {
                    pendingMicAction = PendingMicAction.IdentifySong
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
            onSendText = { text ->
                autoDismissCancelled = true
                viewModel.submitText(text)
            },
            onRetry = userAction { viewModel.retry() },
        )
    }

    /**
     * A non-blank [EXTRA_PROMPT] only prefills the text field (the user must tap Send) and
     * suppresses assist auto-listen; a plain ACTION_ASSIST bumps the auto-listen trigger.
     *
     * [ACTION_WAKE] is an assist launch that always listens, but only with the unused nonce of
     * [WakeDispatch]: this activity is exported, and without it any app could turn the microphone
     * on. Otherwise it is a plain launch.
     */
    private fun updateAssistState(intent: Intent?) {
        val prompt = intent.prefillPrompt()
        val isAssist = intent.isAssistAction()
        launchedByWakeWord = prompt == null && intent?.action == ACTION_WAKE &&
            WakeDispatch.consume(intent.getLongExtra(EXTRA_WAKE_NONCE, 0L))
        launchedFromAssistState.value = (isAssist || launchedByWakeWord) && prompt == null
        if (launchedFromAssistState.value) viewModel.onAssistLaunch()
        if (prompt != null) {
            prefillPromptState.value = prompt
        } else if (launchedByWakeWord) {
            wakeTriggerSeq.intValue += 1
        } else if (isAssist) {
            assistTriggerSeq.intValue += 1
        }
    }

    private fun Intent?.isAssistAction(): Boolean = this?.action == Intent.ACTION_ASSIST

    private fun Intent?.prefillPrompt(): String? =
        this?.getStringExtra(EXTRA_PROMPT)?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        /** Optional text prefilled into the prompt input on launch (never auto-submitted). */
        const val EXTRA_PROMPT = "prompt"

        /** Sent by [WakeWordService] only; see [updateAssistState]. */
        const val ACTION_WAKE = "com.hermesvoice.action.WAKE"
        const val EXTRA_WAKE_NONCE = "wake_nonce"

        private const val STATE_LAUNCHED_BY_WAKE_WORD = "launched_by_wake_word"
        private const val AUTO_DISMISS_DELAY_MS = 6_000L
    }
}

@Composable
private fun AssistantOverlay(
    state: UiState,
    micLevel: StateFlow<Float>,
    prefill: String?,
    onPrefillConsumed: () -> Unit,
    onUserInteraction: () -> Unit,
    onTypingChanged: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onNewConversation: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onMicClick: () -> Unit,
    onSongClick: () -> Unit,
    onSendText: (String) -> Unit,
    onRetry: () -> Unit,
) {
    var inputText by remember { mutableStateOf("") }
    var inputFocused by remember { mutableStateOf(false) }

    // The text field has the focus or holds an unsent draft.
    val typing = inputFocused || inputText.isNotEmpty()
    LaunchedEffect(typing) { onTypingChanged(typing) }

    LaunchedEffect(prefill) {
        if (!prefill.isNullOrBlank()) {
            inputText = prefill
            onPrefillConsumed()
        }
    }

    // Scrim: tapping outside the sheet dismisses only when nothing is in progress.
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.55f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {
                    if (state.phase == VoicePhase.Idle || state.phase == VoicePhase.Error) {
                        onDismiss()
                    }
                },
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            if (event.changes.any { it.pressed }) {
                                onUserInteraction()
                            }
                        }
                    }
                }
                // Swallow taps on the sheet so they don't reach the dismissing scrim.
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            ) {
                OverlayHeader(
                    state = state,
                    onNewConversation = onNewConversation,
                    onOpenSettings = onOpenSettings,
                    onDismiss = onDismiss,
                )
                Spacer(modifier = Modifier.height(12.dp))

                if (!state.isConfigured) {
                    NotConfiguredContent(onOpenSettings)
                    return@Column
                }

                PhaseProgress(state.phase, micLevel)
                Conversation(state)
                ActionChips(state.actionResults)
                if (state.needsMicPermission) {
                    InlineMessage(
                        text = stringResource(R.string.mic_permission_needed),
                        actionLabel = stringResource(R.string.open_app_settings),
                        onAction = onOpenAppSettings,
                    )
                }
                if (state.error != null) {
                    InlineMessage(
                        text = state.error,
                        actionLabel = if (state.canRetry) stringResource(R.string.retry) else null,
                        onAction = onRetry,
                    )
                }
                InputRow(
                    isListening = state.phase == VoicePhase.Listening ||
                        state.phase == VoicePhase.SongListening,
                    isSongListening = state.phase == VoicePhase.SongListening,
                    songBusy = state.phase == VoicePhase.SongListening ||
                        state.phase == VoicePhase.Identifying,
                    inputText = inputText,
                    onInputChange = {
                        onUserInteraction()
                        inputText = it
                    },
                    onFocusChange = { inputFocused = it },
                    onMicClick = onMicClick,
                    onSongClick = onSongClick,
                    onSend = { text ->
                        inputText = ""
                        onSendText(text)
                    },
                )
            }
        }
    }
}

/** Title + status line, new conversation, settings and close buttons. */
@Composable
private fun OverlayHeader(
    state: UiState,
    onNewConversation: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = state.statusText,
                style = MaterialTheme.typography.bodySmall,
                color = if (state.phase == VoicePhase.Error) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        HeaderIconButton(Icons.Rounded.Refresh, "New conversation", onNewConversation)
        HeaderIconButton(Icons.Rounded.Settings, "Settings", onOpenSettings)
        HeaderIconButton(Icons.Rounded.Close, "Close", onDismiss)
    }
}

@Composable
private fun HeaderIconButton(icon: ImageVector, contentDescription: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun NotConfiguredContent(onOpenSettings: () -> Unit) {
    Text(
        text = stringResource(R.string.not_configured_message),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(modifier = Modifier.height(16.dp))
    Button(
        onClick = onOpenSettings,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(text = stringResource(R.string.open_settings))
    }
}

/** Mic level bar while listening (voice or song); indeterminate bar while transcribing, thinking or identifying. */
@Composable
private fun PhaseProgress(phase: VoicePhase, micLevel: StateFlow<Float>) {
    when (phase) {
        VoicePhase.Listening, VoicePhase.SongListening -> {
            // Read only inside the progress lambda: a new level redraws the bar, nothing else.
            val level by micLevel.collectAsStateWithLifecycle()
            LinearProgressIndicator(
                progress = { level.coerceIn(0.05f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
            )
            Spacer(modifier = Modifier.height(12.dp))
        }
        VoicePhase.Transcribing, VoicePhase.Thinking, VoicePhase.Identifying -> {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp)),
            )
            Spacer(modifier = Modifier.height(12.dp))
        }
        else -> Unit
    }
}

/** The user's words and the (final or streaming) reply. */
@Composable
private fun Conversation(state: UiState) {
    val displayReply = state.replyText.ifEmpty { state.partialReply }
    if (state.userText.isEmpty() && displayReply.isEmpty()) return

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 260.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        if (state.userText.isNotEmpty()) {
            Text(
                text = "“${state.userText}”",
                style = MaterialTheme.typography.bodyMedium,
                fontStyle = FontStyle.Italic,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
        if (displayReply.isNotEmpty()) {
            Text(
                text = displayReply,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
    Spacer(modifier = Modifier.height(12.dp))
}

/** Results of executed phone actions. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActionChips(results: List<String>) {
    if (results.isEmpty()) return
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (chip in results) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Text(
                    text = chip,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
    Spacer(modifier = Modifier.height(12.dp))
}

/** Error-coloured message with an optional trailing action button. */
@Composable
private fun InlineMessage(text: String, actionLabel: String?, onAction: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        if (actionLabel != null) {
            Spacer(modifier = Modifier.width(8.dp))
            OutlinedButton(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
    Spacer(modifier = Modifier.height(12.dp))
}

/** Round mic button, song-identify button + single-line text input with a send button. */
@Composable
private fun InputRow(
    isListening: Boolean,
    isSongListening: Boolean,
    songBusy: Boolean,
    inputText: String,
    onInputChange: (String) -> Unit,
    onFocusChange: (Boolean) -> Unit,
    onMicClick: () -> Unit,
    onSongClick: () -> Unit,
    onSend: (String) -> Unit,
) {
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val submitCurrent = {
        val trimmed = inputText.trim()
        if (trimmed.isNotEmpty()) {
            focusManager.clearFocus()
            keyboardController?.hide()
            onSend(trimmed)
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledIconButton(
            onClick = onMicClick,
            modifier = Modifier.size(52.dp),
            shape = CircleShape,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = if (isListening) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                },
                contentColor = if (isListening) {
                    MaterialTheme.colorScheme.onError
                } else {
                    MaterialTheme.colorScheme.onPrimary
                },
            ),
        ) {
            Icon(
                painter = painterResource(if (isListening) R.drawable.ic_car_stop else R.drawable.ic_car_mic),
                contentDescription = when {
                    isSongListening -> "Stop"
                    isListening -> "Stop listening"
                    else -> "Start listening"
                },
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        IconButton(
            onClick = onSongClick,
            enabled = !songBusy,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_song_id),
                contentDescription = "Identify song",
            )
        }

        Spacer(modifier = Modifier.width(12.dp))

        OutlinedTextField(
            value = inputText,
            onValueChange = onInputChange,
            modifier = Modifier
                .weight(1f)
                .onFocusChanged { onFocusChange(it.isFocused) },
            singleLine = true,
            placeholder = { Text(stringResource(R.string.type_instead)) },
            shape = RoundedCornerShape(24.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submitCurrent() }),
            trailingIcon = {
                IconButton(
                    onClick = submitCurrent,
                    enabled = inputText.isNotBlank(),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = "Send",
                    )
                }
            },
        )
    }
}
