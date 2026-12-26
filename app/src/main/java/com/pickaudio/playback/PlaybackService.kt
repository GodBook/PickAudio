package com.pickaudio.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.app.PendingIntent
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.ForegroundServiceStartNotAllowedException
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import androidx.media3.common.Player
import androidx.media3.common.util.BitmapLoader
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import coil.Coil
import coil.request.ImageRequest
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.ListeningExecutorService
import com.google.common.util.concurrent.MoreExecutors
import com.pickaudio.PickAudioApplication
import com.pickaudio.MainActivity
import com.pickaudio.R
import com.pickaudio.data.model.PlaybackMode
import com.pickaudio.data.model.PlaybackPhase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackService : MediaSessionService() {
    private val instanceToken = Any()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var bitmapExecutor: ListeningExecutorService? = null
    private var mediaSession: MediaSession? = null
    private var sessionPlayer: QueueSessionPlayer? = null
    private lateinit var openPlayer: PendingIntent

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                val coordinator = (application as? PickAudioApplication)?.playbackCoordinator ?: return
                // ExoPlayer owns active playback pause via setHandleAudioBecomingNoisy(true).
                // Only intercept noisy events while still resolving before audio starts.
                if (coordinator.playRequested.value && coordinator.uiState.value.phase == PlaybackPhase.RESOLVING) {
                    coordinator.pause()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val app = application as PickAudioApplication
        app.playbackCoordinator.onPlaybackServiceCreated(instanceToken)
        // The service's token-bearing onDestroy owns coordinator cleanup. Releasing an old
        // MediaSession wrapper must never tear down a newer playback request.
        val player = QueueSessionPlayer(app.playbackCoordinator, onRelease = {}).also { sessionPlayer = it }

        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.playback_channel), NotificationManager.IMPORTANCE_LOW))
        val provider = DefaultMediaNotificationProvider.Builder(this).setNotificationId(NOTIFICATION_ID)
            .setChannelId(CHANNEL_ID).setChannelName(R.string.playback_channel).build()
        provider.setSmallIcon(R.drawable.ic_notification_music)
        setMediaNotificationProvider(provider)
        openPlayer = PendingIntent.getActivity(this, 2041, Intent(this, MainActivity::class.java).putExtra("open_player", true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val executor = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor { r ->
            Thread(r, "pickaudio-notif-artwork").apply { isDaemon = true }
        }).also { bitmapExecutor = it }
        val favoriteCmd = SessionCommand(CUSTOM_CMD_TOGGLE_FAVORITE, Bundle.EMPTY)
        val modeCmd = SessionCommand(CUSTOM_CMD_CYCLE_MODE, Bundle.EMPTY)
        val callback = object : MediaSession.Callback {
            override fun onConnect(
                session: MediaSession,
                controller: MediaSession.ControllerInfo
            ): MediaSession.ConnectionResult {
                val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                    .add(favoriteCmd)
                    .add(modeCmd)
                    .build()
                return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(commands)
                    .build()
            }

            override fun onCustomCommand(
                session: MediaSession,
                controller: MediaSession.ControllerInfo,
                customCommand: SessionCommand,
                args: Bundle
            ): ListenableFuture<SessionResult> {
                when (customCommand.customAction) {
                    CUSTOM_CMD_TOGGLE_FAVORITE -> {
                        app.playbackCoordinator.currentTrack.value?.id?.let { id ->
                            serviceScope.launch {
                                runCatching { app.playlistRepository.toggleFavorite(id) }
                            }
                        }
                    }
                    CUSTOM_CMD_CYCLE_MODE -> {
                        app.playbackCoordinator.togglePlaybackMode()
                    }
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
        }
        val session = MediaSession.Builder(this, player)
            .setSessionActivity(openPlayer)
            .setBitmapLoader(CoilBitmapLoader(this, executor))
            .setCallback(callback)
            .build()
            .also {
                mediaSession = it
                addSession(it)
            }
        serviceScope.launch {
            val favoriteFlow = app.playbackCoordinator.currentTrack
                .flatMapLatest { track ->
                    if (track == null) flowOf(false) else app.playlistRepository.isFavoriteFlow(track.id)
                }
                .distinctUntilChanged()
            combine(favoriteFlow, app.playbackCoordinator.playbackMode) { isFav, mode -> isFav to mode }
                .distinctUntilChanged()
                .collect { (isFav, mode) ->
                    val favButton = CommandButton.Builder()
                        .setDisplayName(if (isFav) "取消喜欢" else "加入我喜欢")
                        .setIconResId(if (isFav) R.drawable.ic_notif_favorite_filled else R.drawable.ic_notif_favorite_border)
                        .setSessionCommand(favoriteCmd)
                        .build()
                    val modeIcon = when (mode) {
                        PlaybackMode.SEQUENTIAL -> R.drawable.ic_notif_mode_sequential
                        PlaybackMode.LIST_LOOP -> R.drawable.ic_notif_mode_repeat
                        PlaybackMode.SINGLE_LOOP -> R.drawable.ic_notif_mode_repeat_one
                        PlaybackMode.SHUFFLE -> R.drawable.ic_notif_mode_shuffle
                    }
                    val modeButton = CommandButton.Builder()
                        .setDisplayName(mode.displayName)
                        .setIconResId(modeIcon)
                        .setSessionCommand(modeCmd)
                        .build()
                    session.setCustomLayout(listOf(favButton, modeButton))
                    com.pickaudio.widget.PickAudioWidgetProvider.requestUpdate(this@PlaybackService)
                }
        }
        serviceScope.launch {
            app.playbackCoordinator.playRequested.collect {
                com.pickaudio.widget.PickAudioWidgetProvider.requestUpdate(this@PlaybackService)
            }
        }
        setListener(object : MediaSessionService.Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                app.playbackCoordinator.onPlaybackServiceStartFailed(
                    ForegroundServiceStartNotAllowedException("Media notification could not enter foreground"), instanceToken)
            }
        })
        serviceScope.launch {
            combine(app.playbackCoordinator.playRequested, app.playbackCoordinator.uiState) { requested, state ->
                requested && state.phase in listOf(PlaybackPhase.RESOLVING, PlaybackPhase.BUFFERING, PlaybackPhase.PLAYING, PlaybackPhase.READY)
            }.distinctUntilChanged().collect { active ->
                // Only clean up an idle preparation notice here. Media3 owns the foreground state
                // for playable sessions, including buffering and temporary audio-focus suppression.
                if (!active && sessionPlayer?.playbackState == Player.STATE_IDLE) leaveForeground()
            }
        }

        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        try {
            ContextCompat.registerReceiver(
                this,
                becomingNoisyReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (e: Exception) {
            Log.w("PlaybackService", "Failed to register becomingNoisyReceiver: ${e.message}")
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A Media3 self-start can arrive after a pause has already removed foreground status.
        // Every foreground start must meet the platform deadline, including these queued intents.
        val coordinator = (application as PickAudioApplication).playbackCoordinator
        try {
            enterForegroundForStart()
            if (intent?.action == ACTION_START_PLAYBACK) coordinator.onPlaybackServiceReady(instanceToken)
        } catch (e: ForegroundServiceStartNotAllowedException) {
            coordinator.onPlaybackServiceStartFailed(e, instanceToken)
            stopSelfResult(startId)
            return START_NOT_STICKY
        } catch (e: SecurityException) {
            coordinator.onPlaybackServiceStartFailed(e, instanceToken)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val result = super.onStartCommand(intent, flags, startId)
        if (!coordinator.playRequested.value) leaveForeground()
        return result
    }

    private fun enterForegroundForStart() {
        // Reuse existing media controls. Calling Media3's notification update here would self-start
        // the service recursively; direct platform promotion does not schedule another start.
        val existing = getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.id == NOTIFICATION_ID }?.notification
        val notification = existing ?: NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_music).setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.playback_preparing)).setContentIntent(openPlayer)
            .setOngoing(true).setCategory(NotificationCompat.CATEGORY_TRANSPORT).build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val coordinator = (application as PickAudioApplication).playbackCoordinator
        // The bootstrap notification is foreground before Media3's controller finishes connecting.
        if (!coordinator.playRequested.value) super.onTaskRemoved(rootIntent)
    }

    private fun leaveForeground() {
        // An idle/cancelled resolution has no playable session to attach to the preparation notice.
        stopForeground(if (sessionPlayer?.playbackState == Player.STATE_IDLE) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
    }

    override fun onDestroy() {
        serviceScope.cancel()
        try {
            unregisterReceiver(becomingNoisyReceiver)
        } catch (e: Exception) {
            // ignore
        }
        mediaSession?.run {
            release()
            mediaSession = null
        }
        sessionPlayer?.close()
        sessionPlayer = null
        bitmapExecutor?.shutdownNow()
        bitmapExecutor = null
        (application as PickAudioApplication).playbackCoordinator.onServiceDestroyed(instanceToken)
        super.onDestroy()
    }

    private class CoilBitmapLoader(
        private val context: Context,
        private val executor: ListeningExecutorService
    ) : BitmapLoader {
        override fun supportsMimeType(mimeType: String): Boolean = mimeType.startsWith("image/")

        override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = executor.submit(Callable {
            BitmapFactory.decodeByteArray(data, 0, data.size) ?: throw IOException("无法解码封面图片")
        })

        override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> = executor.submit(Callable {
            val request = ImageRequest.Builder(context)
                .data(uri)
                .size(512)
                .allowHardware(false)
                .apply {
                    if (uri.host?.endsWith("qq.com") == true) {
                        addHeader("Referer", "https://y.qq.com/")
                    }
                }
                .build()
            val result = runBlocking { Coil.imageLoader(context).execute(request) }
            (result.drawable as? BitmapDrawable)?.bitmap ?: throw IOException("无法加载封面：$uri")
        })
    }

    companion object {
        internal const val ACTION_START_PLAYBACK = "com.pickaudio.action.START_PLAYBACK"
        private const val CUSTOM_CMD_TOGGLE_FAVORITE = "com.pickaudio.cmd.TOGGLE_FAVORITE"
        private const val CUSTOM_CMD_CYCLE_MODE = "com.pickaudio.cmd.CYCLE_MODE"
        private const val CHANNEL_ID = "pickaudio_playback"
        private const val NOTIFICATION_ID = 2041
    }
}
