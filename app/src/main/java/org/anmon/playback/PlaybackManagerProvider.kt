package org.anmon.playback

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-level singleton provider for [PlaybackManager], keeping UI screens,
 * [MediaPlaybackService], and home-screen widgets synchronized on a single ExoPlayer instance.
 *
 * Exposes two separate state streams to eliminate unnecessary Compose recompositions:
 * - [playbackState]: Structural state (track, play/pause, queue, shuffle/repeat, duration).
 * - [playbackPositionMs]: High-frequency playback position ticks consumed only by progress bars
 *   and the expanded Now Playing scrubber.
 */
object PlaybackManagerProvider {
    @Volatile
    private var instance: PlaybackManager? = null

    private val _sharedPlaybackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _sharedPlaybackState.asStateFlow()

    private val _sharedPlaybackPositionMs = MutableStateFlow(0L)
    val playbackPositionMs: StateFlow<Long> = _sharedPlaybackPositionMs.asStateFlow()

    fun get(context: Context): PlaybackManager {
        val current = instance
        if (current != null && !current.isReleased) {
            return current
        }
        return synchronized(this) {
            val second = instance
            if (second != null && !second.isReleased) {
                second
            } else {
                PlaybackManager(
                    context.applicationContext,
                    CoroutineScope(Dispatchers.Main + SupervisorJob())
                ).also {
                    instance = it
                    _sharedPlaybackState.value = it.playbackState.value
                    _sharedPlaybackPositionMs.value = it.playbackPositionMs.value
                }
            }
        }
    }

    internal fun updateSharedState(state: PlaybackState) {
        _sharedPlaybackState.value = state
    }

    internal fun updateSharedPosition(positionMs: Long) {
        _sharedPlaybackPositionMs.value = positionMs
    }

    fun reset() {
        synchronized(this) {
            try {
                instance?.release()
            } catch (_: Exception) {}
            instance = null
            _sharedPlaybackPositionMs.value = 0L
        }
    }
}
