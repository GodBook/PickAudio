package com.pickaudio.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pickaudio.PickAudioApplication
import com.pickaudio.R
import com.pickaudio.data.model.ShuffleWeight
import com.pickaudio.data.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Opened from any song row or the player. Nothing is written until Save succeeds. */
@Composable
fun ShuffleWeightDialog(track: Track, onDismiss: () -> Unit) {
    val prefs = (LocalContext.current.applicationContext as PickAudioApplication).userPreferences
    val scope = rememberCoroutineScope()
    var draft by rememberSaveable(track.id) { mutableStateOf<String?>(null) }
    var readFailed by remember(track.id) { mutableStateOf(false) }
    var saveFailed by remember(track.id) { mutableStateOf(false) }
    var saving by remember(track.id) { mutableStateOf(false) }
    var attempt by remember(track.id) { mutableIntStateOf(0) }
    LaunchedEffect(track.id, attempt) {
        if (draft == null) {
            readFailed = false
            try {
                draft = prefs.observeShuffleWeight(track).first().toString()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                readFailed = true
            }
        }
    }
    val value = draft?.takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }
        ?.toIntOrNull()?.takeIf { it in ShuffleWeight.MIN..ShuffleWeight.MAX }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text(stringResource(R.string.shuffle_weight_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(track.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.shuffle_weight_help), style = MaterialTheme.typography.bodySmall)
                if (readFailed) {
                    Text(stringResource(R.string.shuffle_weight_read_error), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.action_retry)) }
                } else if (draft == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    OutlinedTextField(
                        value = draft.orEmpty(), onValueChange = { draft = it; saveFailed = false },
                        label = { Text(stringResource(R.string.shuffle_weight_field)) },
                        supportingText = { Text(stringResource(R.string.shuffle_weight_range, ShuffleWeight.MIN, ShuffleWeight.MAX)) },
                        isError = value == null, enabled = !saving, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(onClick = { draft = ShuffleWeight.DEFAULT.toString(); saveFailed = false },
                        enabled = !saving && draft != ShuffleWeight.DEFAULT.toString()) {
                        Text(stringResource(R.string.shuffle_weight_reset, ShuffleWeight.DEFAULT))
                    }
                    if (saveFailed) Text(stringResource(R.string.shuffle_weight_save_error), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = value != null && !saving, onClick = {
                if (value != null && !saving) {
                    saving = true
                    scope.launch {
                        try {
                            prefs.setShuffleWeight(track, value)
                            onDismiss()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            saveFailed = true
                        } finally {
                            saving = false
                        }
                    }
                }
            }) { Text(stringResource(R.string.shuffle_weight_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(R.string.action_cancel)) }
        }
    )
}
