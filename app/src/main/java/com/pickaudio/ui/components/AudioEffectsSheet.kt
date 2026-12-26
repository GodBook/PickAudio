package com.pickaudio.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pickaudio.playback.EqPreset
import com.pickaudio.playback.PlaybackCoordinator
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AudioEffectsSheet(
    coordinator: PlaybackCoordinator,
    onDismiss: () -> Unit
) {
    val speed by coordinator.playbackSpeed.collectAsStateWithLifecycle()
    val effects by coordinator.audioEffects.state.collectAsStateWithLifecycle()
    val speedPresets = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("音效与倍速", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)

            // Playback speed
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("播放倍速", style = MaterialTheme.typography.titleSmall)
                Text("${"%.2f".format(Locale.US, speed)}x", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                speedPresets.forEach { preset ->
                    val selected = kotlin.math.abs(speed - preset) < 0.01f
                    FilterChip(
                        selected = selected,
                        onClick = { coordinator.setPlaybackSpeed(preset) },
                        label = { Text("${"%.2f".format(Locale.US, preset).trimEnd('0').trimEnd('.')}x") }
                    )
                }
            }
            Slider(
                value = speed,
                onValueChange = { coordinator.setPlaybackSpeed((it * 20f).roundToInt() / 20f) },
                valueRange = 0.5f..2.0f
            )

            HorizontalDivider()

            // Equalizer
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("均衡器", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Switch(
                    checked = effects.enabled,
                    onCheckedChange = { coordinator.setEqEnabled(it) },
                    enabled = effects.supported
                )
            }
            if (!effects.supported) {
                Text(
                    "开始播放音频后，可实时调节均衡器与低音增强（取决于设备音频会话支持）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EqPreset.entries.filter { it != EqPreset.CUSTOM }.forEach { preset ->
                        FilterChip(
                            selected = effects.preset == preset && effects.enabled,
                            onClick = { coordinator.selectEqPreset(preset) },
                            label = { Text(preset.label) }
                        )
                    }
                    if (effects.preset == EqPreset.CUSTOM) {
                        FilterChip(selected = true, onClick = {}, label = { Text(EqPreset.CUSTOM.label) })
                    }
                }
                effects.bands.forEach { band ->
                    val freqLabel = if (band.centerFreqHz >= 1000) {
                        "${"%.1f".format(Locale.US, band.centerFreqHz / 1000f).trimEnd('0').trimEnd('.')} kHz"
                    } else "${band.centerFreqHz} Hz"
                    val db = band.levelMb / 100f
                    val dbLabel = if (db > 0f) "+${"%.1f".format(Locale.US, db)} dB" else "${"%.1f".format(Locale.US, db)} dB"
                    Column(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(freqLabel, style = MaterialTheme.typography.labelMedium)
                            Text(dbLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Slider(
                            value = band.levelMb.toFloat(),
                            onValueChange = { coordinator.setEqBandLevel(band.index, it.roundToInt()) },
                            valueRange = band.minMb.toFloat()..band.maxMb.toFloat(),
                            enabled = effects.enabled
                        )
                    }
                }

                HorizontalDivider()

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("低音增强", style = MaterialTheme.typography.titleSmall)
                    Text("${effects.bassBoostStrength / 10}%", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
                Slider(
                    value = effects.bassBoostStrength.toFloat(),
                    onValueChange = { coordinator.setBassBoostStrength(it.roundToInt()) },
                    valueRange = 0f..1000f
                )
            }
        }
    }
}
