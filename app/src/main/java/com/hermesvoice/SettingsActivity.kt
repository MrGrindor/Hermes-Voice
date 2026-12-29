package com.hermesvoice

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class SettingsActivity : ComponentActivity() {
    /** Bumped on every resume so the screen re-reads state changed elsewhere (sign-in). */
    private val resumeSeq = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settingsStore = SettingsStore(applicationContext)
        settingsStore.clearLegacyAuthKeys()
        val hermesClient = HermesClient(settingsStore)

        setContent {
            HermesTheme {
                RequestNotificationPermissionOnce(settingsStore)

                SettingsScreen(
                    appContext = applicationContext,
                    settingsStore = settingsStore,
                    hermesClient = hermesClient,
                    resumeSeq = resumeSeq.intValue,
                    canOpenBrowser = { url ->
                        Intent(Intent.ACTION_VIEW, Uri.parse(url)).resolveActivity(packageManager) != null
                    },
                    onOpenBrowser = { url ->
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    },
                    onClose = { finish() },
                    onOpenAppPermissions = { startActivity(appDetailsSettingsIntent()) },
                    onOpenOverlaySettings = {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")),
                        )
                    },
                    onOpenAccessibilitySettings = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeSeq.intValue += 1
    }
}

private val ConnectedGreen = Color(0xFF7BE09C)
private val WarningAmber = Color(0xFFFFB74D)

private const val NO_BROWSER_MESSAGE = "No browser app found to open sign-in"

/** Shown when the system Accessibility settings cannot be opened from here. */
private const val ACCESSIBILITY_SETTINGS_HINT = "Open Settings → Accessibility → Hermes Voice screen access"

private enum class StatusKind { Success, Neutral, Error }

private data class StatusMessage(val text: String, val kind: StatusKind)

internal fun formatConnectedLabel(label: String): String {
    val trimmed = label.trim()
    return if (trimmed.isNotBlank() && trimmed != HermesClient.DEFAULT_CONNECTION_LABEL) {
        "Connected as $trimmed"
    } else {
        HermesClient.DEFAULT_CONNECTION_LABEL
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    appContext: Context,
    settingsStore: SettingsStore,
    hermesClient: HermesClient,
    resumeSeq: Int,
    canOpenBrowser: (String) -> Boolean,
    onOpenBrowser: (String) -> Unit,
    onClose: () -> Unit,
    onOpenAppPermissions: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val authState by NativeAuthFlow.state.collectAsStateWithLifecycle()

    var baseUrlInput by remember { mutableStateOf(settingsStore.baseUrl) }
    var speakReplies by remember { mutableStateOf(settingsStore.speakReplies) }
    var autoListen by remember { mutableStateOf(settingsStore.autoListen) }
    var continuousConversation by remember { mutableStateOf(settingsStore.continuousConversation) }
    var interruptByTalking by remember { mutableStateOf(settingsStore.interruptByTalking) }
    var screenContext by remember { mutableStateOf(settingsStore.screenContext) }

    var isConnected by remember { mutableStateOf(settingsStore.hasAuth) }
    var accountLabel by remember { mutableStateOf(settingsStore.accountLabel) }

    var agentProfile by remember { mutableStateOf(settingsStore.agentProfile) }
    /** The server's agents; null until they were loaded. */
    var agents by remember { mutableStateOf<List<AgentProfile>?>(null) }
    var agentsLoading by remember { mutableStateOf(false) }
    /** Why there is no (current) list: the load failed, or there is no sign-in. */
    var agentsMessage by remember { mutableStateOf<String?>(null) }
    /** Bumped to load the agents (again). */
    var agentsRequest by remember { mutableIntStateOf(0) }
    var choosingAgent by remember { mutableStateOf(false) }

    var testing by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<StatusMessage?>(null) }

    val connecting = authState is AuthFlowState.Waiting || authState is AuthFlowState.Exchanging
    val busy = connecting || testing

    // The switch only ever shows what the service reports, never what was asked of it.
    val carMicOn by CarMicService.activeState.collectAsStateWithLifecycle()

    // On screen the wake word is on when the user wants it and the service reports that it runs.
    val wakeWordActive by WakeWordService.activeState.collectAsStateWithLifecycle()
    var wakeWordWanted by remember { mutableStateOf(settingsStore.wakeWordEnabled) }
    val wakeWordOn = wakeWordWanted && wakeWordActive
    val wakeWordStore = remember { WakeWordStore(appContext) }
    var wakeWordTrained by remember { mutableStateOf(wakeWordStore.hasTemplates()) }
    var training by remember { mutableStateOf<WakeWordTraining?>(null) }
    /** What the user tapped before the microphone permission was asked for. */
    var afterWakePermission by remember { mutableStateOf<(() -> Unit)?>(null) }

    // The screen access row shows what the accessibility service reports, so it updates when the
    // user returns from the system Accessibility settings.
    val screenAccessActive by HermesScreenService.activeState.collectAsStateWithLifecycle()

    var canDrawOverlays by remember { mutableStateOf(Settings.canDrawOverlays(appContext)) }

    /** Applies a server change that signs out; set while the user is asked to confirm it. */
    var pendingServerChange by remember { mutableStateOf<(() -> Unit)?>(null) }

    fun showStatus(text: String, kind: StatusKind) {
        status = StatusMessage(text, kind)
    }

    fun syncConnectionState() {
        isConnected = settingsStore.hasAuth
        accountLabel = settingsStore.accountLabel
        agentProfile = settingsStore.agentProfile
    }

    // The microphone foreground service may only be started from here (app in the foreground).
    fun startCarMic() {
        if (!CarMicService.start(appContext)) {
            showStatus("Could not turn on Car mic", StatusKind.Error)
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startCarMic()
    }

    fun setWakeWordWanted(want: Boolean) {
        settingsStore.wakeWordEnabled = want
        wakeWordWanted = want
    }

    // Like the Car mic service, this one may only be started from here.
    fun startWakeWord() {
        val started = WakeWordService.start(appContext)
        setWakeWordWanted(started)
        if (!started) showStatus("Could not turn on Wake word", StatusKind.Error)
    }

    val wakePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val action = afterWakePermission
        afterWakePermission = null
        if (granted) action?.invoke()
    }

    fun withMicPermission(action: () -> Unit) {
        if (appContext.hasPermission(Manifest.permission.RECORD_AUDIO)) {
            action()
        } else {
            afterWakePermission = action
            wakePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun onWakeWordToggled(want: Boolean) {
        if (!want) {
            setWakeWordWanted(false)
            WakeWordService.stop(appContext)
            return
        }
        withMicPermission {
            wakeWordTrained = wakeWordStore.hasTemplates()
            if (wakeWordTrained) startWakeWord() else training = WakeWordTraining.TurnOnAfterwards
        }
    }

    /** Writes the switch at once, like the others; turning it off also drops the snapshot. */
    fun onScreenContextToggled(want: Boolean) {
        screenContext = want
        settingsStore.screenContext = want
        if (!want) ScreenContext.clear()
    }

    fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        if (intent.resolveActivity(appContext.packageManager) == null) {
            showStatus(ACCESSIBILITY_SETTINGS_HINT, StatusKind.Error)
            return
        }
        try {
            onOpenAccessibilitySettings()
        } catch (_: ActivityNotFoundException) {
            showStatus(ACCESSIBILITY_SETTINGS_HINT, StatusKind.Error)
        }
    }

    fun onWakeWordTrained() {
        val turnOn = training == WakeWordTraining.TurnOnAfterwards || wakeWordOn
        training = null
        wakeWordTrained = true
        showStatus("Wake word ready", StatusKind.Success)
        if (turnOn) startWakeWord()
    }

    LaunchedEffect(resumeSeq) {
        syncConnectionState()
        canDrawOverlays = Settings.canDrawOverlays(appContext)
    }

    // A newer load cancels the one before it, which then leaves the state alone.
    val connectedKey = isConnected
    LaunchedEffect(connectedKey, resumeSeq, agentsRequest) {
        // The sign-in may have changed elsewhere since the composition that started this effect.
        syncConnectionState()
        // Then the changed key starts it again, so loading here as well would only be cut off.
        if (isConnected != connectedKey) return@LaunchedEffect
        if (!isConnected) {
            agents = null
            agentsLoading = false
            agentsMessage = "Connect to the server to see its agents"
            return@LaunchedEffect
        }
        agentsLoading = true
        agentsMessage = null
        try {
            agents = hermesClient.listProfiles()
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            agentsMessage = e.message ?: "Could not load the agents"
            // The server may have ended the sign-in.
            syncConnectionState()
        }
        agentsLoading = false
    }

    LaunchedEffect(authState) {
        when (val state = authState) {
            AuthFlowState.Idle -> Log.i(LOG_TAG, "Settings: auth state -> Idle")
            is AuthFlowState.Waiting -> Log.i(LOG_TAG, "Settings: auth state -> Waiting")
            AuthFlowState.Exchanging -> Log.i(LOG_TAG, "Settings: auth state -> Exchanging")
            is AuthFlowState.Succeeded -> {
                Log.i(LOG_TAG, "Settings: auth state -> Succeeded")
                syncConnectionState()
                showStatus(formatConnectedLabel(state.label), StatusKind.Success)
                NativeAuthFlow.reset()
            }
            is AuthFlowState.Failed -> {
                Log.i(LOG_TAG, "Settings: auth state -> Failed")
                syncConnectionState()
                showStatus(state.message, StatusKind.Error)
                NativeAuthFlow.reset()
            }
        }
    }

    /**
     * Saves the form, then calls [onSaved]. Changing the base URL signs out (tokens belong to the
     * old server), so that is confirmed first; nothing happens when the user cancels, or when the
     * URL is rejected by the URL policy (the status shows why).
     */
    fun persistSettings(requireValidUrl: Boolean, onSaved: () -> Unit) {
        val rawUrl = baseUrlInput.trim()
        val normalized = if (rawUrl.isEmpty() && !requireValidUrl) {
            ""
        } else {
            try {
                ServerUrl.requireSecureUrl(rawUrl)
            } catch (e: IllegalArgumentException) {
                showStatus(e.message ?: "Invalid server URL", StatusKind.Error)
                return
            }
        }

        fun apply() {
            settingsStore.changeServer(normalized)
            settingsStore.speakReplies = speakReplies
            settingsStore.autoListen = autoListen
            settingsStore.continuousConversation = continuousConversation
            settingsStore.interruptByTalking = interruptByTalking
            settingsStore.screenContext = screenContext
            baseUrlInput = normalized
            syncConnectionState()
            onSaved()
        }

        if (settingsStore.changingServerSignsOut(normalized)) {
            pendingServerChange = ::apply
        } else {
            apply()
        }
    }

    fun startSignIn() {
        status = null
        // Checked before anything starts: without a browser there is no sign-in to wait for.
        if (!canOpenBrowser(settingsStore.baseUrl)) {
            showStatus(NO_BROWSER_MESSAGE, StatusKind.Error)
            return
        }
        val authorizeUrl = try {
            NativeAuthFlow.begin(appContext, settingsStore.baseUrl)
        } catch (e: Exception) {
            showStatus(e.message ?: "Sign-in failed", StatusKind.Error)
            return
        }
        try {
            onOpenBrowser(authorizeUrl)
        } catch (_: ActivityNotFoundException) {
            NativeAuthFlow.cancel(appContext)
            showStatus(NO_BROWSER_MESSAGE, StatusKind.Error)
        } catch (e: SecurityException) {
            Log.w(LOG_TAG, "Settings: browser refused to open: ${e.javaClass.simpleName}")
            NativeAuthFlow.cancel(appContext)
            showStatus("Could not open the browser for sign-in", StatusKind.Error)
        }
    }

    fun connect() {
        Log.i(LOG_TAG, "Settings: Connect tapped")
        persistSettings(requireValidUrl = true, onSaved = ::startSignIn)
    }

    fun disconnect() {
        NativeAuthFlow.cancel(appContext)
        settingsStore.clearAuth()
        syncConnectionState()
        showStatus("Not connected", StatusKind.Neutral)
    }

    fun cancelSignIn() {
        Log.i(LOG_TAG, "Settings: Cancel sign-in tapped")
        NativeAuthFlow.cancel(appContext)
        showStatus("Sign-in cancelled", StatusKind.Neutral)
    }

    fun runConnectionTest() {
        if (!settingsStore.hasAuth) return
        testing = true
        showStatus("Testing connection…", StatusKind.Neutral)
        scope.launch {
            try {
                hermesClient.testConnection()
                syncConnectionState()
                showStatus(formatConnectedLabel(accountLabel), StatusKind.Success)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                syncConnectionState()
                showStatus(e.message ?: "Connection failed", StatusKind.Error)
            } finally {
                testing = false
            }
        }
    }

    fun testConnection() {
        persistSettings(requireValidUrl = true, onSaved = ::runConnectionTest)
    }

    fun openAgentPicker() {
        choosingAgent = true
        if (agents == null && !agentsLoading) agentsRequest++
    }

    fun chooseAgent(option: AgentOption) {
        choosingAgent = false
        val changed = option.value != settingsStore.agentProfile
        settingsStore.agentProfile = option.value
        agentProfile = settingsStore.agentProfile
        if (changed) {
            showStatus(
                "Agent set to ${option.label} — next message starts a new conversation",
                StatusKind.Neutral,
            )
        }
    }

    fun onCarMicToggled(want: Boolean) {
        when {
            !want -> CarMicService.stop(appContext)
            !appContext.hasPermission(Manifest.permission.RECORD_AUDIO) ->
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            else -> startCarMic()
        }
    }

    fun allowOverlays() {
        try {
            onOpenOverlaySettings()
        } catch (_: ActivityNotFoundException) {
            showStatus("Could not open the \"Display over other apps\" settings", StatusKind.Error)
        }
    }

    pendingServerChange?.let { change ->
        ServerChangeDialog(
            onConfirm = {
                pendingServerChange = null
                change()
            },
            onCancel = { pendingServerChange = null },
        )
    }

    if (choosingAgent) {
        AgentPickerDialog(
            options = agentOptions(agentProfile, agents.orEmpty()),
            selected = agentProfile,
            loading = agentsLoading,
            message = agentsMessage,
            canRetry = isConnected,
            onSelect = ::chooseAgent,
            onRetry = { agentsRequest++ },
            onDismiss = { choosingAgent = false },
        )
    }

    if (training != null) {
        WakeWordTrainingDialog(
            store = wakeWordStore,
            onTrained = ::onWakeWordTrained,
            onClose = { training = null },
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                    navigationIconContentColor = MaterialTheme.colorScheme.onBackground,
                ),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            BaseUrlField(
                value = baseUrlInput,
                onValueChange = { baseUrlInput = it },
                enabled = !busy,
            )

            ConnectionSection(
                isConnected = isConnected,
                accountLabel = accountLabel,
                connecting = connecting,
                waitingForBrowser = authState is AuthFlowState.Waiting,
                testing = testing,
                busy = busy,
                onConnect = ::connect,
                onDisconnect = ::disconnect,
                onCancelSignIn = ::cancelSignIn,
                onTestConnection = ::testConnection,
            )

            SignInStatus(authState = authState, status = status)

            AgentSection(
                label = agentLabel(agentProfile, agents.orEmpty()),
                onClick = ::openAgentPicker,
            )

            SwitchRow(
                title = "Speak replies",
                subtitle = "Read Hermes replies aloud with TTS",
                checked = speakReplies,
                onCheckedChange = {
                    speakReplies = it
                    settingsStore.speakReplies = it
                },
            )
            SwitchRow(
                title = "Listen automatically",
                subtitle = "Start recording when opened via the assistant gesture",
                checked = autoListen,
                onCheckedChange = {
                    autoListen = it
                    settingsStore.autoListen = it
                },
            )
            SwitchRow(
                title = "Conversation mode",
                subtitle = "Keep listening after each spoken reply — say “stop” or tap Stop to end",
                checked = continuousConversation,
                onCheckedChange = {
                    continuousConversation = it
                    settingsStore.continuousConversation = it
                },
            )
            SwitchRow(
                title = "Interrupt by talking",
                subtitle = "Keep the microphone open while a reply is read aloud, so you can talk over it. Turn off if Hermes hears its own voice",
                checked = interruptByTalking,
                onCheckedChange = {
                    interruptByTalking = it
                    settingsStore.interruptByTalking = it
                },
            )
            SwitchRow(
                title = "Screen context",
                subtitle = "Include what's on your screen with each request so Hermes can see what you see — needs screen access",
                checked = screenContext,
                onCheckedChange = ::onScreenContextToggled,
            )
            ScreenAccessRow(
                active = screenAccessActive,
                onClick = ::openAccessibilitySettings,
            )
            SwitchRow(
                title = "Car mic",
                subtitle = "Let the Hermes car screen listen with this phone's microphone. Turn on before driving — a notification stays until you stop it.",
                checked = carMicOn,
                onCheckedChange = ::onCarMicToggled,
            )
            SwitchRow(
                title = "Wake word",
                subtitle = "Say “Hey Hermes” to open Hermes and listen — keeps the microphone on in the background (a notification stays while it is on)",
                checked = wakeWordOn,
                onCheckedChange = ::onWakeWordToggled,
            )
            TrainWakeWordRow(
                trained = wakeWordTrained,
                onClick = { withMicPermission { training = WakeWordTraining.Only } },
            )
            ClockAppSection(canDrawOverlays = canDrawOverlays, onAllow = ::allowOverlays)

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = { persistSettings(requireValidUrl = false, onSaved = onClose) },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Save")
                }

                OutlinedButton(
                    onClick = {
                        settingsStore.clearSession()
                        showStatus("Started a new conversation", StatusKind.Success)
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("New conversation")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Call by contact name needs Contacts permission.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onOpenAppPermissions) {
                    Text("App permissions")
                }
            }
        }
    }
}

