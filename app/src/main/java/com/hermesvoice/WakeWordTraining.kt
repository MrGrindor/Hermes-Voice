package com.hermesvoice

import android.util.Log
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

private const val SAMPLE_COUNT = 3

/** Why the training dialog is open. */
internal enum class WakeWordTraining { Only, TurnOnAfterwards }

/** What came of one training recording: features to keep, or a message to show. */
private sealed class TrainingSample {
    data class Usable(val template: WakeTemplate) : TrainingSample()
    data class Rejected(val message: String) : TrainingSample()
}

@Composable
internal fun TrainWakeWordRow(trained: Boolean, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Text(
            text = "Train wake word",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = if (trained) "Enrolled" else "Not set up",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Records the user's own "Hey Hermes" [SAMPLE_COUNT] times. The samples replace the stored ones only
 * when all were recorded; closing, or leaving Settings, cancels the recording and changes nothing.
 */
@Composable
internal fun WakeWordTrainingDialog(store: WakeWordStore, onTrained: () -> Unit, onClose: () -> Unit) {
    // Cancelled when the dialog goes away, which also lets go of the microphone.
    val scope = rememberCoroutineScope()
    val appContext = LocalContext.current.applicationContext
    val recorder = remember { VoiceRecorder(appContext) }
    var samples by remember { mutableStateOf(emptyList<WakeTemplate>()) }
    var recording by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { onClose() }

    fun recordSample() {
        recording = true
        message = null
        scope.launch {
            try {
                when (val sample = trainingSample(recorder.record(StopToken()))) {
                    is TrainingSample.Rejected -> message = sample.message
                    is TrainingSample.Usable -> {
                        val all = samples + listOf(sample.template)
                        if (all.size < SAMPLE_COUNT) {
                            samples = all
                        } else {
                            withContext(Dispatchers.IO) { store.save(all) }
                            onTrained()
                        }
                    }
                }
            } catch (e: IOException) {
                Log.w(LOG_TAG, "wake word: could not save the samples: ${describeForLog(e)}")
                message = "Could not save — try again"
            } finally {
                recording = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Say “Hey Hermes”") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Sample ${samples.size + 1} of $SAMPLE_COUNT")
                Text("Tap Record and say “Hey Hermes”")
                message?.let { Text(text = it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = ::recordSample, enabled = !recording) {
                Text(if (recording) "Listening…" else "Record")
            }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text("Close") }
        },
    )
}

private suspend fun trainingSample(result: RecordingResult): TrainingSample = when (result) {
    is RecordingResult.Recorded -> {
        // A sample of a length that is never compared later could not be matched either.
        val template = if (WakeWordMatcher.isDurationAllowed(result.pcm)) {
            withContext(Dispatchers.Default) { WakeWordFeatures.extract(result.pcm) }
        } else {
            emptyList()
        }
        if (template.isEmpty()) {
            TrainingSample.Rejected("Didn't catch that — try again")
        } else {
            TrainingSample.Usable(template)
        }
    }
    RecordingResult.NoSpeech -> TrainingSample.Rejected("Didn't hear anything")
    // Cancelled: another app (e.g. a call) took the audio focus.
    is RecordingResult.Error, RecordingResult.Cancelled -> TrainingSample.Rejected("Recording failed")
}
