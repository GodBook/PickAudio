package com.pickaudio.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pickaudio.online.LyricLine
import com.pickaudio.online.LyricParser
import kotlinx.coroutines.delay
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun ConnectedSyncedLyricsView(lyrics: List<LyricLine>, coordinator: com.pickaudio.playback.PlaybackCoordinator,
    offsetMs: Long, onSeekTo: (Long) -> Unit, onOffsetChange: (Long) -> Unit, fontSizeSp: Int, showTranslation: Boolean,
    showRomaji: Boolean = true) {
    val position by coordinator.currentPositionMs.collectAsStateWithLifecycle()
    val activeIndex = remember(position, offsetMs, lyrics) {
        LyricParser.findActiveIndex(lyrics, position, offsetMs)
    }
    SyncedLyricsContent(lyrics, activeIndex, offsetMs, onSeekTo, onOffsetChange,
        fontSizeSp = fontSizeSp, showTranslation = showTranslation, showRomaji = showRomaji,
        activePositionProvider = { position - offsetMs })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SyncedLyricsView(
    lyrics: List<LyricLine>,
    currentPositionMs: Long,
    offsetMs: Long,
    onSeekTo: (Long) -> Unit,
    onOffsetChange: (Long) -> Unit,
    modifier: Modifier = Modifier,
    fontSizeSp: Int = 18,
    showTranslation: Boolean = true,
    showRomaji: Boolean = true
) {
    val activeIndex = remember(currentPositionMs, offsetMs, lyrics) {
        LyricParser.findActiveIndex(lyrics, currentPositionMs, offsetMs)
    }
    SyncedLyricsContent(lyrics, activeIndex, offsetMs, onSeekTo, onOffsetChange, modifier, fontSizeSp, showTranslation, showRomaji,
        activePositionProvider = { currentPositionMs - offsetMs })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SyncedLyricsContent(
    lyrics: List<LyricLine>,
    activeIndex: Int,
    offsetMs: Long,
    onSeekTo: (Long) -> Unit,
    onOffsetChange: (Long) -> Unit,
    modifier: Modifier = Modifier,
    fontSizeSp: Int = 18,
    showTranslation: Boolean = true,
    showRomaji: Boolean = true,
    activePositionProvider: (() -> Long)? = null
) {
    if (lyrics.isEmpty()) {
        Box(
            modifier = modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "暂无歌词",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
            )
        }
        return
    }

    val listState = rememberLazyListState()
    var isUserScrolling by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    var touchRevision by remember { mutableIntStateOf(0) }

    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start -> { dragging = true; isUserScrolling = true; touchRevision++ }
                is DragInteraction.Stop, is DragInteraction.Cancel -> { dragging = false; touchRevision++ }
            }
        }
    }

    // Resume auto scroll 5 seconds after user touches
    LaunchedEffect(isUserScrolling, dragging, touchRevision) {
        if (isUserScrolling && !dragging) {
            delay(5000)
            while (listState.isScrollInProgress) delay(100)
            isUserScrolling = false
        }
    }

    // Auto scroll to active index
    LaunchedEffect(activeIndex, isUserScrolling) {
        if (!isUserScrolling && activeIndex in lyrics.indices) {
            var layout = snapshotFlow { listState.layoutInfo }.first { it.visibleItemsInfo.isNotEmpty() }
            if (layout.visibleItemsInfo.none { it.index == activeIndex }) {
                listState.scrollToItem(activeIndex)
                layout = snapshotFlow { listState.layoutInfo }.first { info -> info.visibleItemsInfo.any { it.index == activeIndex } }
            }
            val item = layout.visibleItemsInfo.first { it.index == activeIndex }
            val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2f
            listState.animateScrollBy(item.offset + item.size / 2f - center)
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
                .drawWithContent {
                    drawContent()
                    drawRect(
                        brush = Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.08f to Color.Black,
                            0.92f to Color.Black,
                            1f to Color.Transparent
                        ),
                        blendMode = BlendMode.DstIn
                    )
                },
            contentPadding = PaddingValues(vertical = (maxHeight / 4).coerceIn(8.dp, 96.dp), horizontal = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            itemsIndexed(lyrics, key = { index, line -> "${index}_${line.timeMs}" }) { index, line ->
                val isActive = index == activeIndex
                val textColor by animateColorAsState(
                    targetValue = if (isActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    animationSpec = tween(220),
                    label = "lyric_line_color"
                )
                val fontSize = if (isActive) fontSizeSp.sp else (fontSizeSp - 2).sp
                val fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp)
                        .clickable { onSeekTo((line.timeMs + offsetMs).coerceAtLeast(0L)) },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (isActive && line.words.isNotEmpty() && activePositionProvider != null) {
                        val effectivePos = activePositionProvider()
                        val primaryColor = MaterialTheme.colorScheme.primary
                        val upcomingColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                        val annotated = buildAnnotatedString {
                            for (word in line.words) {
                                withStyle(SpanStyle(color = if (word.startMs <= effectivePos) primaryColor else upcomingColor)) {
                                    append(word.text)
                                }
                            }
                        }
                        Text(
                            text = annotated,
                            fontSize = fontSize,
                            fontWeight = fontWeight,
                            textAlign = TextAlign.Center,
                            lineHeight = (fontSizeSp + 8).sp
                        )
                    } else {
                        Text(
                            text = line.text,
                            color = textColor,
                            fontSize = fontSize,
                            fontWeight = fontWeight,
                            textAlign = TextAlign.Center,
                            lineHeight = (fontSizeSp + 8).sp
                        )
                    }
                    if (showRomaji && !line.romaji.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = line.romaji,
                            color = textColor.copy(alpha = 0.8f),
                            fontSize = (fontSizeSp - 4).coerceAtLeast(11).sp,
                            textAlign = TextAlign.Center
                        )
                    }
                    if (showTranslation && !line.translation.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = line.translation!!,
                            color = textColor,
                            fontSize = (fontSizeSp - 3).sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = isUserScrolling,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(150)),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
        ) {
            FilledTonalButton(
                onClick = { isUserScrolling = false },
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)
            ) {
                Text("回到当前歌词")
            }
        }
        }

        // Offset Calibration Controls (±100ms)
        Surface(
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "校准: ${offsetMs}ms",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.weight(1f))

                FilledTonalButton(
                    onClick = { onOffsetChange(offsetMs - 100) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 40.dp)
                ) {
                    Text("-100ms", fontSize = 12.sp)
                }

                FilledTonalButton(
                    onClick = { onOffsetChange(offsetMs + 100) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.heightIn(min = 40.dp)
                ) {
                    Text("+100ms", fontSize = 12.sp)
                }

                if (offsetMs != 0L) {
                    IconButton(
                        onClick = { onOffsetChange(0L) },
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "重置", modifier = Modifier.size(16.dp))
                    }
                }
            }
        }
    }
}