@Composable
private fun ServerChangeDialog(onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        text = { Text("Changing the server signs you out. Continue?") },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Change server") }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text("Cancel") }
        },
    )
}

/** Base URL input with live feedback from the URL policy (https, or http only on private LAN). */
@Composable
private fun BaseUrlField(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
) {
    val showPublicHttpError = ServerUrl.isInsecurePublicHttpUrl(value)
    val showPrivateHttpWarning = ServerUrl.isPrivateHttpUrl(value)
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text("Server URL") },
        placeholder = { Text("https://your-machine.tailnet.ts.net") },
        supportingText = {
            when {
                showPublicHttpError -> Text(
                    text = "Plain http:// is only allowed for private LAN addresses — use https:// instead.",
                    color = MaterialTheme.colorScheme.error,
                )
                showPrivateHttpWarning -> Text(
                    text = "Unencrypted http:// — your sign-in token is sent in clear text on your LAN. Prefer https:// (e.g. Tailscale Serve).",
                    color = WarningAmber,
                )
                else -> Text("Use https:// (e.g. Tailscale Serve). Plain http:// is accepted only for private LAN IPs.")
            }
        },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Account line with Disconnect, Connect/Reconnect, Cancel sign-in and Test connection. */
@Composable
private fun ConnectionSection(
    isConnected: Boolean,
    accountLabel: String,
    connecting: Boolean,
    waitingForBrowser: Boolean,
    testing: Boolean,
    busy: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onCancelSignIn: () -> Unit,
    onTestConnection: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (isConnected) {
                Text(
                    text = formatConnectedLabel(accountLabel),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ConnectedGreen,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDisconnect, enabled = !busy) {
                    Text("Disconnect")
                }
            } else {
                Text(
                    text = "Not connected",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Button(
            onClick = onConnect,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (connecting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(if (isConnected) "Reconnect" else "Connect")
        }

        // Cancel stays enabled while busy: it is the way out of a stuck browser sign-in.
        if (waitingForBrowser) {
            EndAlignedRow {
                TextButton(onClick = onCancelSignIn) {
                    Text("Cancel sign-in")
                }
            }
        }

        if (isConnected) {
            EndAlignedRow {
                TextButton(onClick = onTestConnection, enabled = !busy) {
                    if (testing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text("Test connection")
                }
            }
        }
    }
}

@Composable
private fun EndAlignedRow(content: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        content()
    }
}

/** Sign-in progress while the flow runs, otherwise the last status message. */
@Composable
private fun SignInStatus(authState: AuthFlowState, status: StatusMessage?) {
    when (authState) {
        is AuthFlowState.Waiting -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Waiting for sign-in in your browser…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Your browser will return to Hermes Voice automatically. Keep the app in the background until it finishes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        AuthFlowState.Exchanging -> {
            Text(
                text = "Signing in…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        else -> {
            if (status != null) {
                Text(
                    text = status.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = when (status.kind) {
                        StatusKind.Success -> ConnectedGreen
                        StatusKind.Neutral -> MaterialTheme.colorScheme.onSurfaceVariant
                        StatusKind.Error -> MaterialTheme.colorScheme.error
                    },
                )
            }
        }
    }
}

/** Which agent (Hermes profile) answers; opens the picker. */
@Composable
private fun AgentSection(label: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClickLabel = "Choose the agent", onClick = onClick),
    ) {
        Text(
            text = "Agent",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The agents to choose from. Usable and closable whether or not the list could be loaded; [message]
 * says why not: an error when [canRetry], otherwise just a hint.
 */
@Composable
private fun AgentPickerDialog(
    options: List<AgentOption>,
    selected: String,
    loading: Boolean,
    message: String?,
    canRetry: Boolean,
    onSelect: (AgentOption) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Agent") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Column(modifier = Modifier.selectableGroup()) {
                    options.forEach { option ->
                        AgentOptionRow(
                            option = option,
                            selected = option.value == selected,
                            onClick = { onSelect(option) },
                        )
                    }
                }
                if (loading) {
                    Text(
                        text = "Loading agents…",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                } else if (message != null) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (canRetry) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(top = 8.dp),
                    )
                    if (canRetry) {
                        TextButton(onClick = onRetry) { Text("Retry") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@Composable
private fun AgentOptionRow(option: AgentOption, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = option.label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (option.caption.isNotEmpty()) {
                Text(
                    text = option.caption,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

/**
 * The screen-access status under the Screen context switch: what the accessibility service reports,
 * and a tap target for the system Accessibility settings.
 */
@Composable
private fun ScreenAccessRow(active: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp)
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Text(
            text = if (active) {
                "Screen access: On"
            } else {
                "Screen access: Off — tap to open Accessibility settings"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = if (active) ConnectedGreen else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Where timers and alarms go, and the permission the car path needs for it. */
@Composable
private fun ClockAppSection(canDrawOverlays: Boolean, onAllow: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Timers in Clock app",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = "Timers and alarms go to your Clock app when it is available; otherwise Hermes Voice keeps its own timer. From the car, Android also needs \"Display over other apps\" for Hermes Voice to open the Clock app and to play a Plexamp playlist without tapping a notification.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(8.dp))
        if (canDrawOverlays) {
            Text(
                text = "Allowed — car timers and Plexamp launches work",
                style = MaterialTheme.typography.bodyMedium,
                color = ConnectedGreen,
            )
        } else {
            OutlinedButton(onClick = onAllow, modifier = Modifier.fillMaxWidth()) {
                Text("Allow from the car (Display over other apps)")
            }
        }
    }
}
