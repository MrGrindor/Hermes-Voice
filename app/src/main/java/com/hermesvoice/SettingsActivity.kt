package com.hermesvoice

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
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
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class SettingsActivity : ComponentActivity() {
    private val resumeSeq = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settingsStore = SettingsStore(applicationContext)
        settingsStore.clearLegacyAuthKeys()
        val hermesClient = HermesClient(settingsStore)

        setContent {
            HermesTheme {
                val notifLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { _ -> }

                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        !settingsStore.askedNotificationPermission
                    ) {
                        settingsStore.askedNotificationPermission = true
                        val granted = ContextCompat.checkSelfPermission(
                            this@SettingsActivity,
                            Manifest.permission.POST_NOTIFICATIONS,
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                SettingsScreen(
                    appContext = applicationContext,
                    settingsStore = settingsStore,
                    hermesClient = hermesClient,
                    resumeSeq = resumeSeq.intValue,
                    onOpenBrowser = { url ->
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    },
                    onClose = { finish() },
                    onOpenAppPermissions = {
                        val uri = Uri.fromParts("package", packageName, null)
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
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

private const val SETTINGS_LOG_TAG = "HermesVoice"
private val ConnectedGreen = Color(0xFF7BE09C)

private fun formatConnectedLabel(label: String): String {
    val trimmed = label.trim()
    return if (trimmed.isNotBlank() && trimmed != "Connected") {
        "Connected as $trimmed"
    } else {
        "Connected"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    appContext: Context,
    settingsStore: SettingsStore,
    hermesClient: HermesClient,
    resumeSeq: Int,
    onOpenBrowser: (String) -> Unit,
    onClose: () -> Unit,
    onOpenAppPermissions: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val authState by NativeAuthFlow.state.collectAsStateWithLifecycle()

    var serverUrl by remember { mutableStateOf(settingsStore.baseUrl) }
    var speakReplies by remember { mutableStateOf(settingsStore.speakReplies) }
    var autoListen by remember { mutableStateOf(settingsStore.autoListen) }

    var isConnected by remember { mutableStateOf(settingsStore.hasAuth) }
    var accountLabel by remember { mutableStateOf(settingsStore.accountLabel) }

    var testing by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isSuccess by remember { mutableStateOf(false) }
    var isNeutralStatus by remember { mutableStateOf(false) }

    val connecting = authState is AuthFlowState.Waiting || authState is AuthFlowState.Exchanging
    val busy = connecting || testing

    var carMicOn by remember { mutableStateOf(CarMicService.active) }
    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            try {
                CarMicService.start(appContext)
                carMicOn = true
            } catch (e: Exception) {
                isSuccess = false
                isNeutralStatus = false
                statusMessage = e.message ?: "Could not turn on Car mic"
            }
        }
    }

    fun syncConnectionState() {
        isConnected = settingsStore.hasAuth
        accountLabel = settingsStore.accountLabel
    }

    LaunchedEffect(resumeSeq) {
        syncConnectionState()
        carMicOn = CarMicService.active
    }

    LaunchedEffect(authState) {
        when (val state = authState) {
            AuthFlowState.Idle -> {
                Log.i(SETTINGS_LOG_TAG, "Settings: auth state -> Idle")
            }

            is AuthFlowState.Waiting -> {
                Log.i(SETTINGS_LOG_TAG, "Settings: auth state -> Waiting")
            }

            AuthFlowState.Exchanging -> {
                Log.i(SETTINGS_LOG_TAG, "Settings: auth state -> Exchanging")
            }

            is AuthFlowState.Succeeded -> {
                Log.i(SETTINGS_LOG_TAG, "Settings: auth state -> Succeeded")
                syncConnectionState()
                isSuccess = true
                isNeutralStatus = false
                statusMessage = formatConnectedLabel(state.label)
                NativeAuthFlow.reset()
            }

            is AuthFlowState.Failed -> {
                Log.i(SETTINGS_LOG_TAG, "Settings: auth state -> Failed (${state.message})")
                syncConnectionState()
                isSuccess = false
                isNeutralStatus = false
                statusMessage = state.message
                NativeAuthFlow.reset()
            }
        }
    }

    fun persistSettings(requireValidUrl: Boolean): Boolean {
        val rawUrl = serverUrl.trim()
        val normalized = if (rawUrl.isEmpty() && !requireValidUrl) {
            ""
        } else {
            try {
                ServerUrl.requireSecureUrl(rawUrl)
            } catch (e: IllegalArgumentException) {
                isSuccess = false
                isNeutralStatus = false
                statusMessage = e.message ?: "Invalid server URL"
                return false
            }
        }

        val urlChanged = settingsStore.baseUrl != normalized
        if (urlChanged) {
            settingsStore.clearAuth()
        }

        settingsStore.baseUrl = normalized
        settingsStore.speakReplies = speakReplies
        settingsStore.autoListen = autoListen
        serverUrl = normalized
        syncConnectionState()
        return true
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
            val showPublicHttpError = ServerUrl.isInsecurePublicHttpUrl(serverUrl)
            val showPrivateHttpWarning = ServerUrl.isPrivateHttpUrl(serverUrl)
            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                label = { Text("Server URL") },
                placeholder = { Text("https://your-machine.tailnet.ts.net") },
                supportingText = {
                    when {
                        showPublicHttpError -> {
                            Text(
                                text = "Plain http:// is only allowed for private LAN addresses — use https:// instead.",
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        showPrivateHttpWarning -> {
                            Text(
                                text = "Unencrypted http:// — your sign-in token is sent in clear text on your LAN. Prefer https:// (e.g. Tailscale Serve).",
                                color = Color(0xFFFFB74D),
                            )
                        }
                        else -> {
                            Text("Use https:// (e.g. Tailscale Serve). Plain http:// is accepted only for private LAN IPs.")
                        }
                    }
                },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )

            // Connection section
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
                        TextButton(
                            onClick = {
                                NativeAuthFlow.cancel(appContext)
                                settingsStore.clearAuth()
                                syncConnectionState()
                                isSuccess = false
                                isNeutralStatus = true
                                statusMessage = "Not connected"
                            },
                            enabled = !busy,
                        ) {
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
                    onClick = {
                        Log.i(SETTINGS_LOG_TAG, "Settings: Connect tapped")
                        if (!persistSettings(requireValidUrl = true)) return@Button
                        statusMessage = null
                        val authorizeUrl = try {
                            NativeAuthFlow.begin(appContext, settingsStore.baseUrl)
                        } catch (e: Exception) {
                            isSuccess = false
                            isNeutralStatus = false
                            statusMessage = e.message ?: "Sign-in failed"
                            return@Button
                        }
                        try {
                            onOpenBrowser(authorizeUrl)
                        } catch (_: ActivityNotFoundException) {
                            NativeAuthFlow.cancel(appContext)
                            isSuccess = false
                            isNeutralStatus = false
                            statusMessage = "No browser app found to open sign-in"
                        }
                    },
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

                if (authState is AuthFlowState.Waiting) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = {
                                Log.i(SETTINGS_LOG_TAG, "Settings: Cancel sign-in tapped")
                                NativeAuthFlow.cancel(appContext)
                                isSuccess = false
                                isNeutralStatus = true
                                statusMessage = "Sign-in cancelled"
                            },
                        ) {
                            Text("Cancel sign-in")
                        }
                    }
                }

                if (isConnected) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = {
                                if (!persistSettings(requireValidUrl = true)) return@TextButton
                                if (!settingsStore.hasAuth) return@TextButton
                                testing = true
                                isSuccess = false
                                isNeutralStatus = true
                                statusMessage = "Testing connection…"
                                scope.launch {
                                    try {
                                        hermesClient.testConnection()
                                        syncConnectionState()
                                        isSuccess = true
                                        isNeutralStatus = false
                                        statusMessage = formatConnectedLabel(accountLabel)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        syncConnectionState()
                                        isSuccess = false
                                        isNeutralStatus = false
                                        statusMessage = e.message ?: "Connection failed"
                                    } finally {
                                        testing = false
                                    }
                                }
                            },
                            enabled = !busy,
                        ) {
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
                    if (statusMessage != null) {
                        Text(
                            text = statusMessage!!,
                            style = MaterialTheme.typography.bodyMedium,
                            color = when {
                                isSuccess -> ConnectedGreen
                                isNeutralStatus -> MaterialTheme.colorScheme.onSurfaceVariant
                                else -> MaterialTheme.colorScheme.error
                            },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Speak replies",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = "Read Hermes replies aloud with TTS",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = speakReplies,
                    onCheckedChange = { speakReplies = it },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Listen automatically",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = "Start recording when opened via the assistant gesture",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = autoListen,
                    onCheckedChange = { autoListen = it },
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Car mic",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = "Let the Hermes car screen listen with this phone's microphone. Turn on before driving — a notification stays until you stop it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = carMicOn,
                    onCheckedChange = { want ->
                        if (!want) {
                            CarMicService.stop(appContext)
                            carMicOn = false
                        } else if (
                            ContextCompat.checkSelfPermission(
                                appContext,
                                Manifest.permission.RECORD_AUDIO,
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        } else {
                            try {
                                CarMicService.start(appContext)
                                carMicOn = true
                            } catch (e: Exception) {
                                isSuccess = false
                                isNeutralStatus = false
                                statusMessage = e.message ?: "Could not turn on Car mic"
                            }
                        }
                    },
                )
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        if (persistSettings(requireValidUrl = false)) {
                            onClose()
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Save")
                }

                OutlinedButton(
                    onClick = {
                        settingsStore.clearSession()
                        isSuccess = true
                        isNeutralStatus = false
                        statusMessage = "Started a new conversation"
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
