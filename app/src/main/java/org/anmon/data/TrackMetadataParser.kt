package org.anmon.data

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import org.anmon.model.Track
import java.io.File

/**
 * Pure metadata parsing, multi-disc sorting, track deduplication, and SAF path helpers
 * extracted from [MusicRepository] to keep scanning and persistence modules focused.
 */
object TrackMetadataParser {

    private val SUPPORTED_AUDIO_EXTENSIONS = setOf(
        "mp3", "flac", "wav", "ogg", "oga", "m4a", "aac", "opus",
        "wma", "mid", "midi", "alac", "aiff", "aif", "mka", "webm", "ape", "wv", "mp4"
    )
    internal val DISC_FOLDER_REGEX = Regex("""(?i)(?:^|[/\\_\-\s(\[])(?:disc|disk|cd)\s*0*(\d{1,2})(?:$|[/\\_\-\s)\]])""")
    private val DISC_TRACK_FILENAME_REGEX = Regex("""^\s*0*(\d{1,2})\s*[-._]\s*0*(\d{1,3})(?:\s*[-._\s]+(.*)|$)""")
    private val LEADING_TRACK_FILENAME_REGEX = Regex("""^\s*0*(\d{1,3})\s*[-._)\s]+\s*(.+)$""")
    private val FIRST_NUMBER_REGEX = Regex("""(\d+)""")

    // === File Type & System Path Filtering ===

    /** Returns `true` if the MIME type or filename extension represents a playable audio file. */
    fun isAudioFile(mimeType: String?, fileName: String?): Boolean {
        if (mimeType != null) {
            val lowerMime = mimeType.lowercase()
            if (lowerMime.startsWith("audio/") && !lowerMime.contains("mpegurl") && !lowerMime.contains("scpls")) {
                return true
            }
            if (lowerMime == "application/ogg" || lowerMime == "application/x-flac") {
                return true
            }
        }
        val ext = fileName?.substringAfterLast('.', "")?.lowercase() ?: ""
        return ext in SUPPORTED_AUDIO_EXTENSIONS
    }

    /** Infers a standard MIME type from an audio filename extension when metadata is absent. */
    fun guessMimeTypeFromName(fileName: String?): String {
        return when (fileName?.substringAfterLast('.', "")?.lowercase()) {
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "ogg", "oga" -> "audio/ogg"
            "opus" -> "audio/opus"
            "m4a", "mp4", "alac" -> "audio/mp4"
            "aac" -> "audio/aac"
            "wma" -> "audio/x-ms-wma"
            "aiff", "aif" -> "audio/x-aiff"
            else -> "audio/mpeg"
        }
    }

