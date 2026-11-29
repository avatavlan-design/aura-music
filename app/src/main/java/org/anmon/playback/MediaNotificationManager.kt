package org.anmon.playback

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.anmon.MainActivity
import org.anmon.R
import org.anmon.data.ArtworkCache
import org.anmon.data.ProceduralArtworkRenderer
import org.anmon.model.Track
import org.anmon.widget.WidgetActionReceiver
import org.anmon.widget.WidgetUpdater

/**
 * Builds and updates the persistent media playback notification linked to [MediaPlaybackService]'s
 * [android.support.v4.media.session.MediaSessionCompat].
 *
 * Uses downsampled bitmaps from [ArtworkCache] and shared fallback art from
 * [ProceduralArtworkRenderer] to keep notification memory overhead low.
 */
object MediaNotificationManager {
    const val CHANNEL_ID = "aura_music_playback_channel"
    const val NOTIFICATION_ID = 2002

    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var cachedTrackId: String? = null
    @Volatile
    private var cachedArtworkBitmap: Bitmap? = null

    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Aura Music Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows offline music playback controls in notification center and lock screen"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    fun getCachedArtworkBitmap(track: Track): Bitmap? {
        if (cachedTrackId == track.id && cachedArtworkBitmap != null) {
            return cachedArtworkBitmap
        }
        return ArtworkCache.getCachedBitmap(track, ArtworkCache.SizeBucket.LARGE)
    }

    fun updateNotification(context: Context, track: Track?, isPlaying: Boolean) {
        if (track == null) {
            cancelNotification(context)
            return
        }

        val existingArt = getCachedArtworkBitmap(track)
        if (existingArt != null) {
            val notification = buildNotification(context, track, isPlaying, existingArt)
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, notification)
            return
        }

        val appContext = context.applicationContext
        ioScope.launch {
            try {
                val artBitmap = getArtworkBitmap(appContext, track)
                val notification = buildNotification(appContext, track, isPlaying, artBitmap)
                val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                manager.notify(NOTIFICATION_ID, notification)
            } catch (_: Throwable) {}
        }
    }

    fun buildNotification(
        context: Context,
        track: Track,
        isPlaying: Boolean,
        artBitmap: Bitmap?
    ): Notification {
        createNotificationChannel(context)

        val prevPendingIntent = PendingIntent.getBroadcast(
            context,
            501,
            Intent(context, WidgetActionReceiver::class.java).apply { action = WidgetUpdater.ACTION_PREV },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val playPausePendingIntent = PendingIntent.getBroadcast(
            context,
            502,
            Intent(context, WidgetActionReceiver::class.java).apply { action = WidgetUpdater.ACTION_PLAY_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val nextPendingIntent = PendingIntent.getBroadcast(
            context,
            503,
            Intent(context, WidgetActionReceiver::class.java).apply { action = WidgetUpdater.ACTION_NEXT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val appPendingIntent = PendingIntent.getActivity(
            context,
            500,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val playPauseIcon = if (isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play
        val playPauseTitle = if (isPlaying) "Pause" else "Play"

        val mediaStyle = androidx.media.app.NotificationCompat.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)

        MediaPlaybackService.currentSessionToken?.let { token ->
            mediaStyle.setMediaSession(token)
        }

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_widget_play)
            .setContentTitle(track.title)
            .setContentText(track.artist)
            .setSubText(track.album)
            .setContentIntent(appPendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setShowWhen(false)
            .setAutoCancel(false)
            .setOngoing(true)
            .addAction(R.drawable.ic_widget_prev, "Previous", prevPendingIntent)
            .addAction(playPauseIcon, playPauseTitle, playPausePendingIntent)
            .addAction(R.drawable.ic_widget_next, "Next", nextPendingIntent)
            .setStyle(mediaStyle)

        if (artBitmap != null) {
            builder.setLargeIcon(artBitmap)
        }

        return builder.build()
    }

    fun cancelNotification(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(NOTIFICATION_ID)
    }

    suspend fun getArtworkBitmap(context: Context, track: Track): Bitmap {
        getCachedArtworkBitmap(track)?.let { return it }

        val resolved = ArtworkCache.getArtworkBitmap(context, track, ArtworkCache.SizeBucket.LARGE)
            ?: createProceduralBitmap(track)
        cachedTrackId = track.id
        cachedArtworkBitmap = resolved
        return resolved
    }

    fun createProceduralBitmap(track: Track): Bitmap {
        return ProceduralArtworkRenderer.createProceduralBitmap(track, sizePx = 180, cornerRadiusPx = 24f)
    }
}
