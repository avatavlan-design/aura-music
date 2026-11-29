package org.anmon.playback

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.anmon.data.TrackJsonCodec
import org.anmon.model.RepeatMode
import org.anmon.model.Track
import org.json.JSONArray

/**
 * Snapshot restored from SharedPreferences when the app or media service restarts.
 */
internal data class RestoredPlaybackSession(
    val queue: List<Track>,
    val currentIndex: Int,
    val currentPositionMs: Long,
    val isShuffleEnabled: Boolean,
    val repeatMode: RepeatMode
)

/**
 * Persists and restores Aura Music's active playback queue and playback head.
 *
 * **Battery & Main-Thread Optimization**:
 * Separates heavy queue structure serialization ([saveQueueStructure], invoked only when the
 * queue, shuffle, or repeat mode mutates) from ultra-lightweight playback head checkpoints
 * ([savePlaybackPosition], which writes only two numeric primitives with zero JSON work).
 */
internal class PlaybackSessionStore(context: Context) {

    private val sessionPrefs = context.getSharedPreferences(SESSION_PREFS_NAME, Context.MODE_PRIVATE)
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Persists only the current track index and playback position (2 SharedPreferences primitives).
     * Safe to invoke periodically during playback with negligible CPU/battery cost.
     */
    fun savePlaybackPosition(currentIndex: Int, positionMs: Long) {
        try {
            sessionPrefs.edit()
                .putInt(KEY_CURRENT_INDEX, currentIndex.coerceAtLeast(0))
                .putLong(KEY_CURRENT_POSITION_MS, positionMs.coerceAtLeast(0L))
                .apply()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save playback position checkpoint", e)
        }
    }

    /**
     * Persists the full playback queue, shuffle/repeat modes, and current head.
     *
     * @param async When `true`, serializes the queue JSON on [Dispatchers.IO] to avoid main-thread
     * jank on large queues. When `false`, writes immediately (used on pause, `onStop`, and `release`).
     */
    fun saveQueueStructure(
        queue: List<Track>,
        currentIndex: Int,
        positionMs: Long,
        isShuffleEnabled: Boolean,
        repeatMode: RepeatMode,
        async: Boolean = false
    ) {
        if (queue.isEmpty()) return
        val snapshotQueue = queue.toList()
        val safeIndex = currentIndex.coerceIn(0, snapshotQueue.size - 1)
        val safePos = positionMs.coerceAtLeast(0L)

        val writeBlock = {
            try {
                val queueJson = TrackJsonCodec.toJsonArray(snapshotQueue, includeFavorite = true).toString()
                sessionPrefs.edit()
                    .putString(KEY_QUEUE_JSON, queueJson)
                    .putInt(KEY_CURRENT_INDEX, safeIndex)
                    .putLong(KEY_CURRENT_POSITION_MS, safePos)
                    .putBoolean(KEY_SHUFFLE_ENABLED, isShuffleEnabled)
                    .putString(KEY_REPEAT_MODE, repeatMode.name)
                    .apply()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to persist playback queue structure", e)
            }
        }

        if (async) {
            ioScope.launch { writeBlock() }
        } else {
            writeBlock()
        }
    }

    /** Restores the previously persisted queue and playback position, or `null` if none exists. */
    fun restoreSession(): RestoredPlaybackSession? {
        return try {
            val queueJsonStr = sessionPrefs.getString(KEY_QUEUE_JSON, null) ?: return null
            val restoredTracks = TrackJsonCodec.fromJsonArray(JSONArray(queueJsonStr))
            if (restoredTracks.isEmpty()) return null

            val savedIndex = sessionPrefs.getInt(KEY_CURRENT_INDEX, 0).coerceIn(0, restoredTracks.size - 1)
            val savedPositionMs = sessionPrefs.getLong(KEY_CURRENT_POSITION_MS, 0L).coerceAtLeast(0L)
            val savedShuffle = sessionPrefs.getBoolean(KEY_SHUFFLE_ENABLED, false)
            val savedRepeatStr = sessionPrefs.getString(KEY_REPEAT_MODE, RepeatMode.ALL.name) ?: RepeatMode.ALL.name
            val savedRepeat = try {
                RepeatMode.valueOf(savedRepeatStr)
            } catch (_: Exception) {
                RepeatMode.ALL
            }

            RestoredPlaybackSession(
                queue = restoredTracks,
                currentIndex = savedIndex,
                currentPositionMs = savedPositionMs,
                isShuffleEnabled = savedShuffle,
                repeatMode = savedRepeat
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to restore playback session", e)
            null
        }
    }

    companion object {
        private const val TAG = "PlaybackSessionStore"
        const val SESSION_PREFS_NAME = "aura_playback_session_prefs"
        private const val KEY_QUEUE_JSON = "queue_json"
        private const val KEY_CURRENT_INDEX = "current_index"
        private const val KEY_CURRENT_POSITION_MS = "current_position_ms"
        private const val KEY_SHUFFLE_ENABLED = "is_shuffle_enabled"
        private const val KEY_REPEAT_MODE = "repeat_mode"
    }
}
