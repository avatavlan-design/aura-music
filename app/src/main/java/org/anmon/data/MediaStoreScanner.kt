package org.anmon.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import org.anmon.model.Track
import java.io.File

/**
 * Resilient Android `MediaStore` audio scanner supporting multi-volume storage (internal + SD card)
 * and OEM-safe column projection fallbacks across API levels 24–36.
 */
internal class MediaStoreScanner(private val context: Context) {

    /**
     * Queries all external `MediaStore.Audio` volumes, first matching `IS_MUSIC != 0` rows
     * and then merging non-system audio files (such as FLAC/OGG downloads that OEM media
     * scanners occasionally leave unflagged).
     */
    fun queryMediaStore(): List<Track> {
        val discovered = mutableListOf<Track>()
        val volumes = mutableSetOf<Uri>()
        volumes.add(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                for (volName in MediaStore.getExternalVolumeNames(context)) {
                    volumes.add(MediaStore.Audio.Media.getContentUri(volName))
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Could not enumerate external volume names", t)
            }
        }

        for (volumeUri in volumes) {
            val musicFlagTracks = queryMediaStoreVolume(volumeUri, onlyIsMusic = true)
            for (t in musicFlagTracks) {
                if (discovered.none { TrackMetadataParser.isSameTrack(it, t) }) {
                    discovered.add(t)
                }
            }
            val allAudioTracks = queryMediaStoreVolume(volumeUri, onlyIsMusic = false)
            for (t in allAudioTracks) {
                if (discovered.none { TrackMetadataParser.isSameTrack(it, t) }) {
                    discovered.add(t)
                }
            }
        }

        return discovered
    }

    // === Volume Projection Fallback Query ===

    private fun queryMediaStoreVolume(volumeUri: Uri, onlyIsMusic: Boolean): List<Track> {
        val coreColumns = listOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.TRACK,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.DATE_ADDED,
            MediaStore.Audio.Media.DISPLAY_NAME
        )

