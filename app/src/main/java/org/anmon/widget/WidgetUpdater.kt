package org.anmon.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.anmon.MainActivity
import org.anmon.R
import org.anmon.data.ArtworkCache
import org.anmon.data.ProceduralArtworkRenderer
import org.anmon.model.Track

/**
 * Synchronizes all placed Aura Music home-screen widgets (Large 4x2, Medium 4x1, Small 2x1, Tiny 1x1).
 *
 * **Battery & RAM Optimization**:
 * - Early-exits with zero coroutine or bitmap allocations if no Aura Music widgets are currently
 *   placed on the user's launcher.
 * - Uses a single shared IO coroutine scope and caches the last rounded widget thumbnail per track.
 * - Decodes compact [ArtworkCache.SizeBucket.THUMB] artwork instead of full-resolution covers.
 */
object WidgetUpdater {
    const val ACTION_PLAY_PAUSE = "org.anmon.auramusic.ACTION_PLAY_PAUSE"
    const val ACTION_PREV = "org.anmon.auramusic.ACTION_PREV"
    const val ACTION_NEXT = "org.anmon.auramusic.ACTION_NEXT"

    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var cachedWidgetTrackId: String? = null
    @Volatile
    private var cachedWidgetBitmap: Bitmap? = null

    fun updateAllWidgets(context: Context, track: Track?, isPlaying: Boolean) {
        val appContext = context.applicationContext
        val appWidgetManager = try {
            AppWidgetManager.getInstance(appContext)
        } catch (_: Throwable) {
            null
        } ?: return

        val largeIds = try { appWidgetManager.getAppWidgetIds(ComponentName(appContext, AuraMusicLargeWidget::class.java)) } catch (_: Throwable) { IntArray(0) }
        val mediumIds = try { appWidgetManager.getAppWidgetIds(ComponentName(appContext, AuraMusicMediumWidget::class.java)) } catch (_: Throwable) { IntArray(0) }
        val smallIds = try { appWidgetManager.getAppWidgetIds(ComponentName(appContext, AuraMusicSmallWidget::class.java)) } catch (_: Throwable) { IntArray(0) }
        val tinyIds = try { appWidgetManager.getAppWidgetIds(ComponentName(appContext, AuraMusicTinyWidget::class.java)) } catch (_: Throwable) { IntArray(0) }

        // Early exit with 0 allocations if the user has no Aura Music widgets placed
        if (largeIds.isEmpty() && mediumIds.isEmpty() && smallIds.isEmpty() && tinyIds.isEmpty()) {
            return
        }

        val needsArtwork = largeIds.isNotEmpty() || mediumIds.isNotEmpty() || smallIds.isNotEmpty()

        ioScope.launch {
            try {
                val artBitmap = if (needsArtwork) getArtworkBitmap(appContext, track) else null

                if (largeIds.isNotEmpty()) {
                    appWidgetManager.updateAppWidget(largeIds, buildLargeViews(appContext, track, isPlaying, artBitmap))
                }
                if (mediumIds.isNotEmpty()) {
                    appWidgetManager.updateAppWidget(mediumIds, buildMediumViews(appContext, track, isPlaying, artBitmap))
                }
                if (smallIds.isNotEmpty()) {
                    appWidgetManager.updateAppWidget(smallIds, buildSmallViews(appContext, isPlaying, artBitmap))
                }
                if (tinyIds.isNotEmpty()) {
                    appWidgetManager.updateAppWidget(tinyIds, buildTinyViews(appContext, isPlaying))
                }
            } catch (_: Throwable) {}
        }
    }

    private fun buildLargeViews(
        context: Context,
        track: Track?,
        isPlaying: Boolean,
        artBitmap: Bitmap?
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_large)
        views.setTextViewText(R.id.widget_title, track?.title ?: "No Track Playing")
        views.setTextViewText(R.id.widget_artist, track?.artist ?: "Aura Music")
        views.setTextViewText(R.id.widget_genre, track?.genre ?: "Offline Hi-Fi")

