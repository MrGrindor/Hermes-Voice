package com.hermesvoice

import android.Manifest
import android.content.ActivityNotFoundException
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : ComponentActivity() {
    @Volatile
    private var activeCallbackServer: CallbackServer? = null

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
                    settingsStore = settingsStore,
                    hermesClient = hermesClient,
                    onRegisterServer = { server -> activeCallbackServer = server },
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

    override fun onDestroy() {
        activeCallbackServer?.close()
        activeCallbackServer = null
        super.onDestroy()
    }
}

private val ConnectedGreen = Color(0xFF7BE09C)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen(
    settingsStore: SettingsStore,
    hermesClient: HermesClient,
    onRegisterServer: (CallbackServer?) -> Unit,
    onOpenBrowser: (String) -> Unit,
    onClose: () -> Unit,
    onOpenAppPermissions: () -> Unit,
) {
    val scope = rememberCoroutineScope()

    var serverUrl by remember { mutableStateOf(settingsStore.baseUrl) }
    var speakReplies by remember { mutableStateOf(settingsStore.speakReplies) }
    var autoListen by remember { mutableStateOf(settingsStore.autoListen) }

    var isConnected by remember { mutableStateOf(settingsStore.hasAuth) }
    var accountLabel by remember { mutableStateOf(settingsStore.accountLabel) }

    var connecting by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isSuccess by remember { mutableStateOf(false) }
    var isNeutralStatus by remember { mutableStateOf(false) }

    val busy = connecting || testing

    fun syncConnectionState() {
        isConnected = settingsStore.hasAuth
        accountLabel = settingsStore.accountLabel
    }

    fun formattedConnectedText(): String {
        val label = accountLabel.trim()
        return if (label.isNotBlank()) "Connected as $label" else "Connected"
    }

    fun persistSettings(requireValidUrl: Boolean): Boolean {
        val rawUrl = serverUrl.trim()
        val normalized = if (rawUrl.isEmpty() && !requireValidUrl) {
            ""
        } else {
            try {
                ServerUrl.normalizeBaseUrl(rawUrl)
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
            val showHttpWarning = ServerUrl.isInsecurePublicHttpUrl(serverUrl)
            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                label = { Text("Server URL") },
                placeholder = { Text("https://your-machine.tailnet.ts.net") },
                supportingText = {
                    if (showHttpWarning) {
                        Text(
                            text = "Unencrypted http:// — your sign-in token is sent in clear text. Use https:// (e.g. Tailscale Serve) unless this is a private LAN.",
                            color = Color(0xFFFFB74D),
                        )
                    } else {
                        Text("e.g. https://host.tailnet.ts.net or http://192.168.1.50:30629")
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
                            text = formattedConnectedText(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = ConnectedGreen,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = {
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
                        if (!persistSettings(requireValidUrl = true)) return@Button
                        val baseUrl = settingsStore.baseUrl
                        connecting = true
                        isSuccess = false
                        isNeutralStatus = true
                        statusMessage = "Waiting for sign-in in your browser…"

                        scope.launch {
                            val server = CallbackServer()
                            onRegisterServer(server)
                            try {
                                val port = withContext(Dispatchers.IO) { server.start() }
                                // Keep PKCE verifier and state in memory only; never persist them.
                                val verifier = Pkce.newVerifier()
                                val challenge = Pkce.challengeS256(verifier)
                                val state = Pkce.newState()
                                val redirectUri = NativeAuthUrls.buildRedirectUri(port)
                                val authorizeUrl = NativeAuthUrls.buildAuthorizeUrl(
                                    baseUrl = baseUrl,
                                    redirectUri = redirectUri,
                                    codeChallenge = challenge,
                                    state = state,
                                )

                                try {
                                    onOpenBrowser(authorizeUrl)
                                } catch (_: ActivityNotFoundException) {
                                    isSuccess = false
                                    isNeutralStatus = false
                                    statusMessage = "No browser app found to open sign-in"
                                    return@launch
                                }

                                val callback = server.awaitCallback()
                                if (!callback.error.isNullOrBlank()) {
                                    val detail = if (!callback.errorDescription.isNullOrBlank()) {
                                        "${callback.error}: ${callback.errorDescription}"
                                    } else {
                                        callback.error
                                    }
                                    isSuccess = false
                                    isNeutralStatus = false
                                    statusMessage = "Sign-in failed: $detail"
                                    return@launch
                                }
                                if (callback.state != state) {
                                    isSuccess = false
                                    isNeutralStatus = false
                                    statusMessage = "Sign-in failed (state mismatch)"
                                    return@launch
                                }
                                val code = callback.code
                                if (code.isNullOrBlank()) {
                                    isSuccess = false
                                    isNeutralStatus = false
                                    statusMessage = "Sign-in failed (missing authorization code)"
                                    return@launch
                                }

                                isNeutralStatus = true
                                statusMessage = "Signing in…"
                                hermesClient.exchangeNativeCode(code, verifier)
                                syncConnectionState()
                                isSuccess = true
                                isNeutralStatus = false
                                statusMessage = formattedConnectedText()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: AuthTimeoutException) {
                                isSuccess = false
                                isNeutralStatus = false
                                statusMessage = e.message ?: AuthTimeoutException.DEFAULT_MESSAGE
                            } catch (e: HermesException) {
                                isSuccess = false
                                isNeutralStatus = false
                                statusMessage = e.message ?: "Sign-in failed"
                            } catch (e: Exception) {
                                isSuccess = false
                                isNeutralStatus = false
                                statusMessage = e.message ?: "Sign-in failed"
                            } finally {
                                server.close()
                                onRegisterServer(null)
                                connecting = false
                            }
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
                                        statusMessage = formattedConnectedText()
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