        val candidateProjections = mutableListOf<Array<String>>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            candidateProjections.add(
                (coreColumns + listOf(
                    MediaStore.Audio.Media.DISC_NUMBER,
                    MediaStore.Audio.Media.CD_TRACK_NUMBER,
                    MediaStore.Audio.Media.GENRE,
                    MediaStore.Audio.Media.RELATIVE_PATH
                )).toTypedArray()
            )
            candidateProjections.add(
                (coreColumns + listOf(
                    MediaStore.Audio.Media.DISC_NUMBER,
                    MediaStore.Audio.Media.CD_TRACK_NUMBER,
                    MediaStore.Audio.Media.RELATIVE_PATH
                )).toTypedArray()
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            candidateProjections.add(
                (coreColumns + listOf(MediaStore.Audio.Media.RELATIVE_PATH)).toTypedArray()
            )
        }
        candidateProjections.add(coreColumns.toTypedArray())
        candidateProjections.add(
            arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.ARTIST,
                MediaStore.Audio.Media.ALBUM,
                MediaStore.Audio.Media.ALBUM_ID,
                MediaStore.Audio.Media.DURATION,
                MediaStore.Audio.Media.MIME_TYPE
            )
        )

        val selection = if (onlyIsMusic) "${MediaStore.Audio.Media.IS_MUSIC} != 0" else null
        val sortOrder = "${MediaStore.Audio.Media.TITLE} ASC"

        for (projection in candidateProjections) {
            try {
                val tracks = mutableListOf<Track>()
                val cursor = context.contentResolver.query(volumeUri, projection, selection, null, sortOrder)
                    ?: continue
                cursor.use { c ->
                    val idCol = c.getColumnIndex(MediaStore.Audio.Media._ID)
                    val titleCol = c.getColumnIndex(MediaStore.Audio.Media.TITLE)
                    val artistCol = c.getColumnIndex(MediaStore.Audio.Media.ARTIST)
                    val albumCol = c.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                    val albumIdCol = c.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID)
                    val durCol = c.getColumnIndex(MediaStore.Audio.Media.DURATION)
                    val trackCol = c.getColumnIndex(MediaStore.Audio.Media.TRACK)
                    val mimeCol = c.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
                    val dataCol = c.getColumnIndex(MediaStore.Audio.Media.DATA)
                    val dateCol = c.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)
                    val displayNameCol = c.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                    val relPathCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        c.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                    } else -1
                    val discCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        c.getColumnIndex(MediaStore.Audio.Media.DISC_NUMBER)
                    } else -1
                    val cdTrackCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        c.getColumnIndex(MediaStore.Audio.Media.CD_TRACK_NUMBER)
                    } else -1
                    val genreCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        c.getColumnIndex(MediaStore.Audio.Media.GENRE)
                    } else -1

                    while (c.moveToNext()) {
                        try {
                            val id = c.safeLong(idCol) ?: continue
                            val path = c.safeString(dataCol)?.takeIf { it.isNotBlank() }
                            val displayName = c.safeString(displayNameCol)?.takeIf { it.isNotBlank() }
                                ?: path?.substringAfterLast('/')
                            val mimeType = c.safeString(mimeCol)?.takeIf { it.isNotBlank() } ?: "audio/mpeg"

                            if (!onlyIsMusic) {
                                if (!TrackMetadataParser.isAudioFile(mimeType, displayName ?: path)) continue
                                if (TrackMetadataParser.isSystemNonMusicPath(path)) continue
                            }

                            val rawTitle = c.safeString(titleCol)?.takeIf { it.isNotBlank() }
                                ?: displayName?.substringBeforeLast('.')
                                ?: "Unknown Track"
                            val rawArtist = c.safeString(artistCol)?.takeIf { it.isNotBlank() } ?: "Unknown Artist"
                            val rawAlbum = c.safeString(albumCol)?.takeIf { it.isNotBlank() } ?: "Unknown Album"
                            val albumId = c.safeLong(albumIdCol) ?: 0L
                            val duration = c.safeLong(durCol) ?: 0L
                            val rawTrack = c.safeInt(trackCol) ?: 0
                            val discTag = c.safeString(discCol)
                            val cdTrackTag = c.safeString(cdTrackCol)
                            val rawGenre = c.safeString(genreCol)
                            val genre = if (rawGenre.isNullOrBlank() || rawGenre.contains("<unknown>", ignoreCase = true)) {
                                "General"
                            } else {
                                rawGenre.trim()
                            }
                            val dateAdded = (c.safeLong(dateCol) ?: 0L) * 1000L
                            val relativePath = c.safeString(relPathCol)
                            val contentUri = ContentUris.withAppendedId(volumeUri, id)

                            val folderName = when {
                                !path.isNullOrBlank() -> File(path).parentFile?.name?.takeIf { it.isNotBlank() } ?: "Device Music"
                                !relativePath.isNullOrBlank() -> relativePath.trimEnd('/', '\\').substringAfterLast('/').takeIf { it.isNotBlank() } ?: "Device Music"
                                else -> "Device Music"
                            }

                            val (discNum, trackNum) = TrackMetadataParser.parseDiscAndTrackNumbers(
                                rawTrackColumn = rawTrack,
                                cdTrackTag = cdTrackTag,
                                discNumberTag = discTag,
                                filePathOrName = path ?: displayName,
                                parentFolderName = folderName
                            )

                            val ext = (displayName ?: path)?.substringAfterLast('.', "")?.lowercase() ?: ""
                            val isWav = ext == "wav" || mimeType.contains("wav", ignoreCase = true)
                            val hasArtwork = !isWav && (albumId > 0 || ext in ARTWORK_EXTENSIONS)

                            tracks.add(
                                Track(
                                    id = "media_$id",
                                    title = rawTitle,
                                    artist = if (rawArtist.contains("<unknown>", ignoreCase = true)) "Unknown Artist" else rawArtist,
                                    album = if (rawAlbum.contains("<unknown>", ignoreCase = true)) "Unknown Album" else rawAlbum,
                                    genre = genre,
                                    trackNumber = trackNum,
                                    discNumber = discNum,
                                    durationMs = duration,
                                    uri = contentUri.toString(),
                                    filePath = path,
                                    mimeType = mimeType,
                                    dateAdded = dateAdded,
                                    folderPath = folderName,
                                    hasEmbeddedArtwork = hasArtwork,
                                    albumId = albumId
                                )
                            )
                        } catch (rowErr: Throwable) {
                            Log.w(TAG, "Skipping malformed MediaStore row", rowErr)
                        }
                    }
                }
                return tracks
            } catch (queryErr: Throwable) {
                Log.w(TAG, "Projection query failed on $volumeUri, trying fallback projection", queryErr)
            }
        }
        return emptyList()
    }

    companion object {
        private const val TAG = "MediaStoreScanner"
        private val ARTWORK_EXTENSIONS = setOf("mp3", "flac", "m4a", "ogg", "opus")
    }
}
