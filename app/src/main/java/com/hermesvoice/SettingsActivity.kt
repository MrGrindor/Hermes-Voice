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
) {
    val scope = rememberCoroutineScope()
    val authState by NativeAuthFlow.state.collectAsStateWithLifecycle()

    var baseUrlInput by remember { mutableStateOf(settingsStore.baseUrl) }
    var speakReplies by remember { mutableStateOf(settingsStore.speakReplies) }
    var autoListen by remember { mutableStateOf(settingsStore.autoListen) }

    var isConnected by remember { mutableStateOf(settingsStore.hasAuth) }
    var accountLabel by remember { mutableStateOf(settingsStore.accountLabel) }

    var testing by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<StatusMessage?>(null) }

    val connecting = authState is AuthFlowState.Waiting || authState is AuthFlowState.Exchanging
    val busy = connecting || testing

    // The switch only ever shows what the service reports, never what was asked of it.
    val carMicOn by CarMicService.activeState.collectAsStateWithLifecycle()

    var canDrawOverlays by remember { mutableStateOf(Settings.canDrawOverlays(appContext)) }

    /** Applies a server change that signs out; set while the user is asked to confirm it. */
    var pendingServerChange by remember { mutableStateOf<(() -> Unit)?>(null) }

    fun showStatus(text: String, kind: StatusKind) {
        status = StatusMessage(text, kind)
    }

    fun syncConnectionState() {
        isConnected = settingsStore.hasAuth
        accountLabel = settingsStore.accountLabel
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

    LaunchedEffect(resumeSeq) {
        syncConnectionState()
        canDrawOverlays = Settings.canDrawOverlays(appContext)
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
                Log.i(LOG_TAG, "Settings: auth state -> Failed (${state.message})")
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
            Log.w(LOG_TAG, "Settings: browser refused to open: ${e.message}")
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
                title = "Car mic",
                subtitle = "Let the Hermes car screen listen with this phone's microphone. Turn on before driving — a notification stays until you stop it.",
                checked = carMicOn,
                onCheckedChange = ::onCarMicToggled,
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
            text = "Timers and alarms go to your Clock app when it is available; otherwise Hermes Voice keeps its own timer. From the car, Android also needs \"Display over other apps\" for Hermes Voice.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.height(8.dp))
        if (canDrawOverlays) {
            Text(
                text = "Allowed — car timers use the Clock app",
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