    /** Filters out Android system ringtones, notifications, alarms, and UI sound effects. */
    fun isSystemNonMusicPath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val lowerPath = path.lowercase()
        return lowerPath.startsWith("/system/") ||
            lowerPath.startsWith("/product/") ||
            lowerPath.startsWith("/apex/") ||
            lowerPath.contains("/ringtones/") ||
            lowerPath.contains("/notifications/") ||
            lowerPath.contains("/alarms/") ||
            lowerPath.contains("/ui/")
    }

    // === Track Deduplication & Merging ===

    /**
     * Determines whether two [Track] instances refer to the exact same underlying audio file.
     * Never treats `null == null` on optional `filePath` as a match (critical for SAF URIs).
     */
    fun isSameTrack(a: Track, b: Track): Boolean {
        if (a.uri.isNotBlank() && b.uri.isNotBlank() && a.uri == b.uri) return true
        val pathA = a.filePath?.takeIf { it.isNotBlank() }
        val pathB = b.filePath?.takeIf { it.isNotBlank() }
        if (pathA != null && pathB != null && pathA.equals(pathB, ignoreCase = true)) return true
        return false
    }

    /**
     * Merges [incomingTracks] into [baseTracks] without dropping SAF tracks that have `filePath == null`.
     * When [preferIncomingFolderPath] is true, updates matched MediaStore tracks with the user's
     * selected folder label so folder filtering stays consistent.
     */
    fun mergeTracksDeduplicated(
        baseTracks: List<Track>,
        incomingTracks: List<Track>,
        preferIncomingFolderPath: Boolean = false
    ): List<Track> {
        val result = baseTracks.toMutableList()
        for (incoming in incomingTracks) {
            val existingIdx = result.indexOfFirst { isSameTrack(it, incoming) }
            if (existingIdx < 0) {
                result.add(incoming)
            } else if (preferIncomingFolderPath && incoming.folderPath.isNotBlank()) {
                val existing = result[existingIdx]
                result[existingIdx] = existing.copy(
                    folderPath = incoming.folderPath,
                    filePath = existing.filePath ?: incoming.filePath
                )
            }
        }
        return result
    }

    // === SAF & File Path Resolvers ===

    /** Resolves a human-readable folder name for a SAF tree URI or `file://` URI. */
    fun resolveFolderDisplayName(context: Context, folderUriStr: String): String {
        return try {
            val uri = Uri.parse(folderUriStr)
            if (uri.scheme == "file") {
                uri.path?.let { File(it).name }?.takeIf { it.isNotBlank() } ?: "Selected Folder"
            } else {
                val docName = try {
                    DocumentFile.fromTreeUri(context, uri)?.name
                } catch (_: Throwable) {
                    null
                }
                if (!docName.isNullOrBlank()) {
                    docName
                } else if (DocumentsContract.isTreeUri(uri)) {
                    val docId = DocumentsContract.getTreeDocumentId(uri)
                    docId.substringAfterLast(':').trimEnd('/', '\\').substringAfterLast('/').takeIf { it.isNotBlank() }
                        ?: docId.substringBefore(':').takeIf { it.isNotBlank() }
                        ?: "Selected Folder"
                } else {
                    uri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                        ?: "Selected Folder"
                }
            }
        } catch (_: Throwable) {
            "Selected Folder"
        }
    }

    /** Maps standard SAF document IDs (`primary:...`, `raw:...`, `<vol>:...`) to local paths when possible. */
    fun resolveFilePathFromDocId(docId: String): String? {
        return try {
            when {
                docId.startsWith("raw:") -> docId.removePrefix("raw:")
                docId.startsWith("primary:") -> {
                    val rel = docId.removePrefix("primary:").trimStart('/')
                    "${Environment.getExternalStorageDirectory().absolutePath}/$rel"
                }
                docId.contains(":") -> {
                    val parts = docId.split(":", limit = 2)
                    val vol = parts[0]
                    val rel = parts[1].trimStart('/')
                    val candidate = File("/storage/$vol/$rel")
                    if (candidate.exists()) candidate.absolutePath else null
                }
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Maps a `file://` URI or SAF tree URI to a local [File] directory if addressable. */
    fun resolveLocalDirectoryFromUri(uri: Uri): File? {
        return try {
            when {
                uri.scheme == "file" -> uri.path?.let { File(it) }
                DocumentsContract.isTreeUri(uri) -> {
                    val docId = DocumentsContract.getTreeDocumentId(uri)
                    resolveFilePathFromDocId(docId)?.let { File(it) }
                }
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    // === Filename Cleaning & Multi-Disc Sorting ===

    /** Strips leading track or disc-track prefixes (e.g. `01 - `, `2-03 `) from filenames. */
    fun cleanTrackTitleFromFilename(nameWithoutExt: String): String {
        val trimmed = nameWithoutExt.trim()
        val dtMatch = DISC_TRACK_FILENAME_REGEX.find(trimmed)
        if (dtMatch != null) {
            val remainder = dtMatch.groupValues.getOrNull(3)?.trim()
            if (!remainder.isNullOrBlank()) return remainder
        }
        val leadMatch = LEADING_TRACK_FILENAME_REGEX.find(trimmed)
        if (leadMatch != null) {
            val remainder = leadMatch.groupValues.getOrNull(2)?.trim()
            if (!remainder.isNullOrBlank()) return remainder
        }
        return trimmed
    }

    /**
     * Sorts album tracks by `discNumber` ascending, then `trackNumber` ascending, then title
     * ascending so multi-disc albums play Disc 1 (Tracks 1..N) followed by Disc 2 (Tracks 1..N).
     */
    fun sortAlbumTracks(tracks: List<Track>): List<Track> {
        return tracks.sortedWith(
            compareBy<Track> { it.discNumber }
                .thenBy { it.trackNumber }
                .thenBy { it.title.lowercase() }
        )
    }

    /**
     * Extracts `(discNumber, trackNumber)` from MediaStore 1000-encoded `TRACK` values,
     * ID3/Vorbis `DISC_NUMBER` and `CD_TRACK_NUMBER` tags, or folder/filename conventions.
     */
    fun parseDiscAndTrackNumbers(
        rawTrackColumn: Int? = null,
        cdTrackTag: String? = null,
        discNumberTag: String? = null,
        filePathOrName: String? = null,
        parentFolderName: String? = null
    ): Pair<Int, Int> {
        var discNum: Int? = null
        var trackNum: Int? = null

        if (rawTrackColumn != null && rawTrackColumn > 0) {
            val t = if (rawTrackColumn >= 1000) rawTrackColumn % 1000 else rawTrackColumn
            if (t > 0) trackNum = t
        }
        val parsedCdTrack = parseTagPositiveInt(cdTrackTag)
        if (trackNum == null && parsedCdTrack != null && parsedCdTrack > 0) {
            val t = if (parsedCdTrack >= 1000) parsedCdTrack % 1000 else parsedCdTrack
            if (t > 0) trackNum = t
        }

        val parsedDiscTag = parseTagPositiveInt(discNumberTag)
        if (parsedDiscTag != null && parsedDiscTag > 0) {
            discNum = parsedDiscTag
        } else if (rawTrackColumn != null && rawTrackColumn >= 1000) {
            val encodedDisc = rawTrackColumn / 1000
            if (encodedDisc > 0) discNum = encodedDisc
        } else if (parsedCdTrack != null && parsedCdTrack >= 1000) {
            val encodedDisc = parsedCdTrack / 1000
            if (encodedDisc > 0) discNum = encodedDisc
        }

        if (discNum == null) {
            val folderMatch = parentFolderName?.let { DISC_FOLDER_REGEX.find(it) }
                ?: filePathOrName?.let { DISC_FOLDER_REGEX.find(it) }
            val folderDisc = folderMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (folderDisc != null && folderDisc > 0) {
                discNum = folderDisc
            }
        }

        val baseFileName = filePathOrName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.substringBeforeLast('.')
        if (!baseFileName.isNullOrBlank()) {
            val dtMatch = DISC_TRACK_FILENAME_REGEX.find(baseFileName)
            if (dtMatch != null) {
                val fileDisc = dtMatch.groupValues[1].toIntOrNull()
                val fileTrack = dtMatch.groupValues[2].toIntOrNull()
                if (discNum == null && fileDisc != null && fileDisc > 0) discNum = fileDisc
                if (trackNum == null && fileTrack != null && fileTrack > 0) trackNum = fileTrack
            } else if (trackNum == null) {
                val leadMatch = LEADING_TRACK_FILENAME_REGEX.find(baseFileName)
                val rawLead = leadMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (rawLead != null && rawLead > 0) {
                    if (rawLead >= 100 && discNum == null) {
                        discNum = rawLead / 100
                        val t = rawLead % 100
                        if (t > 0) trackNum = t
                    } else {
                        trackNum = rawLead
                    }
                }
            }
        }

        return (discNum ?: 1).coerceAtLeast(1) to (trackNum ?: 1).coerceAtLeast(1)
    }

    private fun parseTagPositiveInt(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val beforeSlash = raw.substringBefore('/').trim()
        beforeSlash.toIntOrNull()?.let { if (it > 0) return it }
        val match = FIRST_NUMBER_REGEX.find(beforeSlash) ?: return null
        return match.groupValues[1].toIntOrNull()?.takeIf { it > 0 }
    }
}

// === Safe Cursor Column Readers ===

internal fun Cursor.safeString(colIndex: Int): String? {
    if (colIndex < 0) return null
    return try {
        if (isNull(colIndex)) null else getString(colIndex)
    } catch (_: Throwable) {
        null
    }
}

internal fun Cursor.safeLong(colIndex: Int): Long? {
    if (colIndex < 0) return null
    return try {
        if (isNull(colIndex)) null else getLong(colIndex)
    } catch (_: Throwable) {
        try {
            getString(colIndex)?.toLongOrNull()
        } catch (_: Throwable) {
            null
        }
    }
}

internal fun Cursor.safeInt(colIndex: Int): Int? {
    if (colIndex < 0) return null
    return try {
        if (isNull(colIndex)) null else getInt(colIndex)
    } catch (_: Throwable) {
        try {
            getString(colIndex)?.toIntOrNull()
        } catch (_: Throwable) {
            null
        }
    }
}
