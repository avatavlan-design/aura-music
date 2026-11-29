package org.anmon.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.anmon.model.Track
import org.json.JSONArray
import org.json.JSONObject

/**
 * Single ranked statistics entry for a song, artist, album, or genre.
 */
data class StatItemEntry(
    val key: String,
    val title: String,
    val subtitle: String = "",
    val trackId: String? = null,
    val playCount: Int = 0,
    val listeningTimeMs: Long = 0L,
    val lastPlayedMs: Long = 0L
) {
    val formattedListeningTime: String
        get() = ListeningStatsManager.formatDurationHms(listeningTimeMs)
}

/**
 * Immutable UI snapshot of lifetime listening duration and ranked leaderboards.
 */
data class ListeningStatsSnapshot(
    val totalListeningTimeMs: Long = 0L,
    val totalTrackPlays: Int = 0,
    val songs: List<StatItemEntry> = emptyList(),
    val artists: List<StatItemEntry> = emptyList(),
    val albums: List<StatItemEntry> = emptyList(),
    val genres: List<StatItemEntry> = emptyList()
) {
    val hoursPart: Long
        get() = (totalListeningTimeMs / 1000L) / 3600L

    val minutesPart: Long
        get() = ((totalListeningTimeMs / 1000L) % 3600L) / 60L

    val secondsPart: Long
        get() = (totalListeningTimeMs / 1000L) % 60L

    val formattedTotalTime: String
        get() = ListeningStatsManager.formatDurationHms(totalListeningTimeMs)
}

/**
 * Tracks play counts and listening duration across songs, artists, albums, and genres.
 *
 * **Battery & Main-Thread Optimization**:
 * - Accumulates listening deltas in memory and throttles full leaderboard re-sorting to at most
 *   once per second ([SNAPSHOT_PUBLISH_INTERVAL_MS]) during continuous playback.
 * - Persists JSON asynchronously on [Dispatchers.IO] at a calm 30-second interval
 *   ([DISK_PERSIST_INTERVAL_MS]), plus immediately on track changes, pause, and `Activity.onStop()`.
 */