        if (artBitmap != null) {
            views.setImageViewBitmap(R.id.widget_album_art, artBitmap)
        } else {
            views.setImageViewResource(R.id.widget_album_art, R.drawable.ic_widget_placeholder)
        }

        val playPauseRes = if (isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
        views.setImageViewResource(R.id.widget_btn_play_pause, playPauseRes)

        views.setOnClickPendingIntent(R.id.widget_btn_play_pause, getActionPendingIntent(context, ACTION_PLAY_PAUSE, 101))
        views.setOnClickPendingIntent(R.id.widget_btn_prev, getActionPendingIntent(context, ACTION_PREV, 102))
        views.setOnClickPendingIntent(R.id.widget_btn_next, getActionPendingIntent(context, ACTION_NEXT, 103))
        views.setOnClickPendingIntent(R.id.widget_large_root, getLaunchAppPendingIntent(context))
        return views
    }

    private fun buildMediumViews(
        context: Context,
        track: Track?,
        isPlaying: Boolean,
        artBitmap: Bitmap?
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_medium)
        views.setTextViewText(R.id.widget_title, track?.title ?: "No Track Playing")
        views.setTextViewText(R.id.widget_artist, track?.artist ?: "Aura Music")

        if (artBitmap != null) {
            views.setImageViewBitmap(R.id.widget_album_art, artBitmap)
        } else {
            views.setImageViewResource(R.id.widget_album_art, R.drawable.ic_widget_placeholder)
        }

        val playPauseRes = if (isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
        views.setImageViewResource(R.id.widget_btn_play_pause, playPauseRes)

        views.setOnClickPendingIntent(R.id.widget_btn_play_pause, getActionPendingIntent(context, ACTION_PLAY_PAUSE, 201))
        views.setOnClickPendingIntent(R.id.widget_btn_prev, getActionPendingIntent(context, ACTION_PREV, 202))
        views.setOnClickPendingIntent(R.id.widget_btn_next, getActionPendingIntent(context, ACTION_NEXT, 203))
        views.setOnClickPendingIntent(R.id.widget_medium_root, getLaunchAppPendingIntent(context))
        return views
    }

    private fun buildSmallViews(
        context: Context,
        isPlaying: Boolean,
        artBitmap: Bitmap?
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_small)
        if (artBitmap != null) {
            views.setImageViewBitmap(R.id.widget_album_art, artBitmap)
        } else {
            views.setImageViewResource(R.id.widget_album_art, R.drawable.ic_widget_placeholder)
        }

        val playPauseRes = if (isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
        views.setImageViewResource(R.id.widget_btn_play_pause, playPauseRes)

        views.setOnClickPendingIntent(R.id.widget_btn_play_pause, getActionPendingIntent(context, ACTION_PLAY_PAUSE, 301))
        views.setOnClickPendingIntent(R.id.widget_small_root, getLaunchAppPendingIntent(context))
        return views
    }

    private fun buildTinyViews(context: Context, isPlaying: Boolean): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_tiny)
        val playPauseRes = if (isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
        views.setImageViewResource(R.id.widget_btn_play_pause, playPauseRes)
        views.setOnClickPendingIntent(R.id.widget_btn_play_pause, getActionPendingIntent(context, ACTION_PLAY_PAUSE, 401))
        return views
    }

    private fun getActionPendingIntent(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, WidgetActionReceiver::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun getLaunchAppPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private suspend fun getArtworkBitmap(context: Context, track: Track?): Bitmap? {
        if (track == null) return null
        if (cachedWidgetTrackId == track.id && cachedWidgetBitmap != null) {
            return cachedWidgetBitmap
        }
        val decoded = ArtworkCache.getArtworkBitmap(context, track, ArtworkCache.SizeBucket.THUMB)
        val resolved = if (decoded != null) {
            try {
                ProceduralArtworkRenderer.createRoundedBitmap(decoded, cornerRadiusPx = 24f)
            } catch (_: Exception) {
                decoded
            }
        } else {
            ProceduralArtworkRenderer.createProceduralBitmap(track, sizePx = 160, cornerRadiusPx = 24f)
        }
        cachedWidgetTrackId = track.id
        cachedWidgetBitmap = resolved
        return resolved
    }
}
