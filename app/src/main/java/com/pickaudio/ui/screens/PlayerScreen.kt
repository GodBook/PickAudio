package com.pickaudio.ui.screens

import androidx.compose.ui.res.stringResource

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import coil.compose.AsyncImage
import com.pickaudio.PickAudioApplication
import com.pickaudio.data.model.*
import com.pickaudio.data.repository.LoadedLyrics
import com.pickaudio.online.LyricLine
import com.pickaudio.online.LyricParser
import com.pickaudio.playback.PlaybackCoordinator
import com.pickaudio.ui.components.*
import com.pickaudio.ui.theme.rememberCoverAmbientColor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(
    coordinator: PlaybackCoordinator, onCollapse: () -> Unit, onToggleFavorite: (String) -> Unit,
    isFavorite: Boolean, modifier: Modifier = Modifier, onOpenSource: () -> Unit = {}, onClearQueue: () -> Unit = coordinator::clearQueue
) {
    val app = LocalContext.current.applicationContext as PickAudioApplication
    val scope = rememberCoroutineScope()
    val track by coordinator.currentTrack.collectAsStateWithLifecycle()
    val playing by coordinator.playRequested.collectAsStateWithLifecycle()
    val duration by coordinator.durationMs.collectAsStateWithLifecycle()
    val state by coordinator.uiState.collectAsStateWithLifecycle()
    val candidates by coordinator.versionCandidates.collectAsStateWithLifecycle()
    val mode by coordinator.playbackMode.collectAsStateWithLifecycle()
    val queue by coordinator.queue.collectAsStateWithLifecycle()
    val queueEntries by coordinator.queueEntries.collectAsStateWithLifecycle()
    val index by coordinator.currentIndex.collectAsStateWithLifecycle()
    val sleep by coordinator.sleepTimerRemainingMs.collectAsStateWithLifecycle()
    val savedLyricSize by app.userPreferences.lyricFontSize.collectAsStateWithLifecycle(initialValue = 18)
    var lyricSize by remember(savedLyricSize) { mutableIntStateOf(savedLyricSize) }
    val translation by app.userPreferences.showLyricTranslation.collectAsStateWithLifecycle(initialValue = true)
    val showRomaji by app.userPreferences.showLyricRomaji.collectAsStateWithLifecycle(initialValue = true)
    val playbackSpeed by coordinator.playbackSpeed.collectAsStateWithLifecycle()
    val defaultQuality by app.userPreferences.defaultOnlineQuality.collectAsStateWithLifecycle(initialValue = Quality.Q128K)
    val libraryIds by app.libraryRepository.libraryTrackIds.collectAsStateWithLifecycle(initialValue = emptyList())
    var lyricsActive by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(enabled = lyricsActive) { lyricsActive = false }
    var showQueue by remember { mutableStateOf(false) }
    var showTimer by remember { mutableStateOf(false) }
    var showEffects by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var weightTrack by remember { mutableStateOf<Track?>(null) }
    var showQuality by remember { mutableStateOf(false) }
    var showLyricOptions by remember { mutableStateOf(false) }
    var playlistTracks by remember { mutableStateOf<List<Track>?>(null) }
    var downloadTracks by remember { mutableStateOf<List<Track>?>(null) }
    var lyricData by remember(track?.id) { mutableStateOf(LoadedLyrics(emptyList(), 0, false)) }
    var lyricLoading by remember(track?.id) { mutableStateOf(false) }
    var lyricError by remember(track?.id) { mutableStateOf<String?>(null) }
    var retryLyrics by remember(track?.id) { mutableIntStateOf(0) }
    var loadedLyricRevision by remember(track?.id) { mutableIntStateOf(-1) }
    var pendingLyricTrackId by rememberSaveable { mutableStateOf<String?>(null) }
    val snack = remember { SnackbarHostState() }
    val lrcPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = pendingLyricTrackId
        if (uri != null && id != null) scope.launch {
            try {
                app.lyricRepository.importLrc(id, uri)
                if (track?.id == id) { retryLyrics++; lyricsActive = true }
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { snack.showSnackbar(e.message ?: "歌词导入失败") }
        }
    }
    fun importLyrics() { pendingLyricTrackId = track?.id; lrcPicker.launch(arrayOf("text/*", "application/octet-stream", "*/*")) }
    fun addToLibrary(song: Track) {
        scope.launch {
            try {
                val count = app.libraryRepository.addTracks(listOf(song))
                snack.showSnackbar(if (count > 0) "已加入曲库" else "已在曲库中")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { snack.showSnackbar(e.message ?: "加入曲库失败，请重试") }
        }
    }
    val relinkFile = rememberRelinkFileAction(app.libraryRepository,
        { scope.launch { snack.showSnackbar("文件已关联，可点击播放") } },
        { message -> scope.launch { snack.showSnackbar(message) } })
    LaunchedEffect(track?.id, retryLyrics) {
        if (loadedLyricRevision == retryLyrics && retryLyrics == 0) return@LaunchedEffect
        val song = track ?: return@LaunchedEffect
        lyricLoading = true; lyricError = null
        try { lyricData = app.lyricRepository.load(song, refresh = retryLyrics > 0); loadedLyricRevision = retryLyrics }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { lyricError = "歌词加载失败，请检查网络后重试" }
        finally { lyricLoading = false }
    }
    val song = track ?: return
    val libraryIdSet = remember(libraryIds) { libraryIds.toSet() }
    val inLibrary = song.id in libraryIdSet
    val ambient by rememberCoverAmbientColor(song.coverUri, MaterialTheme.colorScheme.primary)
    val darkSurface = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val density = LocalDensity.current
    val collapseThresholdPx = with(density) { 120.dp.toPx() }
    val skipThresholdPx = with(density) { 72.dp.toPx() }
    var collapseDragY by remember { mutableFloatStateOf(0f) }
    val animatedCollapseY by animateFloatAsState(collapseDragY, spring(), label = "player_collapse_y")
    var coverDragX by remember(song.id) { mutableFloatStateOf(0f) }
    val animatedCoverX by animateFloatAsState(coverDragX, spring(), label = "cover_swipe_x")
    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer { translationY = animatedCollapseY.coerceAtLeast(0f) }
            .background(
                Brush.verticalGradient(
                    colorStops = arrayOf(
                        0.0f to ambient.copy(alpha = if (darkSurface) 0.34f else 0.16f),
                        0.55f to MaterialTheme.colorScheme.background,
                        1.0f to MaterialTheme.colorScheme.background
                    )
                )
            )
    ) {
    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
        TopAppBar(
            modifier = Modifier.pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragEnd = {
                        if (collapseDragY > collapseThresholdPx) onCollapse()
                        collapseDragY = 0f
                    },
                    onDragCancel = { collapseDragY = 0f }
                ) { change, dragAmount ->
                    if (collapseDragY > 0f || dragAmount > 0f) {
                        change.consume()
                        collapseDragY = (collapseDragY + dragAmount).coerceAtLeast(0f)
                    }
                }
            },
            title = { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_001), style = MaterialTheme.typography.titleMedium) },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
            navigationIcon = { IconButton(onClick = onCollapse) { Icon(Icons.Default.KeyboardArrowDown, stringResource(com.pickaudio.R.string.ui_playerscreen_018)) } },
            actions = {
                IconButton(onClick = { showTimer = true }) { Icon(Icons.Default.Timer, stringResource(com.pickaudio.R.string.ui_playerscreen_019), tint = if (sleep != null || coordinator.stopAfterCurrentTrack) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(com.pickaudio.R.string.ui_playerscreen_020)) }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem(text = { Text(stringResource(com.pickaudio.R.string.shuffle_weight_title)) },
                            onClick = { menu = false; weightTrack = song })
                        DropdownMenuItem(enabled = !inLibrary, text = { Text(if (inLibrary) "已在曲库" else "加入曲库") },
                            onClick = { menu = false; addToLibrary(song) })
                        DropdownMenuItem(text = { Text(stringResource(com.pickaudio.R.string.action_add_playlist)) }, onClick = { menu = false; playlistTracks = listOf(song) })
                        if (song.platform != null) DropdownMenuItem(text = { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_002)) }, onClick = { menu = false; downloadTracks = listOf(song) })
                        DropdownMenuItem(text = { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_003)) }, onClick = { menu = false; showQuality = true })
                        DropdownMenuItem(text = { Text("音效与倍速") }, onClick = { menu = false; showEffects = true })
                        DropdownMenuItem(text = { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_004)) }, onClick = { menu = false; importLyrics() })
                        DropdownMenuItem(text = { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_005)) }, onClick = { menu = false; showLyricOptions = true })
                        DropdownMenuItem(text = { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_006)) }, onClick = { menu = false; onOpenSource() })
                    }
                }
            })
    }, snackbarHost = { SnackbarHost(snack) }, modifier = Modifier.fillMaxSize()) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
            val compact = maxHeight < 620.dp || LocalDensity.current.fontScale > 1.3f
            val immersiveLyrics = lyricsActive && !compact && state.phase !in listOf(PlaybackPhase.ERROR, PlaybackPhase.CHOOSE_VERSION)
            val mediaHeight = when {
                immersiveLyrics -> (maxHeight - 310.dp).coerceIn(220.dp, 540.dp)
                compact -> (maxHeight - 430.dp).coerceIn(120.dp, 180.dp)
                else -> (maxHeight - 460.dp).coerceIn(160.dp, 340.dp)
            }
            Column(Modifier.fillMaxSize().padding(horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
              Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                TabRow(if (lyricsActive) 1 else 0, modifier = Modifier.widthIn(max = 220.dp).padding(bottom = if (immersiveLyrics) 8.dp else 16.dp),
                    containerColor = Color.Transparent) {
                    Tab(!lyricsActive, { lyricsActive = false }, text = { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_007)) })
                    Tab(lyricsActive, { lyricsActive = true }, text = { Text(stringResource(com.pickaudio.R.string.lyrics_title)) })
                }
                Box(Modifier.fillMaxWidth().height(mediaHeight).clip(RoundedCornerShape(16.dp)), contentAlignment = Alignment.Center) {
                    Crossfade(targetState = lyricsActive, animationSpec = tween(220), label = "player_media") { showLyrics ->
                        if (showLyrics) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                when {
                                    lyricLoading -> Column(horizontalAlignment = Alignment.CenterHorizontally) { CircularProgressIndicator(); Text(stringResource(com.pickaudio.R.string.ui_playerscreen_008), Modifier.padding(12.dp)) }
                                    lyricError != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(lyricError!!, color = MaterialTheme.colorScheme.error)
                                        TextButton(onClick = { retryLyrics++ }) { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_009)) }
                                        TextButton(onClick = ::importLyrics) { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_010)) }
                                    }
                                    lyricData.lines.isEmpty() -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(stringResource(com.pickaudio.R.string.ui_playerscreen_011))
                                        TextButton(onClick = ::importLyrics) { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_010)) }
                                        if (song.platform != null) TextButton(onClick = { retryLyrics++ }) { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_012)) }
                                    }
                                    else -> ConnectedSyncedLyricsView(lyricData.lines, coordinator, lyricData.offsetMs, coordinator::seekTo, { value ->
                                        val bounded = value.coerceIn(-60000, 60000)
                                        lyricData = lyricData.copy(offsetMs = bounded)
                                        app.lyricRepository.scheduleOffset(song.id, bounded)
                                    }, fontSizeSp = lyricSize, showTranslation = translation, showRomaji = showRomaji)
                                }
                            }
                        } else {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Box(
                                    Modifier
                                        .size(mediaHeight)
                                        .graphicsLayer { translationX = animatedCoverX.coerceIn(-96f, 96f) }
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .pointerInput(song.id) {
                                            detectHorizontalDragGestures(
                                                onDragEnd = {
                                                    when {
                                                        coverDragX < -skipThresholdPx -> coordinator.next()
                                                        coverDragX > skipThresholdPx -> coordinator.previous()
                                                    }
                                                    coverDragX = 0f
                                                },
                                                onDragCancel = { coverDragX = 0f }
                                            ) { change, dragAmount ->
                                                change.consume()
                                                coverDragX += dragAmount
                                            }
                                        }
                                        .pointerInput(Unit) {
                                            detectVerticalDragGestures(
                                                onDragEnd = {
                                                    if (collapseDragY > collapseThresholdPx) onCollapse()
                                                    collapseDragY = 0f
                                                },
                                                onDragCancel = { collapseDragY = 0f }
                                            ) { change, dragAmount ->
                                                if (collapseDragY > 0f || dragAmount > 0f) {
                                                    change.consume()
                                                    collapseDragY = (collapseDragY + dragAmount).coerceAtLeast(0f)
                                                }
                                            }
                                        }
                                        .clickable { lyricsActive = true },
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (!song.coverUri.isNullOrBlank()) AsyncImage(song.coverUri, song.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                    else Icon(Icons.Default.MusicNote, null, modifier = Modifier.size(80.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
                if (!lyricsActive && !compact && lyricData.lines.isNotEmpty()) {
                    CurrentLyricPreviewLine(lyricData.lines, coordinator, lyricData.offsetMs) { lyricsActive = true }
                }
                if (immersiveLyrics) {
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(song.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (song.artist.isNotBlank()) {
                                Text(song.artist, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        IconButton(onClick = { onToggleFavorite(song.id) }) { Icon(if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder, if (isFavorite) "取消喜欢" else "加入我喜欢", tint = MaterialTheme.colorScheme.primary) }
                    }
                } else {
                    Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(song.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            val subtitle = listOf(song.artist, song.album).filter { it.isNotBlank() }.joinToString(" · ")
                            if (subtitle.isNotEmpty()) {
                                Text(subtitle, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        IconButton(onClick = { onToggleFavorite(song.id) }) { Icon(if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder, if (isFavorite) "取消喜欢" else "加入我喜欢", tint = MaterialTheme.colorScheme.primary) }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        val baseQuality = state.actualQuality ?: if (song.localUri != null) "本地播放" else state.requestedQuality?.let { "请求音质 · ${Quality.fromValue(it).label}" } ?: "在线音乐"
                        val speedSuffix = if (kotlin.math.abs(playbackSpeed - 1.0f) >= 0.01f) {
                            " · ${"%.2f".format(java.util.Locale.US, playbackSpeed).trimEnd('0').trimEnd('.')}x"
                        } else ""
                        Text(baseQuality + speedSuffix,
                            modifier = Modifier.weight(1f).clickable { showEffects = true }, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = { addToLibrary(song) }, enabled = !inLibrary) {
                            Icon(if (inLibrary) Icons.Default.Check else Icons.Default.Add, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp)); Text(if (inLibrary) "已在曲库" else "加入曲库")
                        }
                    }
                }
                lyricData.warning?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (state.message != null && state.phase !in listOf(PlaybackPhase.ERROR, PlaybackPhase.CHOOSE_VERSION))
                    Text(state.message!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.phase in listOf(PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                    Text(state.phase.label, style = MaterialTheme.typography.bodySmall)
                }
              }
                // Keep recovery actions visible even when artwork and metadata need scrolling.
                if (state.phase == PlaybackPhase.ERROR || state.phase == PlaybackPhase.CHOOSE_VERSION) Surface(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp), shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(Modifier.padding(12.dp)) {
                        Text(state.message ?: state.phase.label, style = MaterialTheme.typography.bodyMedium,
                            maxLines = 3, overflow = TextOverflow.Ellipsis,
                            color = if (state.phase == PlaybackPhase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = coordinator::retryCurrent) { Text(stringResource(com.pickaudio.R.string.action_retry)) }
                            TextButton(onClick = onOpenSource) { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_014)) }
                            if (song.platform != null) TextButton(onClick = { showQuality = true }) { Text("选择音质") }
                            if (song.platform == null) TextButton(onClick = { relinkFile(song, null) }) { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_015)) }
                        }
                    }
                }
                PlaybackProgress(coordinator, song.id, duration, state.phase)
                Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    IconButton(onClick = { coordinator.togglePlaybackMode() }) { Icon(when (mode) { PlaybackMode.SEQUENTIAL -> Icons.Default.FormatListNumbered; PlaybackMode.LIST_LOOP -> Icons.Default.Repeat; PlaybackMode.SINGLE_LOOP -> Icons.Default.RepeatOne; PlaybackMode.SHUFFLE -> Icons.Default.Shuffle }, mode.displayName) }
                    IconButton(onClick = coordinator::previous) { Icon(Icons.Default.SkipPrevious, stringResource(com.pickaudio.R.string.action_previous), modifier = Modifier.size(32.dp)) }
                    FilledIconButton(onClick = coordinator::playOrPause, modifier = Modifier.size(64.dp)) { Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, stringResource(if (playing) com.pickaudio.R.string.action_pause else com.pickaudio.R.string.action_play), modifier = Modifier.size(32.dp)) }
                    IconButton(onClick = coordinator::next) { Icon(Icons.Default.SkipNext, stringResource(com.pickaudio.R.string.action_next), modifier = Modifier.size(32.dp)) }
                    IconButton(onClick = { showQueue = true }) { Icon(Icons.AutoMirrored.Filled.QueueMusic, stringResource(com.pickaudio.R.string.playback_queue)) }
                }
                Text(mode.displayName + (sleep?.let { " · ${formatMusicTime(it)} 后停止" } ?: if (coordinator.stopAfterCurrentTrack) " · 播完本首停止" else ""), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(bottom = 16.dp))
            }
        }
    }
    }
    if (candidates.isNotEmpty()) VersionChoiceDialog(song, candidates, coordinator::confirmVersion, coordinator::dismissVersionCandidates, state.message)
    if (showQueue) QueueBottomSheet(queue, index, coordinator::playQueueItemFromUi, coordinator::removeQueueItem, onClearQueue,
        { showQueue = false }, coordinator::moveQueueItem, coordinator::undoClearQueue, remember(queueEntries) { queueEntries.map { it.id } }, coordinator::reorderQueue, isPlaying = playing)
    weightTrack?.let { target -> ShuffleWeightDialog(target) { weightTrack = null } }
    if (showTimer) SleepTimerDialog(sleep, coordinator.stopAfterCurrentTrack, coordinator::setSleepTimer, { coordinator.cancelSleepTimer(); coordinator.stopAfterCurrentTrack = true }, coordinator::cancelSleepTimer, { showTimer = false }, onExtendMinutes = coordinator::extendSleepTimer)
    if (showEffects) AudioEffectsSheet(coordinator) { showEffects = false }
    if (showQuality) PlaybackQualityDialog(song, app.sourceManager, state.requestedQuality ?: defaultQuality.value,
        state.actualQuality, { showQuality = false }) { quality, saveDefault ->
        scope.launch {
            if (saveDefault) app.userPreferences.setDefaultOnlineQuality(Quality.fromValue(quality))
            showQuality = false
            coordinator.changeQuality(quality)
        }
    }
    if (showLyricOptions) AlertDialog(onDismissRequest = { showLyricOptions = false }, title = { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_016)) }, text = {
        Column {
            Text("字号 · $lyricSize")
            Slider(lyricSize.toFloat(), { lyricSize = it.toInt() },
                onValueChangeFinished = { scope.launch { app.userPreferences.setLyricFontSize(lyricSize) } }, valueRange = 14f..28f, steps = 13)
            Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(com.pickaudio.R.string.ui_playerscreen_017), Modifier.weight(1f)); Switch(translation, { scope.launch { app.userPreferences.setShowLyricTranslation(it) } }) }
            Row(verticalAlignment = Alignment.CenterVertically) { Text("显示罗马音", Modifier.weight(1f)); Switch(showRomaji, { scope.launch { app.userPreferences.setShowLyricRomaji(it) } }) }
        }
    }, confirmButton = { TextButton(onClick = { showLyricOptions = false }) { Text(stringResource(com.pickaudio.R.string.action_done)) } })
    playlistTracks?.let { PlaylistPickerDialog(it, app.playlistRepository, { playlistTracks = null }, { result -> scope.launch { snack.showSnackbar(result) } }) }
    downloadTracks?.let { DownloadQualityDialog(it, app.downloadCoordinator, app.sourceManager, app.userPreferences, { downloadTracks = null }, onOpenSource,
        { result -> scope.launch { snack.showSnackbar(result.summary) } }) }
}

