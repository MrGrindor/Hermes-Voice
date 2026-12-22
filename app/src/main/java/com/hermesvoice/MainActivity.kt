package com.hermesvoice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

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

class MainActivity : ComponentActivity() {
    private val viewModel: VoiceViewModel by viewModels()
    private val launchedFromAssistState = mutableStateOf(false)
    private val assistTriggerSeq = mutableIntStateOf(0)
    private val prefillPromptState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.settingsStore.clearLegacyAuthKeys()
        Reminders.rescheduleAll(applicationContext)
        if (savedInstanceState == null) {
            updateAssistState(intent)
        } else {
            val hasPrefill = !intent?.getStringExtra(EXTRA_PROMPT).isNullOrBlank()
            launchedFromAssistState.value = intent?.action == Intent.ACTION_ASSIST && !hasPrefill
        }

        setContent {
            HermesTheme {
                val state by viewModel.uiState.collectAsStateWithLifecycle()
                val launchedFromAssist by launchedFromAssistState
                val triggerSeq by assistTriggerSeq
                val prefillPrompt by prefillPromptState

                var autoDismissCancelled by remember { mutableStateOf(false) }

                val micPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    if (granted) {
                        viewModel.onMicPermissionGranted()
                        viewModel.startListening()
                    } else {
                        viewModel.onMicPermissionDenied()
                    }
                }

                val notifPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { _ -> }

                fun hasMicPermission(): Boolean =
                    ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.RECORD_AUDIO,
                    ) == PackageManager.PERMISSION_GRANTED

