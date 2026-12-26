package com.pickaudio.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.BitmapDrawable
import android.widget.RemoteViews
import coil.Coil
import coil.request.ImageRequest
import com.pickaudio.MainActivity
import com.pickaudio.PickAudioApplication
import com.pickaudio.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PickAudioWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        requestUpdate(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        if (action !in setOf(ACTION_PREV, ACTION_PLAY_PAUSE, ACTION_NEXT, ACTION_TOGGLE_FAV)) return
        val app = context.applicationContext as? PickAudioApplication ?: return
        val pending = goAsync()
        scope.launch {
            try {
                when (action) {
                    ACTION_PREV -> withContext(Dispatchers.Main) { app.playbackCoordinator.previous() }
                    ACTION_PLAY_PAUSE -> withContext(Dispatchers.Main) { app.playbackCoordinator.playOrPause() }
                    ACTION_NEXT -> withContext(Dispatchers.Main) { app.playbackCoordinator.next() }
                    ACTION_TOGGLE_FAV -> {
                        app.playbackCoordinator.currentTrack.value?.id?.let { id ->
                            app.playlistRepository.toggleFavorite(id)
                        }
                    }
                }
                updateInternal(context)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val ACTION_PREV = "com.pickaudio.widget.PREV"
        private const val ACTION_PLAY_PAUSE = "com.pickaudio.widget.PLAY_PAUSE"
        private const val ACTION_NEXT = "com.pickaudio.widget.NEXT"
        private const val ACTION_TOGGLE_FAV = "com.pickaudio.widget.TOGGLE_FAV"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun requestUpdate(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, PickAudioWidgetProvider::class.java))
            if (ids.isEmpty()) return
            scope.launch { updateInternal(context) }
        }

        private suspend fun updateInternal(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, PickAudioWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val app = context.applicationContext as? PickAudioApplication ?: return
            val track = app.playbackCoordinator.currentTrack.value
            val playing = app.playbackCoordinator.playRequested.value
            val isFav = if (track != null) {
                runCatching { app.playlistRepository.isFavoriteFlow(track.id).first() }.getOrDefault(false)
            } else false

            val views = RemoteViews(context.packageName, R.layout.widget_pickaudio)
            views.setTextViewText(R.id.widget_title, track?.title ?: context.getString(R.string.app_name))
            views.setTextViewText(R.id.widget_artist, track?.artist?.takeIf { it.isNotBlank() } ?: "点击打开播放器")
            views.setImageViewResource(R.id.widget_play_pause, if (playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play)
            views.setImageViewResource(R.id.widget_favorite, if (isFav) R.drawable.ic_widget_fav_filled else R.drawable.ic_widget_fav_border)

            val coverBitmap = track?.coverUri?.takeIf { it.isNotBlank() }?.let { uri ->
                runCatching {
                    val req = ImageRequest.Builder(context)
                        .data(uri)
                        .size(128)
                        .allowHardware(false)
                        .apply { if (uri.contains("qq.com")) addHeader("Referer", "https://y.qq.com/") }
                        .build()
                    (Coil.imageLoader(context).execute(req).drawable as? BitmapDrawable)?.bitmap
                }.getOrNull()
            }
            if (coverBitmap != null) {
                views.setImageViewBitmap(R.id.widget_cover, coverBitmap)
            } else {
                views.setImageViewResource(R.id.widget_cover, R.drawable.ic_widget_play)
            }

            val openIntent = PendingIntent.getActivity(
                context,
                3001,
                Intent(context, MainActivity::class.java).putExtra("open_player", true),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_cover, openIntent)
            views.setOnClickPendingIntent(R.id.widget_text_area, openIntent)
            views.setOnClickPendingIntent(R.id.widget_prev, actionIntent(context, 3002, ACTION_PREV))
            views.setOnClickPendingIntent(R.id.widget_play_pause, actionIntent(context, 3003, ACTION_PLAY_PAUSE))
            views.setOnClickPendingIntent(R.id.widget_next, actionIntent(context, 3004, ACTION_NEXT))
            views.setOnClickPendingIntent(R.id.widget_favorite, actionIntent(context, 3005, ACTION_TOGGLE_FAV))

            manager.updateAppWidget(ids, views)
        }

        private fun actionIntent(context: Context, requestCode: Int, action: String): PendingIntent {
            val intent = Intent(context, PickAudioWidgetProvider::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
