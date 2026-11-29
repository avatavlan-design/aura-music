package org.anmon.data

import org.anmon.model.Track
import org.json.JSONArray
import org.json.JSONObject

/**
 * Canonical JSON codec for [Track] objects shared between [LibraryCacheStore] and
 * [org.anmon.playback.PlaybackSessionStore].
 *
 * Centralizing serialization ensures fields such as `discNumber`, `folderPath`, `albumId`,
 * and `hasEmbeddedArtwork` never drift between the cached music library and the persisted
 * playback queue.
 */
object TrackJsonCodec {

    /**
     * Serializes a single [Track] into a [JSONObject].
     *
     * @param track Track to encode.
     * @param includeFavorite Whether to persist the track's `isFavorite` flag (used by playback
     * session snapshots; library cache derives favorites from the dedicated favorites set).
     */
    fun toJson(track: Track, includeFavorite: Boolean = false): JSONObject {
        return JSONObject().apply {
            put("id", track.id)
            put("title", track.title)
            put("artist", track.artist)
            put("album", track.album)
            put("albumArtist", track.albumArtist)
            put("genre", track.genre)
            put("trackNumber", track.trackNumber)
            put("discNumber", track.discNumber)
            put("durationMs", track.durationMs)
            put("uri", track.uri)
            if (track.filePath != null) put("filePath", track.filePath) else put("filePath", JSONObject.NULL)
            put("mimeType", track.mimeType)
            put("bitrateKbps", track.bitrateKbps)
            put("sampleRateHz", track.sampleRateHz)
            put("dateAdded", track.dateAdded)
            put("folderPath", track.folderPath)
            put("hasEmbeddedArtwork", track.hasEmbeddedArtwork)
            put("albumId", track.albumId ?: -1L)
            if (includeFavorite) {
                put("isFavorite", track.isFavorite)
            }
        }
    }

    /**
     * Serializes a list of tracks into a [JSONArray].
     */
    fun toJsonArray(tracks: List<Track>, includeFavorite: Boolean = false): JSONArray {
        val array = JSONArray()
        for (track in tracks) {
            array.put(toJson(track, includeFavorite = includeFavorite))
        }
        return array
    }

    /**
     * Deserializes a [JSONObject] into a [Track], returning `null` if required `id` or `uri`
     * fields are missing.
     *
     * @param obj Encoded JSON object.
     * @param favorites Optional set of favorite track IDs used to hydrate [Track.isFavorite].
     * When `null`, falls back to the stored `"isFavorite"` boolean if present.
     */
    fun fromJson(obj: JSONObject, favorites: Set<String>? = null): Track? {
        val id = obj.optString("id", "")
        val uri = obj.optString("uri", "")
        if (id.isBlank() || uri.isBlank()) return null

        val artist = obj.optString("artist", "Unknown Artist")
        val albumIdRaw = if (obj.has("albumId") && !obj.isNull("albumId")) obj.optLong("albumId", -1L) else -1L
        val filePathRaw = if (obj.isNull("filePath")) {
            null
        } else {
            obj.optString("filePath", "").takeIf { it.isNotBlank() }
        }
        val isFavorite = favorites?.contains(id) ?: obj.optBoolean("isFavorite", false)

        return Track(
            id = id,
            title = obj.optString("title", "Unknown Track"),
            artist = artist,
            album = obj.optString("album", "Unknown Album"),
            albumArtist = obj.optString("albumArtist", artist),
            genre = obj.optString("genre", "General"),
            trackNumber = obj.optInt("trackNumber", 1),
            discNumber = obj.optInt("discNumber", 1),
            durationMs = obj.optLong("durationMs", 0L),
            uri = uri,
            filePath = filePathRaw,
            mimeType = obj.optString("mimeType", "audio/mpeg"),
            bitrateKbps = obj.optInt("bitrateKbps", 320),
            sampleRateHz = obj.optInt("sampleRateHz", 44100),
            dateAdded = obj.optLong("dateAdded", 0L),
            folderPath = obj.optString("folderPath", "Default"),
            hasEmbeddedArtwork = obj.optBoolean("hasEmbeddedArtwork", false),
            albumId = if (albumIdRaw >= 0L) albumIdRaw else null,
            isFavorite = isFavorite
        )
    }

    /**
     * Deserializes a [JSONArray] into a list of valid [Track] instances.
     */
    fun fromJsonArray(array: JSONArray?, favorites: Set<String>? = null): List<Track> {
        if (array == null || array.length() == 0) return emptyList()
        val tracks = ArrayList<Track>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            fromJson(obj, favorites)?.let { tracks.add(it) }
        }
        return tracks
    }
}