@Composable
private fun CurrentLyricPreviewLine(
    lyrics: List<LyricLine>,
    coordinator: PlaybackCoordinator,
    offsetMs: Long,
    onClick: () -> Unit
) {
    val position by coordinator.currentPositionMs.collectAsStateWithLifecycle()
    val activeIndex = remember(position, offsetMs, lyrics) {
        LyricParser.findActiveIndex(lyrics, position, offsetMs)
    }
    val text = lyrics.getOrNull(activeIndex)?.text?.takeIf { it.isNotBlank() } ?: return
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    )
}

@Composable
private fun PlaybackProgress(coordinator: PlaybackCoordinator, trackId: String, duration: Long, phase: PlaybackPhase) {
    val progress by coordinator.currentPositionMs.collectAsStateWithLifecycle()
    var dragPosition by remember(trackId) { mutableStateOf<Float?>(null) }
    val progressLabel = stringResource(com.pickaudio.R.string.playback_progress)
    Slider(value = dragPosition ?: if (duration > 0) (progress.toFloat() / duration).coerceIn(0f, 1f) else 0f,
        onValueChange = { dragPosition = it },
        onValueChangeFinished = { dragPosition?.let { coordinator.seekTo((it * duration).toLong()) }; dragPosition = null },
        enabled = duration > 0 && phase !in listOf(PlaybackPhase.RESOLVING, PlaybackPhase.ERROR),
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = progressLabel
            stateDescription = "${formatMusicTime(progress)} / ${formatMusicTime(duration)}"
        })
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(formatMusicTime(dragPosition?.let { (it * duration).toLong() } ?: progress), style = MaterialTheme.typography.labelMedium)
        Text(formatMusicTime(duration), style = MaterialTheme.typography.labelMedium)
    }
}
