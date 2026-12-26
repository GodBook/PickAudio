package com.pickaudio.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
fun SleepTimerDialog(
    currentRemainingMs: Long?,
    stopAfterCurrent: Boolean,
    onSetMinutes: (Int) -> Unit,
    onSetStopAfterCurrent: () -> Unit,
    onCancelTimer: () -> Unit,
    onDismiss: () -> Unit,
    onExtendMinutes: ((Int) -> Unit)? = null
) {
    val presets = listOf(15, 30, 45, 60)
    var customMinutes by remember { mutableIntStateOf(20) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("睡眠定时", fontWeight = FontWeight.Bold)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                if (currentRemainingMs != null) {
                    val totalSec = (currentRemainingMs / 1000L).coerceAtLeast(1L)
                    val mins = totalSec / 60L
                    val secs = totalSec % 60L
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "剩余 %02d:%02d 后暂停".format(mins, secs),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (onExtendMinutes != null) {
                            TextButton(onClick = { onExtendMinutes(10) }) {
                                Text("+10 分钟")
                            }
                        }
                    }
                } else if (stopAfterCurrent) {
                    Text(
                        text = "当前歌曲播放完毕后将自动暂停",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )
                }

                presets.forEach { mins ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onSetMinutes(mins)
                                onDismiss()
                            }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(text = "$mins 分钟", style = MaterialTheme.typography.bodyLarge)
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onSetStopAfterCurrent()
                            onDismiss()
                        }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = "播完当前歌曲后停止", style = MaterialTheme.typography.bodyLarge)
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("自定义：$customMinutes 分钟", style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = {
                        onSetMinutes(customMinutes)
                        onDismiss()
                    }) {
                        Text("设定")
                    }
                }
                Slider(
                    value = customMinutes.toFloat(),
                    onValueChange = { customMinutes = it.roundToInt().coerceIn(5, 120) },
                    valueRange = 5f..120f
                )
                Text(
                    text = "定时结束前 3 秒将平滑渐弱暂停",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (currentRemainingMs != null || stopAfterCurrent) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onCancelTimer()
                                onDismiss()
                            }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "关闭定时器",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        }
    )
}