                fun requestMicAndListen() {
                    if (hasMicPermission()) {
                        viewModel.onMicPermissionGranted()
                        viewModel.onMicTapped()
                    } else {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }

                // Auto-start listening only for fresh ACTION_ASSIST launches or onNewIntent.
                LaunchedEffect(triggerSeq) {
                    if (triggerSeq == 0) return@LaunchedEffect
                    val settings = viewModel.settingsStore
                    if (launchedFromAssist && settings.isConfigured && settings.autoListen) {
                        if (hasMicPermission()) {
                            viewModel.startListening()
                        } else {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                }

                // Request POST_NOTIFICATIONS once on first launch when not simultaneously
                // requesting RECORD_AUDIO.
                LaunchedEffect(Unit) {
                    val settings = viewModel.settingsStore
                    val willRequestMic = triggerSeq > 0 &&
                        launchedFromAssist &&
                        settings.isConfigured &&
                        settings.autoListen &&
                        !hasMicPermission()
                    if (!willRequestMic &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !settings.askedNotificationPermission
                    ) {
                        settings.askedNotificationPermission = true
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS,
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                // Reset auto-dismiss cancellation whenever a new successful exchange completes.
                LaunchedEffect(state.completedExchangeSeq) {
                    if (state.completedExchangeSeq > 0) {
                        autoDismissCancelled = false
                    }
                }

                // Auto-finish 6s after returning to Idle after a successful ACTION_ASSIST exchange.
                LaunchedEffect(
                    state.completedExchangeSeq,
                    state.phase,
                    launchedFromAssist,
                    autoDismissCancelled,
                ) {
                    if (launchedFromAssist &&
                        state.completedExchangeSeq > 0 &&
                        state.phase == VoicePhase.Idle &&
                        !autoDismissCancelled
                    ) {
                        delay(6_000L)
                        finish()
                    }
                }

                AssistantOverlay(
                    state = state,
                    prefill = prefillPrompt,
                    onPrefillConsumed = {
                        autoDismissCancelled = true
                        prefillPromptState.value = null
                    },
                    onUserInteraction = { autoDismissCancelled = true },
                    onDismiss = {
                        viewModel.cancelActiveWork()
                        finish()
                    },
                    onNewConversation = {
                        autoDismissCancelled = true
                        viewModel.newConversation()
                    },
                    onOpenSettings = {
                        autoDismissCancelled = true
                        startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                    },
                    onOpenAppSettings = {
                        autoDismissCancelled = true
                        val uri = Uri.fromParts("package", packageName, null)
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
                    },
                    onMicClick = {
                        autoDismissCancelled = true
                        requestMicAndListen()
                    },
                    onSendText = { text ->
                        autoDismissCancelled = true
                        viewModel.submitText(text)
                    },
                    onRetry = {
                        autoDismissCancelled = true
                        viewModel.retry()
                    },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        updateAssistState(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshConfiguration()
    }

    override fun onStop() {
        super.onStop()
        if (viewModel.uiState.value.phase == VoicePhase.Listening) {
            viewModel.cancelActiveWork()
        }
    }

    private fun updateAssistState(intent: Intent?) {
        val prompt = intent?.getStringExtra(EXTRA_PROMPT)?.trim()?.takeIf { it.isNotEmpty() }
        val isAssist = intent?.action == Intent.ACTION_ASSIST
        launchedFromAssistState.value = isAssist && prompt == null
        if (prompt != null) {
            prefillPromptState.value = prompt
        } else if (isAssist) {
            assistTriggerSeq.intValue += 1
        }
    }

    companion object {
        /** Optional text prefilled into the prompt input on launch (never auto-submitted). */
        const val EXTRA_PROMPT = "prompt"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssistantOverlay(
    state: UiState,
    prefill: String?,
    onPrefillConsumed: () -> Unit,
    onUserInteraction: () -> Unit,
    onDismiss: () -> Unit,
    onNewConversation: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onMicClick: () -> Unit,
    onSendText: (String) -> Unit,
    onRetry: () -> Unit,
) {
    var inputText by remember { mutableStateOf("") }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    LaunchedEffect(prefill) {
        if (!prefill.isNullOrBlank()) {
            inputText = prefill
            onPrefillConsumed()
        }
    }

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
                // Header: title + status, new conversation, settings, close.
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
                    IconButton(onClick = onNewConversation) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "New conversation",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Settings",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Close",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                if (!state.isConfigured) {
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
                    return@Column
                }

                // Mic level bar while listening.
                if (state.phase == VoicePhase.Listening) {
                    LinearProgressIndicator(
                        progress = { state.micLevel.coerceIn(0.05f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                } else if (state.phase == VoicePhase.Transcribing || state.phase == VoicePhase.Thinking) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp)),
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }

                // Transcript + reply area.
                val displayReply = when {
                    state.replyText.isNotEmpty() -> state.replyText
                    state.partialReply.isNotEmpty() -> state.partialReply
                    else -> ""
                }

                if (state.userText.isNotEmpty() || displayReply.isNotEmpty()) {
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

                // Executed phone action chips.
                if (state.actionResults.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (chip in state.actionResults) {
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

                // Mic permission prompt.
                if (state.needsMicPermission) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.mic_permission_needed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(onClick = onOpenAppSettings) {
                            Text(stringResource(R.string.open_app_settings))
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }

                // Inline error + retry.
                if (state.error != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = state.error,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        if (state.canRetry) {
                            Spacer(modifier = Modifier.width(8.dp))
                            OutlinedButton(onClick = onRetry) {
                                Text(stringResource(R.string.retry))
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                }

                // Bottom row: round mic button + single-line text input with send button.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val isListening = state.phase == VoicePhase.Listening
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
                            imageVector = if (isListening) Icons.Rounded.Stop else Icons.Rounded.Mic,
                            contentDescription = if (isListening) "Stop listening" else "Start listening",
                        )
                    }

                    Spacer(modifier = Modifier.width(12.dp))

                    val submitCurrent = {
                        val trimmed = inputText.trim()
                        if (trimmed.isNotEmpty()) {
                            inputText = ""
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            onSendText(trimmed)
                        }
                    }

                    OutlinedTextField(
                        value = inputText,
                        onValueChange = {
                            onUserInteraction()
                            inputText = it
                        },
                        modifier = Modifier.weight(1f),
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
        }
    }
}
