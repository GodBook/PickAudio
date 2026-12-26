package com.pickaudio.playback

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.pickaudio.data.db.OnlineRefEntity
import com.pickaudio.data.db.PickAudioDatabase
import com.pickaudio.data.db.PlaybackSnapshotEntity
import com.pickaudio.data.db.QueueEntryEntity
import com.pickaudio.data.db.TrackEntity
import com.pickaudio.data.model.PlaybackMode
import com.pickaudio.data.model.Track
import com.pickaudio.data.model.PlaybackPhase
import com.pickaudio.data.model.PlaybackUiState
import com.pickaudio.data.model.SearchSongItem
import com.pickaudio.data.model.toTrack
import com.pickaudio.data.preferences.UserPreferences
import com.pickaudio.online.AlternativeVersionException
import com.pickaudio.online.AudioCompleteness
import com.pickaudio.source.LxSourceManager
import com.pickaudio.data.repository.toTrack
import com.pickaudio.data.repository.rankAssets
import com.pickaudio.data.model.AudioInfo
import com.pickaudio.download.AudioFormatProbe
import com.pickaudio.download.AndroidAudioProbe
import com.pickaudio.data.repository.checkAssetAccess
import com.pickaudio.data.repository.ensureTrackIdentity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.channels.Channel
import java.nio.ByteBuffer
import java.util.*

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackCoordinator(
    private val context: Context,
    private val database: PickAudioDatabase,
    private val sourceManager: LxSourceManager,
    val userPreferences: UserPreferences = UserPreferences(context),
    private val onIncompleteDownload: (suspend (trackId: String, assetId: Long) -> Unit)? = null
) {
    private val playbackDao = database.playbackDao()
    private val queueDao = database.queueDao()
    private val trackDao = database.trackDao()
    private val localAssetDao = database.localAssetDao()
    private val favoriteDao = database.favoriteDao()

    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("PlaybackCoordinator", "Unhandled coroutine error in PlaybackCoordinator", throwable)
    }
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob() + coroutineExceptionHandler)
    private val gson = Gson()

    private var requestJob: Job? = null
    private var serviceStart: CompletableDeferred<Unit>? = null
    private var playbackServiceInstance: Any? = null
    private var playbackServiceRequestGeneration = -1L
    private var requestGeneration = 0L
    @Volatile private var mediaGeneration = 0L
    private var restoringJob: Job? = null
    private val _restored = MutableStateFlow(false)
    val restored = _restored.asStateFlow()
    private val queueModel = PlaybackQueue()
    private val _shuffleWeightsRevision = MutableStateFlow(0L)
    internal val shuffleWeightsRevision = _shuffleWeightsRevision.asStateFlow()
    private data class WriteRequest(val queue: QueueSnapshot, val position: Long, val mode: PlaybackMode,
        val completion: CompletableDeferred<Unit>? = null)
    private val writes = Channel<Unit>(Channel.CONFLATED)
    private val writeLock = Any()
    private var pendingWrite: WriteRequest? = null
    private val writeCompletions = mutableListOf<CompletableDeferred<Unit>>()
    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState = _uiState.asStateFlow()
    private val _versionCandidates = MutableStateFlow<List<SearchSongItem>>(emptyList())
    val versionCandidates = _versionCandidates.asStateFlow()
    private data class ClearedQueue(val queue: QueueSnapshot, val position: Long, val playing: Boolean)
    private var clearedQueue: ClearedQueue? = null
    private val _queueEntries = MutableStateFlow<List<PlaybackQueueEntry>>(emptyList())
    val queueEntries = _queueEntries.asStateFlow()
    private val _playRequested = MutableStateFlow(false)
    val playRequested = _playRequested.asStateFlow()

    private var playerInstance: ExoPlayer? = null
    private var resolvedAudioInfo: AudioInfo? = null
    private var resolvedAssetId: Long? = null
    private var resolvedCacheKey: String? = null
    private var cacheInvalidation: Deferred<Unit>? = null
    private var rejectedGeneration = -1L
    private var serviceStartJob: Job? = null
    private var resolvedExpectedDurationMs = 0L
    private data class ResolvedMedia(
        val uri: Uri,
        val cacheKey: String?,
        val expectedDurationMs: Long,
        val audioInfo: AudioInfo?,
        val assetId: Long?,
        val resolvedQuality: String?
    )
    private data class PreResolvedTrack(
        val entryId: Long,
        val trackId: String,
        val requestedQuality: String?,
        val media: ResolvedMedia,
        val resolvedAtMs: Long
    )
    @Volatile private var preResolved: PreResolvedTrack? = null
    private var preloadJob: Job? = null

    private fun clearPreload() {
        preloadJob?.cancel()
        preloadJob = null
        preResolved = null
    }

    private fun invalidateCachedUrlForTrack(track: Track?, quality: String?) {
        val platform = track?.platform ?: return
        val songId = track.platformSongId?.takeIf { it.isNotBlank() } ?: return
        sourceManager.invalidateCachedUrl(platform, songId, quality)
    }
    private var requestedStartPositionMs = 0L
    private data class RenderedAudioEnd(val generation: Long, val positionMs: Long, val noSamples: Boolean)
    @Volatile private var renderedAudioEnd: RenderedAudioEnd? = null
    val player: ExoPlayer get() = playerInstance ?: createPlayer().also { playerInstance = it }
    private fun createPlayer(): ExoPlayer {
        val dataSourceFactory = AudioCacheManager.createDataSourceFactory(context, sourceManager.audioClient())
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 15_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 1_000,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000
            )
            .setBackBuffer(15_000, true)
            .build()

        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean): AudioSink? {
                val sink = super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams) ?: return null
                return object : ForwardingAudioSink(sink) {
                    private var sampleRate = 0
                    private var frameSize = 0
                    private var streamOffsetUs = 0L
                    private var lastSampleEndUs = 0L
                    private var bufferGeneration = -1L
                    private var endReported = false
                    @Volatile private var epoch = 0L

                    private fun resetObservation() {
                        epoch++
                        renderedAudioEnd = null
                        lastSampleEndUs = 0L
                        bufferGeneration = -1L
                        endReported = false
                    }

                    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
                        sampleRate = inputFormat.sampleRate
                        frameSize = if (inputFormat.sampleMimeType == "audio/raw" && inputFormat.channelCount > 0)
                            runCatching { Util.getPcmFrameSize(inputFormat.pcmEncoding, inputFormat.channelCount) }
                                .getOrDefault(0).coerceAtLeast(0) else 0
                        super.configure(inputFormat, specifiedBufferSize, outputChannels)
                    }

                    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
                        if (streamOffsetUs != outputStreamOffsetUs) resetObservation()
                        streamOffsetUs = outputStreamOffsetUs
                        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
                    }

                    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
                        if (frameSize > 0 && sampleRate > 0 && buffer.hasRemaining()) {
                            if (bufferGeneration < 0) bufferGeneration = mediaGeneration
                            val durationUs = (buffer.remaining().toLong() / frameSize) * 1_000_000 / sampleRate
                            lastSampleEndUs = maxOf(lastSampleEndUs, presentationTimeUs - streamOffsetUs + durationUs)
                        }
                        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
                    }

                    override fun playToEndOfStream() {
                        super.playToEndOfStream()
                        if (endReported || frameSize <= 0 || sampleRate <= 0) return
                        endReported = true
                        val observedEpoch = epoch
                        val generation = bufferGeneration.takeIf { it >= 0 } ?: mediaGeneration
                        val noSamples = lastSampleEndUs <= 0
                        val actualEndMs = (lastSampleEndUs / 1000).coerceAtLeast(1)
                        // Publish before STATE_ENDED can trigger a seek/repeat and clear the sink.
                        renderedAudioEnd = RenderedAudioEnd(generation, actualEndMs, noSamples)
                        scope.launch(Dispatchers.Main) {
                            // Seeking explicitly to the end can produce EOS without another sample.
                            val soughtToEnd = noSamples && resolvedExpectedDurationMs > 0 &&
                                requestedStartPositionMs >= resolvedExpectedDurationMs
                            if (observedEpoch == epoch && generation == mediaGeneration &&
                                !soughtToEnd && _uiState.value.phase !in listOf(PlaybackPhase.RESOLVING, PlaybackPhase.ERROR))
                                rejectIncompleteStream(actualEndMs)
                        }
                    }

                    override fun flush() { resetObservation(); super.flush() }
                    override fun reset() { resetObservation(); sampleRate = 0; frameSize = 0; super.reset() }
                }
            }
        }
        return ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .setUsage(C.USAGE_MEDIA)
                        .build(),
                    true // handle audio focus automatically
                )
                setHandleAudioBecomingNoisy(true)
                setWakeMode(C.WAKE_MODE_NETWORK)
                setPlaybackParameters(androidx.media3.common.PlaybackParameters(_playbackSpeed.value))
                repeatMode = currentRepeatMode()
                addListener(playerListener)
                addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                    override fun onAudioPositionAdvancing(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        playoutStartSystemTimeMs: Long) { PlaybackDiagnostics.audioOutput() }
                    override fun onAudioSessionIdChanged(
                        eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                        audioSessionId: Int
                    ) {
                        audioEffects.attachToSession(audioSessionId)
                    }
                })
                if (audioSessionId > 0) audioEffects.attachToSession(audioSessionId)
            }
    }

    private val _currentTrack = MutableStateFlow<Track?>(null)
    val currentTrack: StateFlow<Track?> = _currentTrack.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _currentPositionMs = MutableStateFlow(0L)
    val currentPositionMs: StateFlow<Long> = _currentPositionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val _playbackMode = MutableStateFlow(PlaybackMode.SEQUENTIAL)
    val playbackMode: StateFlow<PlaybackMode> = _playbackMode.asStateFlow()

    private val _queue = MutableStateFlow<List<Track>>(emptyList())
    val queue: StateFlow<List<Track>> = _queue.asStateFlow()

    private val _currentIndex = MutableStateFlow(-1)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    // Audio Effects & Playback Speed
    val audioEffects = AudioEffectController()
    private val _playbackSpeed = MutableStateFlow(1.0f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        _playbackSpeed.value = clamped
        playerInstance?.setPlaybackParameters(androidx.media3.common.PlaybackParameters(clamped))
        scope.launch { userPreferences.setPlaybackSpeed(clamped) }
    }

    fun setEqEnabled(enabled: Boolean) {
        audioEffects.setEnabled(enabled)
        scope.launch { userPreferences.setEqEnabled(enabled) }
    }

    fun selectEqPreset(preset: EqPreset) {
        audioEffects.selectPreset(preset)
        scope.launch {
            userPreferences.setEqPreset(preset.id)
            if (preset != EqPreset.CUSTOM) userPreferences.setEqEnabled(true)
        }
    }

    fun setEqBandLevel(index: Int, levelMb: Int) {
        audioEffects.setBandLevel(index, levelMb)
        val levels = audioEffects.state.value.bands.map { it.levelMb }
        scope.launch {
            userPreferences.setEqPreset(EqPreset.CUSTOM.id)
            userPreferences.setEqBandLevels(levels)
            userPreferences.setEqEnabled(true)
        }
    }

    fun setBassBoostStrength(strength: Int) {
        val clamped = strength.coerceIn(0, 1000)
        audioEffects.setBassBoost(clamped)
        scope.launch { userPreferences.setBassBoostStrength(clamped) }
    }

    // Sleep Timer
    private val _sleepTimerRemainingMs = MutableStateFlow<Long?>(null)
    val sleepTimerRemainingMs: StateFlow<Long?> = _sleepTimerRemainingMs.asStateFlow()
    private var sleepTimerJob: Job? = null
    private var stopAfterState by androidx.compose.runtime.mutableStateOf(false)
    var stopAfterCurrentTrack: Boolean
        get() = stopAfterState
        set(value) {
            stopAfterState = value
            playerInstance?.repeatMode = currentRepeatMode()
        }

    // Shuffle history and round tracking
    // Periodic progress saver
    private var progressTickerJob: Job? = null
    private var snapshotSaverJob: Job? = null
    private var consecutiveFailures = 0
    private var automaticTrack = false
    private var skipJob: Job? = null
    private var recoveryJob: Job? = null
    private var stallMonitorJob: Job? = null
    private var streamRecoveryAttempts = 0
    private var uiVisible = false
    fun setUiVisible(visible: Boolean) {
        uiVisible = visible
        if (visible && playerInstance?.playbackState == Player.STATE_READY)
            _currentPositionMs.value = playerInstance!!.currentPosition.coerceAtLeast(0)
    }

    init {
        startSnapshotWriter()
        scope.launch {
            userPreferences.shuffleWeights.collect { weights ->
                if (queueModel.setShuffleWeights(weights)) _shuffleWeightsRevision.value++
            }
        }
        scope.launch {
            userPreferences.playbackSpeed.collect { speed ->
                _playbackSpeed.value = speed
                playerInstance?.setPlaybackParameters(androidx.media3.common.PlaybackParameters(speed))
            }
        }
        scope.launch {
            kotlinx.coroutines.flow.combine(
                userPreferences.eqEnabled,
                userPreferences.eqPreset,
                userPreferences.eqBandLevels,
                userPreferences.bassBoostStrength
            ) { enabled, preset, bands, bass ->
                Triple(enabled, preset, bands to bass)
            }.collect { (enabled, preset, pair) ->
                audioEffects.applySaved(enabled, preset, pair.first, pair.second)
            }
        }
        restoreSnapshot()
    }

    private val playerListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val remote = mediaItem?.localConfiguration?.uri?.scheme in listOf("http", "https")
            playerInstance?.setWakeMode(if (remote) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL)
            if (!remote) stallMonitorJob?.cancel()
            else if (_playRequested.value && _uiState.value.phase != PlaybackPhase.RESOLVING) startStallMonitor(requestGeneration)
        }
        override fun onIsPlayingChanged(playing: Boolean) {
            _isPlaying.value = playing
            if (playing) PlaybackDiagnostics.playing()
            if (playing) startProgressTicker()
            else {
                if (playerInstance?.playbackState == Player.STATE_READY) _currentPositionMs.value = player.currentPosition.coerceAtLeast(0)
                progressTickerJob?.cancel()
                snapshotSaverJob?.cancel()
            }
            if (playing) _currentTrack.value?.let { track -> scope.launch { userPreferences.recordPlayed(track.id) } }
            saveSnapshot()
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (_uiState.value.phase in listOf(PlaybackPhase.ERROR, PlaybackPhase.CHOOSE_VERSION, PlaybackPhase.RESOLVING)) return
            // isPlaying also becomes false while buffering or temporarily losing audio focus.
            // Only a cleared play request represents a pause; keep the service alive while waiting.
            val phase = when {
                player.playbackState == Player.STATE_BUFFERING && _playRequested.value -> PlaybackPhase.BUFFERING
                player.isPlaying -> PlaybackPhase.PLAYING
                _playRequested.value && player.playbackState == Player.STATE_READY -> PlaybackPhase.READY
                _currentTrack.value != null -> PlaybackPhase.PAUSED
                else -> PlaybackPhase.IDLE
            }
            _uiState.value = _uiState.value.copy(phase = phase)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (_uiState.value.phase != PlaybackPhase.RESOLVING) _playRequested.value = playWhenReady
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_BUFFERING) PlaybackDiagnostics.buffering()
            if (state == Player.STATE_READY) {
                PlaybackDiagnostics.bufferEnded()
                if (rejectIncompleteStream(player.duration)) return
                _durationMs.value = player.duration.coerceAtLeast(0L)
                val format = player.audioFormat
                val mime = format?.sampleMimeType.orEmpty()
                val header = format?.initializationData?.firstNotNullOfOrNull { AudioFormatProbe.detect(it) } ?: resolvedAudioInfo
                val bits = header?.bitDepth ?: when (format?.pcmEncoding) {
                    C.ENCODING_PCM_16BIT -> 16; C.ENCODING_PCM_24BIT -> 24; C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 32
                    C.ENCODING_PCM_8BIT -> 8; else -> null
                }
                val info = AudioInfo.fromMime(mime, header, bits,
                    format?.sampleRate?.takeIf { it > 0 } ?: header?.sampleRate,
                    format?.channelCount?.takeIf { it > 0 } ?: header?.channels,
                    format?.averageBitrate?.takeIf { it > 0 }?.toLong() ?: header?.bitrate)
                resolvedAudioInfo = info
                resolvedAssetId?.let { id -> scope.launch(Dispatchers.IO) { localAssetDao.updateAudioInfo(id, info.encode()) } }
                val failure = info.qualityFailure(_uiState.value.requestedQuality)
                _uiState.value = _uiState.value.copy(phase = if (player.playWhenReady) PlaybackPhase.PLAYING else PlaybackPhase.READY,
                    actualQuality = info.label, message = info.qualityNotice(_uiState.value.requestedQuality))
                if (failure != null) {
                    failCurrentTrack("$failure，请更换音质或音源")
                    player.stop()
                }
            } else if (state == Player.STATE_BUFFERING && _uiState.value.phase != PlaybackPhase.RESOLVING) {
                _uiState.value = _uiState.value.copy(phase = PlaybackPhase.BUFFERING)
            } else if (state == Player.STATE_ENDED) {
                if (_uiState.value.phase in listOf(PlaybackPhase.ERROR, PlaybackPhase.RESOLVING)) return
                // Some containers retain a full-length header even when the samples end early.
                // An early EOF must not be treated as successful completion of the recording.
                val samples = renderedAudioEnd?.takeIf { it.generation == mediaGeneration }
                    ?.takeUnless { it.noSamples && requestedStartPositionMs >= resolvedExpectedDurationMs }
                if (rejectIncompleteStream(samples?.positionMs ?: player.currentPosition.coerceAtLeast(1))) return
                handleTrackEnded()
            }
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            // Errors queued by a replaced/stopped stream must not overwrite the new resolution.
            if (_uiState.value.phase == PlaybackPhase.RESOLVING) return
            handlePlaybackFailure(error)
        }
    }

    private fun rejectIncompleteStream(actualDurationMs: Long): Boolean {
        if (rejectedGeneration == mediaGeneration) return true
        if (resolvedExpectedDurationMs <= 0 ||
            playerInstance?.currentMediaItem?.localConfiguration?.uri?.scheme !in listOf("http", "https")) return false
        val failure = AudioCompleteness.failure(resolvedExpectedDurationMs, actualDurationMs) ?: return false
        rejectedGeneration = mediaGeneration
        invalidateCachedUrlForTrack(_currentTrack.value, _uiState.value.requestedQuality)
        PlaybackDiagnostics.failed("IncompleteAudio")
        invalidateAudioCacheProbes()
        stallMonitorJob?.cancel()
        _isPlaying.value = false
        _durationMs.value = resolvedExpectedDurationMs
        failCurrentTrack(failure)
        playerInstance?.stop()
        resolvedCacheKey?.let { key ->
            cacheInvalidation = scope.async(Dispatchers.IO) {
                AudioCacheManager.invalidateIncompleteAudioCache(context, key)
            }
        }
        return true
    }

    private fun handlePlaybackFailure(error: androidx.media3.common.PlaybackException) {
        PlaybackDiagnostics.bufferEnded()
        invalidateAudioCacheProbes()
        Log.e("PlaybackCoordinator", "ExoPlayer playback error: ${error.errorCodeName}", error)
        _isPlaying.value = false
        if (recoverStream(error)) return
        failCurrentTrack("无法播放这首歌，请检查网络、文件授权或切换音源后重试")
    }

    private fun startStallMonitor(generation: Long) {
        stallMonitorJob?.cancel()
        if (playerInstance?.currentMediaItem?.localConfiguration?.uri?.scheme !in listOf("http", "https")) return
        stallMonitorJob = scope.launch {
            val monitor = PlaybackStallMonitor()
            while (isActive && generation == requestGeneration) {
                val current = playerInstance ?: break
                val buffering = current.playbackState == Player.STATE_BUFFERING
                val active = _playRequested.value &&
                    current.currentMediaItem?.localConfiguration?.uri?.scheme in listOf("http", "https") &&
                    current.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
                    (buffering || current.isPlaying) &&
                    _uiState.value.phase !in listOf(PlaybackPhase.RESOLVING, PlaybackPhase.ERROR)
                if (monitor.stalled(SystemClock.elapsedRealtime(), active, buffering,
                        current.currentPosition, current.bufferedPosition)) {
                    handlePlaybackFailure(androidx.media3.common.PlaybackException(
                        "音频连接长时间没有播放进展", null,
                        androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
                    current.stop()
                    break
                }
                delay(500)
            }
        }
    }

    private fun recoverStream(error: androidx.media3.common.PlaybackException): Boolean {
        val track = _currentTrack.value ?: return false
        val remote = playerInstance?.currentMediaItem?.localConfiguration?.uri?.scheme in listOf("http", "https")
        if (!remote || !_playRequested.value || streamRecoveryAttempts >= 2 || !isRecoverableStreamError(error)) return false
        val attempt = ++streamRecoveryAttempts
        val generation = requestGeneration
        val position = playerInstance?.currentPosition?.coerceAtLeast(0) ?: _currentPositionMs.value
        val quality = _uiState.value.requestedQuality
        _currentPositionMs.value = position
        invalidateCachedUrlForTrack(track, quality)
        _uiState.value = _uiState.value.copy(phase = PlaybackPhase.RESOLVING, message = "播放连接中断，正在重新连接")
        recoveryJob?.cancel()
        recoveryJob = scope.launch {
            delay(attempt * 1000L)
            if (generation == requestGeneration && _playRequested.value) {
                playTrack(track, startPosition = position, automatic = automaticTrack, requestedQuality = quality, recovering = true)
            }
        }
        return true
    }

    private fun startProgressTicker() {
        progressTickerJob?.cancel()
        progressTickerJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                try {
                    if (_isPlaying.value) {
                        _currentPositionMs.value = player.currentPosition.coerceAtLeast(0L)
                        _durationMs.value = player.duration.coerceAtLeast(0L)
                        if (_currentPositionMs.value >= 1000) consecutiveFailures = 0
                        val dur = _durationMs.value
                        val pos = _currentPositionMs.value
                        if ((dur > 25_000L && dur - pos in 1..25_000L) || (dur in 1..25_000L && pos > 1_000L)) {
                            maybePreloadNextTrack()
                        }
                    }
                } catch (e: Exception) {
                    Log.w("PlaybackCoordinator", "Error updating progress ticker: ${e.message}")
                }
                delay(if (uiVisible) 200 else 1000)
            }
        }

        snapshotSaverJob?.cancel()
        snapshotSaverJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(5000)
                try {
                    if (_isPlaying.value) {
                        saveSnapshot()
                    }
                } catch (e: Exception) {
                    Log.w("PlaybackCoordinator", "Error in snapshot saver loop: ${e.message}")
                }
            }
        }
    }

    fun setPlaybackMode(mode: PlaybackMode) {
        if (_playbackMode.value == mode) return
        clearPreload()
        _playbackMode.value = mode
        playerInstance?.repeatMode = currentRepeatMode()
        if (mode == PlaybackMode.SHUFFLE) {
            queueModel.resetShuffle(clearHistory = true)
        }
        saveSnapshot()
    }

    private fun currentRepeatMode(): Int =
        // Native repeat can hide renderer EOS behind a container's overstated duration.
        // Validated remote QQ tracks repeat through handleTrackEnded after sample validation.
        if (_playbackMode.value == PlaybackMode.SINGLE_LOOP && !stopAfterCurrentTrack && resolvedExpectedDurationMs <= 0)
            Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF

    fun togglePlaybackMode(): PlaybackMode {
        val next = when (_playbackMode.value) {
            PlaybackMode.SEQUENTIAL -> PlaybackMode.LIST_LOOP
            PlaybackMode.LIST_LOOP -> PlaybackMode.SINGLE_LOOP
            PlaybackMode.SINGLE_LOOP -> PlaybackMode.SHUFFLE
            PlaybackMode.SHUFFLE -> PlaybackMode.SEQUENTIAL
        }
        setPlaybackMode(next)
        return next
    }

    private suspend fun ensureTracksPersisted(tracks: List<Track>): Map<String, Track> =
        tracks.associate { it.id to database.ensureTrackIdentity(it) }

    private fun applyCanonicalTracks(mapping: Map<String, Track>) {
        if (queueModel.canonicalize(mapping)) {
            publishQueue()
            _currentTrack.value = queueModel.current?.track
            saveSnapshot()
        }
    }

    fun setQueueAndPlay(tracks: List<Track>, startIndex: Int = 0) {
        if (tracks.isEmpty()) { return }
        restoringJob?.cancel()
        _restored.value = true
        clearPreload()
        queueModel.replace(tracks, startIndex.coerceIn(tracks.indices))
        publishQueue()
        playTrack(queueModel.current!!.track)
        persistQueue()
    }

    private fun publishQueue() {
        _queueEntries.value = queueModel.entries
        _queue.value = queueModel.entries.map { it.track }
        _currentIndex.value = queueModel.currentIndex
    }

    private fun persistQueue() = saveSnapshot()

    fun playQueueItem(index: Int, position: Long = 0L, autoPlay: Boolean = true) {
        restoringJob?.cancel()
        _restored.value = true
        val track = queueModel.select(index) ?: return
        publishQueue()
        playTrack(track, startPosition = position, autoPlay = autoPlay)
    }

    fun playNext(track: Track) {
        restoringJob?.cancel()
        _restored.value = true
        queueModel.insert(track, if (queueModel.currentIndex >= 0) queueModel.currentIndex + 1 else queueModel.entries.size)
        publishQueue()
        persistQueue()
    }

    fun addToQueue(track: Track) = addTracksToQueue(listOf(track))

    fun addTracksToQueue(tracks: List<Track>) {
        restoringJob?.cancel()
        _restored.value = true
        if (tracks.isEmpty()) return
        queueModel.insertAll(tracks)
        publishQueue()
        persistQueue()
    }

    fun removeQueueItem(index: Int) {
        restoringJob?.cancel()
        _restored.value = true
        clearPreload()
        if (index !in _queue.value.indices) return
        val cur = _currentIndex.value
        queueModel.remove(index)
        publishQueue()
        if (_queue.value.isEmpty()) {
            requestJob?.cancel()
            recoveryJob?.cancel()
            requestGeneration++
            mediaGeneration++
            _playRequested.value = false
            player.stop()
            _currentTrack.value = null
            _uiState.value = PlaybackUiState()
        } else if (index == cur) {
            playTrack(queueModel.current!!.track)
        }
        persistQueue()
    }

    fun removeTrackFromQueue(trackId: String) {
        val currentList = _queue.value
        val indices = currentList.mapIndexedNotNull { idx, t -> if (t.id == trackId) idx else null }.reversed()
        for (idx in indices) {
            removeQueueItem(idx)
        }
    }

    fun clearQueue() {
        clearedQueue = ClearedQueue(queueModel.snapshot(), _currentPositionMs.value, _isPlaying.value || _playRequested.value)
        requestJob?.cancel()
        recoveryJob?.cancel()
        skipJob?.cancel()
        restoringJob?.cancel()
        _restored.value = true
        clearPreload()
        requestGeneration++
        mediaGeneration++
        _playRequested.value = false
        player.stop()
        queueModel.clear()
        publishQueue()
        _currentTrack.value = null
        _uiState.value = PlaybackUiState()
        persistQueue()
    }

    fun undoClearQueue() {
        val saved = clearedQueue ?: return
        clearedQueue = null
        queueModel.restore(saved.queue)
        publishQueue()
        queueModel.current?.track?.let { playTrack(it, startPosition = saved.position, autoPlay = saved.playing) }
        persistQueue()
    }

    fun moveQueueItem(from: Int, to: Int) {
        clearPreload()
        queueModel.move(from, to)
        publishQueue()
        persistQueue()
    }

    fun reorderQueue(order: List<Long>, expected: List<Long>): Boolean {
        if (!queueModel.reorder(order, expected)) return false
        clearPreload()
        publishQueue()
        persistQueue()
        return true
    }

    fun retryCurrent() { _currentTrack.value?.let { playTrack(it, startPosition = _currentPositionMs.value, requestedQuality = _uiState.value.requestedQuality) } }
    fun sourcePlatformForCurrent(): String? {
        if (_uiState.value.phase !in listOf(PlaybackPhase.ERROR, PlaybackPhase.RESOLVING, PlaybackPhase.CHOOSE_VERSION) &&
            playerInstance?.currentMediaItem?.localConfiguration?.uri?.scheme in listOf("file", "content")) return null
        return _currentTrack.value?.platform
    }
    fun retryAfterSourceChange(expectedEntryId: Long?) {
        clearPreload()
        if (sourcePlatformForCurrent() == null) return
        val track = _currentTrack.value ?: return
        if (queueModel.current?.id != expectedEntryId) return
        val generation = requestGeneration
        scope.launch {
            try {
                val quality = _uiState.value.requestedQuality ?: userPreferences.defaultOnlineQuality.first().value
                val supported = track.platform?.let { sourceManager.supportedQualities(it) }.orEmpty()
                if (generation != requestGeneration || queueModel.current?.id != expectedEntryId) return@launch
                if (track.platform != null && quality !in supported) {
                    pause()
                    _uiState.value = _uiState.value.copy(phase = PlaybackPhase.ERROR,
                        message = "新音源不支持当前音质，请选择可用音质后重试")
                } else playTrack(track, startPosition = _currentPositionMs.value, autoPlay = _playRequested.value, requestedQuality = quality)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == requestGeneration) _uiState.value = _uiState.value.copy(message = e.message ?: "音源读取失败，请重试") }
        }
    }
    fun changeQuality(quality: String) {
        val track = _currentTrack.value ?: return
        val position = playerInstance?.takeIf { it.playbackState == Player.STATE_READY }?.currentPosition ?: _currentPositionMs.value
        playTrack(track, startPosition = position, autoPlay = _playRequested.value, requestedQuality = quality)
    }
    fun addOrPlayTrack(track: Track) {
        val index = _queue.value.indexOfFirst { it.id == track.id }
        if (index >= 0) playQueueItem(index)
        else if (_queue.value.isEmpty()) setQueueAndPlay(listOf(track))
        else {
            val next = queueModel.insert(track, (_currentIndex.value + 1).coerceAtLeast(0))
            playQueueItem(next)
            persistQueue()
        }
    }
    fun dismissVersionCandidates() { _versionCandidates.value = emptyList() }
    fun confirmVersion(item: SearchSongItem) {
        replaceCurrentTrack(item.toTrack())
    }

    fun replaceCurrentTrack(track: Track) {
        queueModel.replaceCurrent(track)
        publishQueue()
        _versionCandidates.value = emptyList()
        playTrack(track)
        persistQueue()
    }
    fun refreshTrackMetadata(track: Track) {
        queueModel.refreshTrack(track)
        publishQueue()
        if (_currentTrack.value?.id == track.id) {
            pause()
            playerInstance?.stop()
            _currentTrack.value = track
            _durationMs.value = track.durationMs
            _uiState.value = PlaybackUiState(PlaybackPhase.PAUSED)
        }
        persistQueue()
    }

    suspend fun clearPlaybackCache() {
        val track = _currentTrack.value
        val snapshot = withContext(Dispatchers.Main) {
            val pos = playerInstance?.currentPosition ?: _currentPositionMs.value
            val resume = playerInstance?.playWhenReady ?: false
            playerInstance?.stop()
            pos to resume
        }
        withContext(Dispatchers.IO) { AudioCacheManager.clear(context) }
        if (track != null) {
            withContext(Dispatchers.Main) {
                playTrack(track, startPosition = snapshot.first, autoPlay = snapshot.second)
            }
        }
    }

    fun playOrPause() {
        if (_uiState.value.phase == PlaybackPhase.ERROR) { retryCurrent(); return }
        if (_playRequested.value) pause() else resume()
        saveSnapshot()
    }

    fun pause() {
        stallMonitorJob?.cancel()
        clearPreload()
        serviceStartJob?.cancel()
        serviceStartJob = null
        _playRequested.value = false
        requestJob?.cancel()
        requestGeneration++
        skipJob?.cancel()
        recoveryJob?.cancel()
        if (_uiState.value.phase == PlaybackPhase.RESOLVING) {
            _uiState.value = _uiState.value.copy(phase = PlaybackPhase.PAUSED, message = "已取消加载，点击播放可重试")
        }
        playerInstance?.pause()
        saveSnapshot()
    }

    fun resume() {
        playerInstance?.volume = 1f
        if (_uiState.value.phase == PlaybackPhase.RESOLVING) {
            val generation = requestGeneration
            _playRequested.value = true
            serviceStartJob?.cancel()
            serviceStartJob = scope.launch {
                try { ensurePlaybackService() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (generation == requestGeneration) onPlaybackServiceStartFailed(e)
                }
            }
            return
        }
        if (_currentTrack.value == null && _queue.value.isNotEmpty()) playQueueItem(_currentIndex.value.takeIf { it >= 0 } ?: 0)
        else if (_currentTrack.value == null) return
        else if (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) {
            _currentTrack.value?.let { playTrack(it, startPosition = if (player.playbackState == Player.STATE_ENDED) 0 else _currentPositionMs.value) }
        } else {
            _playRequested.value = true
            requestJob?.cancel()
            val generation = ++requestGeneration
            requestJob = scope.launch {
                try {
                    ensurePlaybackService()
                    ensureActive()
                    if (generation == requestGeneration && _playRequested.value) {
                        player.play()
                        startStallMonitor(generation)
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (generation == requestGeneration) onPlaybackServiceStartFailed(e)
                }
            }
        }
    }

    fun seekTo(positionMs: Long) {
        val duration = _durationMs.value
        val clamped = if (duration > 0L) positionMs.coerceIn(0L, duration) else positionMs.coerceAtLeast(0L)
        PlaybackDiagnostics.seeking()
        requestedStartPositionMs = clamped
        _currentPositionMs.value = clamped
        playerInstance?.takeIf { it.playbackState != Player.STATE_IDLE }?.seekTo(clamped)
        saveSnapshot()
    }

    private suspend fun ensurePlaybackService() {
        val ready = serviceStart?.takeUnless { it.isCompleted } ?: CompletableDeferred<Unit>().also {
            serviceStart = it
            startPlaybackService(it)
        }
        try {
            // Android 15+ rejects background audio focus requests until a foreground service exists.
            withTimeout(8_000) { ready.await() }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            ready.cancel()
            throw IllegalStateException("Playback service did not become ready", e)
        } finally {
            if (serviceStart === ready && ready.isCompleted) serviceStart = null
        }
    }

    private fun startPlaybackService(ready: CompletableDeferred<Unit>) {
        try {
            androidx.core.content.ContextCompat.startForegroundService(context,
                android.content.Intent(context, PlaybackService::class.java).setAction(PlaybackService.ACTION_START_PLAYBACK))
        } catch (e: Exception) { ready.completeExceptionally(e) }
    }

    internal fun onPlaybackServiceCreated(instance: Any) {
        playbackServiceInstance = instance
        playbackServiceRequestGeneration = requestGeneration
    }

    internal fun onPlaybackServiceReady() { serviceStart?.complete(Unit) }

    internal fun onPlaybackServiceReady(instance: Any) {
        if (playbackServiceInstance !== instance) return
        serviceStart?.complete(Unit)
    }

    internal fun onPlaybackServiceStartFailed(error: Exception, instance: Any? = null) {
        if (instance != null && playbackServiceInstance !== instance) return
        Log.w("PlaybackCoordinator", "无法启动后台播放服务", error)
        serviceStart?.completeExceptionally(error)
        requestJob?.cancel()
        recoveryJob?.cancel()
        requestGeneration++
        _playRequested.value = false
        playerInstance?.volume = 1f
        playerInstance?.pause()
        _uiState.value = _uiState.value.copy(phase = PlaybackPhase.ERROR, message = "后台播放服务暂时无法启动，请打开应用后重试")
        saveSnapshot()
    }

    fun previous() = previousInternal(false)
    fun previousQueueItem() = previousInternal(true)
    fun nextQueueIndex(): Int = queueModel.peekNext(_playbackMode.value) ?: C.INDEX_UNSET
    fun previousQueueIndex(): Int = queueModel.peekPrevious(_playbackMode.value) ?: C.INDEX_UNSET
    internal fun shuffleTimelineOrder(): List<Int> = queueModel.shuffleTimelineOrder()

    private fun previousInternal(forceTrack: Boolean) {
        // Smart Previous Rule: if progress > 3s, seek to 0. Else jump previous.
        if (!forceTrack && shouldRestartOnPrevious(_currentPositionMs.value)) {
            player.seekTo(0L)
            _currentPositionMs.value = 0L
            return
        }

        val q = _queue.value
        if (q.isEmpty()) { return }

        queueModel.previous(_playbackMode.value)?.let { index ->
            publishQueue()
            playTrack(q[index])
        }
    }

    fun next() = advanceNext(false)

    fun stopPlayback() {
        pause()
        playerInstance?.stop()
        _uiState.value = _uiState.value.copy(phase = PlaybackPhase.PAUSED)
    }

    private fun advanceNext(automatic: Boolean) {
        val q = _queue.value
        if (q.isEmpty()) { return }
        queueModel.next(_playbackMode.value)?.let { index ->
            publishQueue()
            playTrack(q[index], automatic = automatic)
        }
    }

    private fun handleTrackEnded() {
        if (stopAfterCurrentTrack) {
            pause()
            stopAfterCurrentTrack = false
            return
        }

        val q = _queue.value
        if (q.isEmpty()) { return }
        if (_playbackMode.value == PlaybackMode.SINGLE_LOOP && resolvedExpectedDurationMs > 0 &&
            player.currentMediaItem?.localConfiguration?.uri?.scheme in listOf("http", "https")) {
            // Completeness was checked against the renderer's EOS above. Keep the current URL
            // and cached recording usable when the source API is offline at the loop boundary.
            requestedStartPositionMs = 0L
            _currentPositionMs.value = 0L
            player.seekTo(0L)
            player.prepare()
            player.playWhenReady = _playRequested.value
            _uiState.value = _uiState.value.copy(phase = PlaybackPhase.BUFFERING)
            startStallMonitor(requestGeneration)
            saveSnapshot()
            return
        }
        val next = queueModel.next(_playbackMode.value, naturalEnd = true)
        if (next == null) pause() else {
            publishQueue()
            playTrack(q[next], automatic = true)
        }
    }

    private fun playTrack(track: Track, startPosition: Long = 0L, autoPlay: Boolean = true, automatic: Boolean = false,
        requestedQuality: String? = null, recovering: Boolean = false) {
        restoringJob?.cancel()
        requestJob?.cancel()
        skipJob?.cancel()
        recoveryJob?.cancel()
        if (!recovering) streamRecoveryAttempts = 0
        stallMonitorJob?.cancel()
        automaticTrack = automatic
        if (!automatic) { consecutiveFailures = 0 }
        val generation = ++requestGeneration
        mediaGeneration++
        renderedAudioEnd = null
        _currentTrack.value = track
        _currentPositionMs.value = startPosition
        requestedStartPositionMs = startPosition
        _durationMs.value = track.durationMs
        _versionCandidates.value = emptyList()
        resolvedAudioInfo = null; resolvedAssetId = null
        resolvedCacheKey = null
        resolvedExpectedDurationMs = 0L
        PlaybackDiagnostics.begin()
        _uiState.value = PlaybackUiState(PlaybackPhase.RESOLVING, requestedQuality = requestedQuality)
        _playRequested.value = autoPlay

        requestJob = scope.launch {
            try {
                // Player creation and reset can fail too (audio service/decoder/cache failures).
                // Keep them inside the same error boundary as resolution and preparation.
                val pendingInvalidation = cacheInvalidation
                try { pendingInvalidation?.await() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { Log.w("PlaybackCoordinator", "清理旧缓存失败，继续播放新歌曲", e) }
                finally {
                    // Cancellation of this request must not release an unfinished cache writer.
                    if (cacheInvalidation === pendingInvalidation && pendingInvalidation?.isCompleted == true)
                        cacheInvalidation = null
                }
                player.stop()
                player.playWhenReady = false
                player.volume = 1f
                var stageStart = SystemClock.elapsedRealtime()
                if (_playRequested.value) ensurePlaybackService()
                PlaybackDiagnostics.stage("service", SystemClock.elapsedRealtime() - stageStart)
                stageStart = SystemClock.elapsedRealtime()
                val mapping = withContext(Dispatchers.IO) { ensureTracksPersisted(listOf(track)) }
                PlaybackDiagnostics.stage("identity", SystemClock.elapsedRealtime() - stageStart)
                ensureActive()
                if (generation != requestGeneration) return@launch
                applyCanonicalTracks(mapping)
                val canonicalTrack = mapping.getValue(track.id)
                val currentEntryId = queueModel.current?.id
                val cachedPreload = if (!recovering && currentEntryId != null) {
                    preResolved?.takeIf {
                        it.entryId == currentEntryId &&
                            it.trackId == canonicalTrack.id &&
                            it.requestedQuality == requestedQuality &&
                            SystemClock.elapsedRealtime() - it.resolvedAtMs < 4 * 60_000L
                    }
                } else null
                val mediaUri = if (cachedPreload != null) {
                    preResolved = null
                    val m = cachedPreload.media
                    resolvedAudioInfo = m.audioInfo
                    resolvedAssetId = m.assetId
                    resolvedCacheKey = m.cacheKey
                    resolvedExpectedDurationMs = m.expectedDurationMs
                    if (m.resolvedQuality != null) {
                        _uiState.value = _uiState.value.copy(requestedQuality = m.resolvedQuality)
                    }
                    playerInstance?.repeatMode = currentRepeatMode()
                    m.uri
                } else try {
                    resolveTrackMediaUri(canonicalTrack, generation, requestedQuality, bypassCache = recovering)
                } catch (e: TimeoutCancellationException) {
                    ensureActive()
                    throw IllegalStateException("音源请求超时，请重试或更换音源", e)
                }
                ensureActive()
                if (generation != requestGeneration) { return@launch }
                val mediaItem = MediaItem.Builder()
                    .setUri(mediaUri)
                    .setCustomCacheKey(resolvedCacheKey)
                    .setMediaId(queueModel.current?.id?.toString() ?: track.id)
                    .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder()
                        .setTitle(track.title).setArtist(track.artist).setAlbumTitle(track.album)
                        .setArtworkUri(track.coverUri?.let { Uri.parse(it) }).build())
                    .build()

                // A controller can request play during a paused preparation.
                if (_playRequested.value && (!autoPlay || playbackServiceInstance == null)) ensurePlaybackService()
                player.repeatMode = currentRepeatMode()
                player.setMediaItem(mediaItem)
                player.prepare()
                player.seekTo(_currentPositionMs.value)
                player.playWhenReady = _playRequested.value
                _uiState.value = _uiState.value.copy(phase = PlaybackPhase.BUFFERING)
                startStallMonitor(generation)
            } catch (e: CancellationException) { throw e }
            catch (e: AlternativeVersionException) {
                if (generation == requestGeneration) {
                    _playRequested.value = false
                    _versionCandidates.value = e.candidates
                    _uiState.value = _uiState.value.copy(phase = PlaybackPhase.CHOOSE_VERSION, message = e.message)
                }
            } catch (e: Exception) {
                Log.e("PlaybackCoordinator", "Failed to play track: ${track.title}", e)
                if (generation == requestGeneration) {
                    PlaybackDiagnostics.failed(e.javaClass.simpleName)
                    failCurrentTrack(e.message ?: "无法获取歌曲，请重试或更换音源")
                    _isPlaying.value = false
                    runCatching { playerInstance?.stop() }
                }
            }
        }
        saveSnapshot()
    }

    private fun failCurrentTrack(message: String) {
        consecutiveFailures++
        if (!automaticTrack || _queue.value.size < 2 || consecutiveFailures >= 3 ||
            (_playbackMode.value == PlaybackMode.SEQUENTIAL && _currentIndex.value == _queue.value.lastIndex)) {
            _uiState.value = _uiState.value.copy(phase = PlaybackPhase.ERROR, message = message)
            _playRequested.value = false
            return
        }
        // The queue is still playing. Dropping foreground status during this delay makes the
        // next background service/audio-focus request fail on Android 15+ and some OEMs.
        _uiState.value = _uiState.value.copy(phase = PlaybackPhase.RESOLVING, message = "当前歌曲暂不可用，正在播放下一首")
        _playRequested.value = true
        val generation = requestGeneration
        skipJob = scope.launch {
            delay(1000)
            if (generation == requestGeneration && _playRequested.value) { advanceNext(true) }
        }
    }

    private fun maybePreloadNextTrack() {
        if (stopAfterCurrentTrack || _playbackMode.value == PlaybackMode.SINGLE_LOOP || !_isPlaying.value) return
        if (preloadJob?.isActive == true) return
        val nextIndex = queueModel.peekNext(_playbackMode.value) ?: return
        val nextEntry = queueModel.entries.getOrNull(nextIndex) ?: return
        if (nextEntry.id == queueModel.current?.id) return
        val existing = preResolved
        if (existing != null && existing.entryId == nextEntry.id &&
            SystemClock.elapsedRealtime() - existing.resolvedAtMs < 4 * 60_000L) return
        val entryId = nextEntry.id
        val track = nextEntry.track
        preloadJob = scope.launch(Dispatchers.IO) {
            try {
                val resolved = resolveMediaSilent(track, requestedQuality = null, bypassCache = false)
                preResolved = PreResolvedTrack(
                    entryId = entryId,
                    trackId = track.id,
                    requestedQuality = null,
                    media = resolved,
                    resolvedAtMs = SystemClock.elapsedRealtime()
                )
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Lookahead preload is best-effort; never interrupt active playback. */ }
        }
    }

    private suspend fun resolveTrackMediaUri(
        track: Track,
        generation: Long,
        requestedQuality: String?,
        bypassCache: Boolean = false
    ): Uri = withContext(Dispatchers.IO) {
        val resolved = resolveMediaSilent(track, requestedQuality, bypassCache)
        withContext(Dispatchers.Main) {
            if (generation == requestGeneration) {
                if (resolved.resolvedQuality != null) {
                    _uiState.value = _uiState.value.copy(requestedQuality = resolved.resolvedQuality)
                }
                resolvedAudioInfo = resolved.audioInfo
                resolvedAssetId = resolved.assetId
                resolvedCacheKey = resolved.cacheKey
                resolvedExpectedDurationMs = resolved.expectedDurationMs
                playerInstance?.repeatMode = currentRepeatMode()
            }
        }
        resolved.uri
    }

    private suspend fun resolveMediaSilent(
        track: Track,
        requestedQuality: String?,
        bypassCache: Boolean
    ): ResolvedMedia = withContext(Dispatchers.IO) {
        val ref = database.onlineRefDao().getByTrackId(track.id)
        val platform = ref?.platform ?: track.platform
            ?: if (track.id.startsWith("online_wy_")) "wy" else if (track.id.startsWith("online_tx_")) "tx" else null
        val songId = ref?.platformSongId ?: track.platformSongId
            ?: track.id.removePrefix("online_wy_").removePrefix("online_tx_")
        // Old downloads may have overwritten the track's duration with a preview's duration.
        // The catalog metadata still identifies the expected length of the original recording.
        val metadata = ref?.platformMetadataJson?.takeUnless { it.isBlank() || it == "{}" } ?: track.platformMetadataJson
        val expectedDuration = if (platform in setOf("tx", "wy"))
            AudioCompleteness.expectedDurationMs(platform!!, metadata, track.durationMs) else 0L
        // 1. Check local asset
        val packetStamps = context.getSharedPreferences("verified_qq_audio_stamps", Context.MODE_PRIVATE)
        val assets = localAssetDao.getAssetsForTrack(track.id)
        for (asset in rankAssets(assets, requestedQuality)) {
            val uri = Uri.parse(asset.uri)
            val access = checkAssetAccess(context, uri)
            if (!access.available) { localAssetDao.updateAvailability(asset.id, false, access.reason); continue }
            val checkDownloadedQq = platform == "tx" && asset.sourceType == "DOWNLOADED" && expectedDuration > 0
            val fileStamp = if (checkDownloadedQq) runCatching {
                val statSize = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                val modified = context.contentResolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns.DATE_MODIFIED), null, null, null)?.use {
                    if (it.moveToFirst()) it.getLong(0) else -1L
                } ?: -1L
                if (statSize > 0 && modified >= 0) "$statSize:$modified:$expectedDuration" else null
            }.getOrNull() else null
            val alreadyVerified = fileStamp != null && packetStamps.getString(asset.uri, null) == fileStamp
            val inspected = if (checkDownloadedQq && !alreadyVerified) try {
                AndroidAudioProbe.inspect(context, uri, validatePackets = true)
            }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    localAssetDao.updateAvailability(asset.id, false, "下载音频不完整或无法读取，请重新下载")
                    requestIncompleteDownloadRepair(track.id, asset.id)
                    continue
                } else null
            if (inspected != null) {
                val failure = AudioCompleteness.failure(expectedDuration, inspected.durationMs)
                if (failure != null) {
                    localAssetDao.updateAvailability(asset.id, false, "下载文件不完整，请重新下载：$failure")
                    requestIncompleteDownloadRepair(track.id, asset.id)
                    continue
                }
                if (fileStamp != null) packetStamps.edit().putString(asset.uri, fileStamp).apply()
            }
            val info = inspected?.info ?: AudioInfo.decode(asset.audioInfoJson) ?: try { AndroidAudioProbe.inspect(context, uri).info }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { localAssetDao.updateAvailability(asset.id, false, "音频信息无法读取"); continue }
            if (info.qualityFailure(requestedQuality) != null) continue
            localAssetDao.updateAudioInfo(asset.id, info.encode())
            return@withContext ResolvedMedia(
                uri = uri,
                cacheKey = null,
                expectedDurationMs = 0L,
                audioInfo = info,
                assetId = asset.id,
                resolvedQuality = null
            )
        }

        // 2. Check online ref and resolve
        if (platform != null && songId.isNotBlank()) {
            val quality = requestedQuality ?: userPreferences.defaultOnlineQuality.first().value
            var stageStart = SystemClock.elapsedRealtime()
            val resource = sourceManager.resolveMusicResource(platform, songId, quality, track.title, track.artist, bypassCache = bypassCache)
            PlaybackDiagnostics.stage("resolve", SystemClock.elapsedRealtime() - stageStart)
            stageStart = SystemClock.elapsedRealtime()
            val key = resolveAudioCacheKey(sourceManager.audioClient(), resource, platform, songId, quality, context)
            PlaybackDiagnostics.stage("cacheValidation", SystemClock.elapsedRealtime() - stageStart)
            return@withContext ResolvedMedia(
                uri = Uri.parse(resource.url),
                cacheKey = key,
                expectedDurationMs = expectedDuration,
                audioInfo = null,
                assetId = null,
                resolvedQuality = quality
            )
        }

        // Fallback to track localUri if present
        throw IllegalStateException("音频文件已移动或访问权限失效，请重新关联文件")
    }

    private fun requestIncompleteDownloadRepair(trackId: String, assetId: Long) {
        val repair = onIncompleteDownload ?: return
        // Repair has its own lifetime; online playback must continue while it is queued.
        scope.launch(Dispatchers.IO) {
            try { repair(trackId, assetId) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { Log.w("PlaybackCoordinator", "无法安排不完整下载修复", e) }
        }
    }

    private fun isAccessible(uri: Uri): Boolean = runCatching {
        if (uri.scheme == "file") java.io.File(uri.path.orEmpty()).isFile
        else context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
    }.getOrDefault(false)

    // Sleep Timer
    fun setSleepTimer(minutes: Int) {
        setSleepTimerDuration(minutes.coerceAtLeast(0) * 60_000L)
    }
    fun extendSleepTimer(extraMinutes: Int) {
        val current = _sleepTimerRemainingMs.value ?: 0L
        setSleepTimerDuration(current + extraMinutes.coerceAtLeast(1) * 60_000L)
    }
    internal fun setSleepTimerDuration(totalMs: Long) {
        sleepTimerJob?.cancel()
        playerInstance?.volume = 1f
        if (totalMs <= 0) {
            _sleepTimerRemainingMs.value = null
            return
        }

        sleepTimerJob = scope.launch {
            val deadline = SystemClock.elapsedRealtime() + totalMs
            val fadeWindowMs = if (totalMs >= 4_000L) 3_000L else 0L
            var remaining = totalMs
            while (remaining > 0) {
                _sleepTimerRemainingMs.value = remaining
                if (fadeWindowMs > 0L && remaining <= fadeWindowMs) {
                    val vol = (remaining.toFloat() / fadeWindowMs).coerceIn(0f, 1f)
                    playerInstance?.volume = vol
                    delay(minOf(150L, remaining))
                } else {
                    delay(minOf(1000L, remaining))
                }
                remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            }
            _sleepTimerRemainingMs.value = null
            pause()
            playerInstance?.volume = 1f
        }
    }

    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        _sleepTimerRemainingMs.value = null
        stopAfterCurrentTrack = false
        playerInstance?.volume = 1f
    }

    fun playQueueItemFromUi(index: Int) = playQueueItem(index)

    private fun saveSnapshot() {
        if (!_restored.value) return
        enqueueWrite(WriteRequest(queueModel.snapshot(), _currentPositionMs.value, _playbackMode.value))
    }

    private fun enqueueWrite(request: WriteRequest) {
        synchronized(writeLock) {
            pendingWrite = request
            request.completion?.let(writeCompletions::add)
        }
        writes.trySend(Unit)
    }

    suspend fun flushPersistence() = withContext(Dispatchers.Main) {
        val completion = CompletableDeferred<Unit>()
        enqueueWrite(WriteRequest(queueModel.snapshot(), _currentPositionMs.value, _playbackMode.value, completion))
        completion.await()
    }

    private fun startSnapshotWriter() {
        scope.launch(Dispatchers.IO) {
            var savedRevision = Long.MIN_VALUE
            for (signal in writes) {
                val batch = synchronized(writeLock) {
                    pendingWrite?.let { request ->
                        (request to writeCompletions.toList()).also { pendingWrite = null; writeCompletions.clear() }
                    }
                } ?: continue
                val (request, completions) = batch
                try {
                    var mapping = request.queue.entries.associate { it.track.id to it.track }
                    database.withTransaction {
                        if (savedRevision != request.queue.revision) {
                            mapping = ensureTracksPersisted(request.queue.entries.map { it.track }.distinctBy { it.id })
                            queueDao.clearQueue()
                            queueDao.insertQueueEntries(request.queue.entries.mapIndexed { index, entry ->
                                QueueEntryEntity(id = entry.id, trackId = mapping.getValue(entry.track.id).id, queueOrder = index)
                            })
                        }
                        if (request.queue.entries.isEmpty()) playbackDao.clearSnapshot()
                        else playbackDao.saveSnapshot(PlaybackSnapshotEntity(
                            currentTrackId = request.queue.entries.firstOrNull { it.id == request.queue.currentEntryId }?.track?.id?.let { mapping[it]?.id },
                            currentEntryId = request.queue.currentEntryId,
                            progressMs = request.position.coerceAtLeast(0),
                            playbackMode = request.mode.name,
                            shuffleOrderJson = gson.toJson(request.queue.shufflePool),
                            shuffleHistoryJson = gson.toJson(request.queue.shuffleHistory),
                            queueRevision = request.queue.revision
                        ))
                    }
                    savedRevision = request.queue.revision
                    withContext(Dispatchers.Main) { applyCanonicalTracks(mapping) }
                    completions.forEach { it.complete(Unit) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    completions.forEach { it.completeExceptionally(e) }
                    Log.e("PlaybackCoordinator", "保存队列与快照失败", e)
                }
            }
        }
    }

    private fun restoreSnapshot() {
        val generation = requestGeneration
        restoringJob = scope.launch(Dispatchers.IO) {
            try {
            val restored = database.withTransaction {
                val rows = queueDao.getEntriesSync()
                val ids = rows.map { it.trackId }.distinct()
                val tracks = ids.chunked(900).flatMap { trackDao.getTracksByIds(it) }.associateBy { it.id }
                val assets = ids.chunked(900).flatMap { localAssetDao.getAssetsForTracks(it) }.groupBy { it.trackId }
                val refs = ids.chunked(900).flatMap { database.onlineRefDao().getRefsForTracks(it) }.groupBy { it.trackId }
                val favorites = favoriteDao.getAllFavoriteTrackIds().first().toSet()
                val entries = rows.mapNotNull { row -> tracks[row.trackId]?.let {
                    PlaybackQueueEntry(row.id, it.toTrack(assets[it.id].orEmpty(), refs[it.id].orEmpty(), it.id in favorites))
                } }
                entries to playbackDao.getSnapshot()
            }
            val (entries, snapshot) = restored
            if (entries.isEmpty()) return@launch
            fun ids(value: String?) = runCatching {
                com.google.gson.JsonParser.parseString(value ?: "[]").asJsonArray.mapNotNull { runCatching { it.asLong }.getOrNull() }
            }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                ensureActive()
                if (generation != requestGeneration) return@withContext
                val current = snapshot?.currentEntryId ?: entries.firstOrNull { it.track.id == snapshot?.currentTrackId }?.id
                queueModel.restore(QueueSnapshot(entries, current, ids(snapshot?.shuffleOrderJson), ids(snapshot?.shuffleHistoryJson), 0))
                publishQueue()
                _playbackMode.value = runCatching { PlaybackMode.valueOf(snapshot?.playbackMode ?: "") }.getOrDefault(PlaybackMode.SEQUENTIAL)
                _currentTrack.value = queueModel.current?.track
                _currentPositionMs.value = snapshot?.progressMs?.coerceAtLeast(0) ?: 0
                _durationMs.value = _currentTrack.value?.durationMs ?: 0
                _playRequested.value = false
                _uiState.value = PlaybackUiState(PlaybackPhase.PAUSED)
                queueModel.current?.let { entry ->
                    // Revalidate QQ downloads on resume; older versions could publish previews.
                    // Imported files keep their normal paused preparation and local semantics.
                    val downloadedQq = entry.track.platform == "tx" && entry.track.sourceType == "DOWNLOADED"
                    entry.track.localUri?.takeUnless { downloadedQq }?.let { uri ->
                        player.setMediaItem(entry.toMediaItem().buildUpon().setUri(uri).build())
                        player.prepare()
                        player.seekTo(_currentPositionMs.value)
                        player.pause()
                    }
                }
            }
            } finally { _restored.value = true }
        }
    }

    fun onServiceDestroyed() {
        playbackServiceInstance = null
        releasePlaybackState()
    }

    internal fun onServiceDestroyed(instance: Any) {
        // stopService can disappear from the platform's service list before onDestroy runs.
        // A queued callback from that instance must not tear down a replacement or retry.
        if (playbackServiceInstance !== instance) return
        playbackServiceInstance = null
        val newRequest = _playRequested.value && _uiState.value.phase == PlaybackPhase.RESOLVING &&
            (serviceStart?.isCompleted == false || requestGeneration != playbackServiceRequestGeneration)
        if (newRequest) {
            val ready = serviceStart?.takeUnless { it.isCompleted } ?: CompletableDeferred<Unit>().also { serviceStart = it }
            startPlaybackService(ready)
            return
        }
        releasePlaybackState()
    }

    private fun releasePlaybackState() {
        stallMonitorJob?.cancel()
        clearPreload()
        serviceStartJob?.cancel()
        serviceStartJob = null
        serviceStart?.cancel(CancellationException("Playback service destroyed"))
        serviceStart = null
        sleepTimerJob?.cancel()
        _sleepTimerRemainingMs.value = null
        stopAfterState = false
        requestJob?.cancel()
        skipJob?.cancel()
        recoveryJob?.cancel()
        requestGeneration++
        mediaGeneration++
        _playRequested.value = false
        playerInstance?.let { current ->
            if (current.playbackState == Player.STATE_READY) _currentPositionMs.value = current.currentPosition.coerceAtLeast(0)
            saveSnapshot()
            current.removeListener(playerListener)
            current.release()
        }
        audioEffects.release()
        playerInstance = null
        _isPlaying.value = false
        progressTickerJob?.cancel()
        snapshotSaverJob?.cancel()
        if (_currentTrack.value != null && _uiState.value.phase !in listOf(PlaybackPhase.ERROR, PlaybackPhase.CHOOSE_VERSION)) {
            _uiState.value = _uiState.value.copy(phase = PlaybackPhase.PAUSED, message = null)
        }
    }
}