class ListeningStatsManager private constructor(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var totalListeningTimeMs: Long = 0L
    private var totalTrackPlays: Int = 0

    private val songMap = LinkedHashMap<String, StatItemEntry>()
    private val artistMap = LinkedHashMap<String, StatItemEntry>()
    private val albumMap = LinkedHashMap<String, StatItemEntry>()
    private val genreMap = LinkedHashMap<String, StatItemEntry>()

    private var lastPublishedAtMs: Long = 0L
    private var lastPersistedAtMs: Long = 0L
    private var isDirty: Boolean = false
    private var lastRecordedPlayKey: String? = null
    private var lastRecordedPlayTimestampMs: Long = 0L

    private val _statsState = MutableStateFlow(ListeningStatsSnapshot())
    val statsState: StateFlow<ListeningStatsSnapshot> = _statsState.asStateFlow()

    init {
        loadFromPrefs()
        publishSnapshot()
    }

    // === Recording API ===

    /** Increments play count across song, artist, album, and genre maps for [track]. */
    @Synchronized
    fun recordTrackPlay(track: Track, forceCount: Boolean = false) {
        val now = System.currentTimeMillis()
        val dedupeKey = "${track.id}|${track.title}"
        if (!forceCount && dedupeKey == lastRecordedPlayKey && (now - lastRecordedPlayTimestampMs) < 500L) {
            return
        }
        lastRecordedPlayKey = dedupeKey
        lastRecordedPlayTimestampMs = now

        totalTrackPlays += 1
        val keys = resolveTrackKeys(track)

        val existingSong = songMap[keys.songKey]
        songMap[keys.songKey] = StatItemEntry(
            key = keys.songKey,
            title = track.title.ifEmpty { "Unknown Track" },
            subtitle = "${keys.artistName} • ${keys.albumName}",
            trackId = track.id,
            playCount = (existingSong?.playCount ?: 0) + 1,
            listeningTimeMs = existingSong?.listeningTimeMs ?: 0L,
            lastPlayedMs = now
        )

        val existingArtist = artistMap[keys.artistKey]
        artistMap[keys.artistKey] = StatItemEntry(
            key = keys.artistKey,
            title = keys.artistName,
            subtitle = keys.albumName,
            trackId = track.id,
            playCount = (existingArtist?.playCount ?: 0) + 1,
            listeningTimeMs = existingArtist?.listeningTimeMs ?: 0L,
            lastPlayedMs = now
        )

        val existingAlbum = albumMap[keys.albumKey]
        albumMap[keys.albumKey] = StatItemEntry(
            key = keys.albumKey,
            title = keys.albumName,
            subtitle = keys.artistName,
            trackId = track.id,
            playCount = (existingAlbum?.playCount ?: 0) + 1,
            listeningTimeMs = existingAlbum?.listeningTimeMs ?: 0L,
            lastPlayedMs = now
        )

        val existingGenre = genreMap[keys.genreKey]
        genreMap[keys.genreKey] = StatItemEntry(
            key = keys.genreKey,
            title = keys.genreName,
            subtitle = keys.artistName,
            trackId = track.id,
            playCount = (existingGenre?.playCount ?: 0) + 1,
            listeningTimeMs = existingGenre?.listeningTimeMs ?: 0L,
            lastPlayedMs = now
        )

        isDirty = true
        lastPublishedAtMs = now
        lastPersistedAtMs = now
        publishSnapshot()
        scheduleAsyncPersist()
    }

    /**
     * Records [deltaMs] of active playback duration for [track].
     *
     * During live playback (`persistImmediately = false`), UI snapshot sorting is throttled to
     * 1Hz and disk serialization runs asynchronously on [Dispatchers.IO] every 30 seconds.
     */
    @Synchronized
    fun recordListeningDuration(track: Track, deltaMs: Long, persistImmediately: Boolean = false) {
        if (deltaMs <= 0L) return
        val now = System.currentTimeMillis()
        totalListeningTimeMs += deltaMs

        val keys = resolveTrackKeys(track)

        val existingSong = songMap[keys.songKey]
        songMap[keys.songKey] = StatItemEntry(
            key = keys.songKey,
            title = track.title.ifEmpty { "Unknown Track" },
            subtitle = "${keys.artistName} • ${keys.albumName}",
            trackId = track.id,
            playCount = (existingSong?.playCount ?: 1).coerceAtLeast(1),
            listeningTimeMs = (existingSong?.listeningTimeMs ?: 0L) + deltaMs,
            lastPlayedMs = now
        )

        val existingArtist = artistMap[keys.artistKey]
        artistMap[keys.artistKey] = StatItemEntry(
            key = keys.artistKey,
            title = keys.artistName,
            subtitle = keys.albumName,
            trackId = track.id,
            playCount = (existingArtist?.playCount ?: 1).coerceAtLeast(1),
            listeningTimeMs = (existingArtist?.listeningTimeMs ?: 0L) + deltaMs,
            lastPlayedMs = now
        )

        val existingAlbum = albumMap[keys.albumKey]
        albumMap[keys.albumKey] = StatItemEntry(
            key = keys.albumKey,
            title = keys.albumName,
            subtitle = keys.artistName,
            trackId = track.id,
            playCount = (existingAlbum?.playCount ?: 1).coerceAtLeast(1),
            listeningTimeMs = (existingAlbum?.listeningTimeMs ?: 0L) + deltaMs,
            lastPlayedMs = now
        )

        val existingGenre = genreMap[keys.genreKey]
        genreMap[keys.genreKey] = StatItemEntry(
            key = keys.genreKey,
            title = keys.genreName,
            subtitle = keys.artistName,
            trackId = track.id,
            playCount = (existingGenre?.playCount ?: 1).coerceAtLeast(1),
            listeningTimeMs = (existingGenre?.listeningTimeMs ?: 0L) + deltaMs,
            lastPlayedMs = now
        )

        isDirty = true

        if (persistImmediately || (now - lastPublishedAtMs) >= SNAPSHOT_PUBLISH_INTERVAL_MS) {
            lastPublishedAtMs = now
            publishSnapshot()
        }

        if (persistImmediately) {
            lastPersistedAtMs = now
            isDirty = false
            writeSnapshotToPrefs(capturePersistPayload())
        } else if ((now - lastPersistedAtMs) >= DISK_PERSIST_INTERVAL_MS) {
            lastPersistedAtMs = now
            scheduleAsyncPersist()
        }
    }

    /** Immediately publishes any pending in-memory deltas and persists stats to disk. */
    @Synchronized
    fun flushToDisk() {
        publishSnapshot()
        if (isDirty) {
            isDirty = false
            lastPersistedAtMs = System.currentTimeMillis()
            writeSnapshotToPrefs(capturePersistPayload())
        }
    }

    /** Clears all lifetime counters and persisted stats. */
    @Synchronized
    fun resetStats() {
        totalListeningTimeMs = 0L
        totalTrackPlays = 0
        songMap.clear()
        artistMap.clear()
        albumMap.clear()
        genreMap.clear()
        lastRecordedPlayKey = null
        lastRecordedPlayTimestampMs = 0L
        lastPublishedAtMs = 0L
        lastPersistedAtMs = 0L
        isDirty = false
        prefs.edit().clear().apply()
        publishSnapshot()
    }

    // === Internal Aggregation & Async Persistence ===

    private data class TrackStatKeys(
        val songKey: String,
        val artistName: String,
        val artistKey: String,
        val albumName: String,
        val albumKey: String,
        val genreName: String,
        val genreKey: String
    )

    private data class PersistPayload(
        val totalTimeMs: Long,
        val totalPlays: Int,
        val songs: List<StatItemEntry>,
        val artists: List<StatItemEntry>,
        val albums: List<StatItemEntry>,
        val genres: List<StatItemEntry>
    )

    private fun resolveTrackKeys(track: Track): TrackStatKeys {
        val songKey = track.id.ifBlank { "${track.title.lowercase()}|${track.artist.lowercase()}" }
        val artistName = track.artist.trim().ifEmpty { "Unknown Artist" }
        val artistKey = artistName.lowercase()
        val albumName = track.album.trim().ifEmpty { "Unknown Album" }
        val albumKey = "${albumName.lowercase()}|$artistKey"
        val genreName = normalizeGenre(track.genre)
        val genreKey = genreName.lowercase()
        return TrackStatKeys(songKey, artistName, artistKey, albumName, albumKey, genreName, genreKey)
    }

    private fun normalizeGenre(rawGenre: String?): String {
        val cleaned = rawGenre?.trim().orEmpty()
        return if (cleaned.isEmpty() || cleaned.contains("<unknown>", ignoreCase = true)) "General" else cleaned
    }

    private fun sortEntries(entries: Collection<StatItemEntry>): List<StatItemEntry> {
        return entries.sortedWith(
            compareByDescending<StatItemEntry> { it.playCount }
                .thenByDescending { it.listeningTimeMs }
                .thenByDescending { it.lastPlayedMs }
                .thenBy { it.title.lowercase() }
        )
    }

    private fun publishSnapshot() {
        _statsState.value = ListeningStatsSnapshot(
            totalListeningTimeMs = totalListeningTimeMs,
            totalTrackPlays = totalTrackPlays,
            songs = sortEntries(songMap.values),
            artists = sortEntries(artistMap.values),
            albums = sortEntries(albumMap.values),
            genres = sortEntries(genreMap.values)
        )
    }

    private fun capturePersistPayload(): PersistPayload {
        return PersistPayload(
            totalTimeMs = totalListeningTimeMs,
            totalPlays = totalTrackPlays,
            songs = songMap.values.toList(),
            artists = artistMap.values.toList(),
            albums = albumMap.values.toList(),
            genres = genreMap.values.toList()
        )
    }

    private fun scheduleAsyncPersist() {
        val payload = capturePersistPayload()
        isDirty = false
        ioScope.launch {
            writeSnapshotToPrefs(payload)
        }
    }

    private fun writeSnapshotToPrefs(payload: PersistPayload) {
        try {
            prefs.edit()
                .putLong(KEY_TOTAL_TIME_MS, payload.totalTimeMs)
                .putInt(KEY_TOTAL_PLAYS, payload.totalPlays)
                .putString(KEY_SONGS_JSON, encodeEntries(payload.songs))
                .putString(KEY_ARTISTS_JSON, encodeEntries(payload.artists))
                .putString(KEY_ALBUMS_JSON, encodeEntries(payload.albums))
                .putString(KEY_GENRES_JSON, encodeEntries(payload.genres))
                .apply()
        } catch (_: Exception) {}
    }

    private fun loadFromPrefs() {
        try {
            totalListeningTimeMs = prefs.getLong(KEY_TOTAL_TIME_MS, 0L).coerceAtLeast(0L)
            totalTrackPlays = prefs.getInt(KEY_TOTAL_PLAYS, 0).coerceAtLeast(0)
            songMap.clear()
            artistMap.clear()
            albumMap.clear()
            genreMap.clear()

            decodeEntries(prefs.getString(KEY_SONGS_JSON, null)).forEach { songMap[it.key] = it }
            decodeEntries(prefs.getString(KEY_ARTISTS_JSON, null)).forEach { artistMap[it.key] = it }
            decodeEntries(prefs.getString(KEY_ALBUMS_JSON, null)).forEach { albumMap[it.key] = it }
            decodeEntries(prefs.getString(KEY_GENRES_JSON, null)).forEach { genreMap[it.key] = it }
        } catch (_: Exception) {}
    }

    private fun encodeEntries(entries: Collection<StatItemEntry>): String {
        val arr = JSONArray()
        for (entry in entries) {
            val obj = JSONObject().apply {
                put("key", entry.key)
                put("title", entry.title)
                put("subtitle", entry.subtitle)
                put("trackId", entry.trackId ?: "")
                put("playCount", entry.playCount)
                put("listeningTimeMs", entry.listeningTimeMs)
                put("lastPlayedMs", entry.lastPlayedMs)
            }
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun decodeEntries(jsonStr: String?): List<StatItemEntry> {
        if (jsonStr.isNullOrBlank()) return emptyList()
        val arr = JSONArray(jsonStr)
        val result = ArrayList<StatItemEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val key = obj.optString("key", "")
            if (key.isEmpty()) continue
            val trackIdRaw = obj.optString("trackId", "")
            result.add(
                StatItemEntry(
                    key = key,
                    title = obj.optString("title", "Unknown"),
                    subtitle = obj.optString("subtitle", ""),
                    trackId = trackIdRaw.ifEmpty { null },
                    playCount = obj.optInt("playCount", 0).coerceAtLeast(0),
                    listeningTimeMs = obj.optLong("listeningTimeMs", 0L).coerceAtLeast(0L),
                    lastPlayedMs = obj.optLong("lastPlayedMs", 0L).coerceAtLeast(0L)
                )
            )
        }
        return result
    }

    companion object {
        private const val PREFS_NAME = "aura_listening_stats_prefs"
        private const val KEY_TOTAL_TIME_MS = "total_listening_time_ms"
        private const val KEY_TOTAL_PLAYS = "total_track_plays"
        private const val KEY_SONGS_JSON = "songs_stats_json"
        private const val KEY_ARTISTS_JSON = "artists_stats_json"
        private const val KEY_ALBUMS_JSON = "albums_stats_json"
        private const val KEY_GENRES_JSON = "genres_stats_json"

        private const val SNAPSHOT_PUBLISH_INTERVAL_MS = 1_000L
        private const val DISK_PERSIST_INTERVAL_MS = 30_000L

        @Volatile
        private var instance: ListeningStatsManager? = null

        fun get(context: Context): ListeningStatsManager {
            return instance ?: synchronized(this) {
                instance ?: ListeningStatsManager(context.applicationContext).also { instance = it }
            }
        }

        fun resetForTesting(context: Context) {
            synchronized(this) {
                get(context).resetStats()
            }
        }

        fun formatDurationHms(durationMs: Long): String {
            val totalSeconds = (durationMs.coerceAtLeast(0L)) / 1000L
            val hours = totalSeconds / 3600L
            val minutes = (totalSeconds % 3600L) / 60L
            val seconds = totalSeconds % 60L
            return when {
                hours > 0L -> "${hours}h ${minutes}m ${seconds}s"
                minutes > 0L -> "${minutes}m ${seconds}s"
                else -> "${seconds}s"
            }
        }
    }
}
