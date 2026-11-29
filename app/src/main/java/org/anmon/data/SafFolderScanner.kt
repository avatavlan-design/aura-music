package org.anmon.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.anmon.model.Track
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Two-phase Storage Access Framework (SAF) and local directory scanner.
 *
 * **Traversal strategies** (tried in order until audio files are found):
 * 1. `DocumentsContract.buildChildDocumentsUriUsingTree` (fastest SAF cursor walk)
 * 2. `DocumentFile.fromTreeUri` fallback
 * 3. Direct `java.io.File` walk for `file://` or readable mapped storage folders
 * 4. MediaStore path-prefix match fallback
 *
 * **Two-phase indexing**:
 * - *Phase 1*: Instant zero-IPC track list built from MediaStore matches, cached tags, or folder/filename hints,
 *   persisted immediately so killing the app mid-scan never loses discovered folders.
 * - *Phase 2*: Bounded 4-worker `MediaMetadataRetriever` tag extraction in 24-track checkpoints.
 */
internal class SafFolderScanner(
    private val context: Context,
    private val metadataCache: ConcurrentHashMap<String, CachedTagMetadata>
) {

    private data class DiscoveredAudioEntry(
        val fileUri: Uri,
        val displayName: String,
        val mimeType: String?,
        val parentFolderName: String,
        val grandParentFolderName: String?,
        val resolvedFilePath: String?
    )

    /**
     * Scans [folderUriStr] and emits incremental batches via [onIncrementalBatch] (`tracks`, `persistCheckpoint`).
     */
    suspend fun scanFolder(
        folderUriStr: String,
        mediaStoreTracks: List<Track> = emptyList(),
        onIncrementalBatch: ((List<Track>, Boolean) -> Unit)? = null
    ): List<Track> {
        val uri = try {
            Uri.parse(folderUriStr)
        } catch (_: Throwable) {
            return emptyList()
        }

        val rootFolderName = TrackMetadataParser.resolveFolderDisplayName(context, folderUriStr)
        val discoveredEntries = mutableListOf<DiscoveredAudioEntry>()
        val seenUris = mutableSetOf<String>()

        // === Strategy 1: Fast SAF traversal via DocumentsContract ===
        discoverViaDocumentsContract(uri, rootFolderName, discoveredEntries, seenUris, folderUriStr)

        // === Strategy 2: DocumentFile fallback ===
        if (discoveredEntries.isEmpty()) {
            discoverViaDocumentFile(uri, rootFolderName, discoveredEntries, seenUris, folderUriStr)
        }

        // === Strategy 3: Direct local File traversal ===
        val localRootDir = TrackMetadataParser.resolveLocalDirectoryFromUri(uri)
        if (discoveredEntries.isEmpty() && localRootDir != null && localRootDir.exists() && localRootDir.canRead()) {
            discoverViaLocalFiles(localRootDir, rootFolderName, discoveredEntries, seenUris, folderUriStr)
        }

        // === Strategy 4: MediaStore path-prefix match fallback ===
        if (discoveredEntries.isEmpty() && localRootDir != null) {
            val prefix = localRootDir.absolutePath.trimEnd('/') + "/"
            val matchedFromMediaStore = mediaStoreTracks.filter { track ->
                val fp = track.filePath ?: return@filter false
                fp.startsWith(prefix, ignoreCase = true)
            }.map { it.copy(folderPath = rootFolderName) }
            if (matchedFromMediaStore.isNotEmpty()) {
                onIncrementalBatch?.invoke(matchedFromMediaStore, true)
                return matchedFromMediaStore
            }
        }

        if (discoveredEntries.isEmpty()) {
            return emptyList()
        }

        // === Phase 1: Instant zero-IPC track construction ===
        val mediaByPath = HashMap<String, Track>(mediaStoreTracks.size * 2)
        val mediaByFileName = HashMap<String, Track>(mediaStoreTracks.size * 2)
        for (msTrack in mediaStoreTracks) {
            msTrack.filePath?.takeIf { it.isNotBlank() }?.let { fp ->
                mediaByPath[fp.lowercase()] = msTrack
                val fileName = fp.substringAfterLast('/').lowercase()
                if (fileName.isNotBlank()) {
                    mediaByFileName.putIfAbsent(fileName, msTrack)
                }
            }
        }

        val tracks = ArrayList<Track>(discoveredEntries.size)
        val indicesNeedingTagExtraction = mutableListOf<Int>()

        for ((index, entry) in discoveredEntries.withIndex()) {
            val uriStr = entry.fileUri.toString()
            val matchedMediaStore = entry.resolvedFilePath?.lowercase()?.let { mediaByPath[it] }
                ?: mediaByFileName[entry.displayName.lowercase()]

            if (matchedMediaStore != null) {
                tracks.add(
                    matchedMediaStore.copy(
                        folderPath = rootFolderName,
                        filePath = entry.resolvedFilePath ?: matchedMediaStore.filePath
                    )
                )
                continue
            }

            val cached = metadataCache[uriStr]
            tracks.add(buildTrackFromEntryAndMetadata(entry, rootFolderName, cached))
            if (cached == null) {
                indicesNeedingTagExtraction.add(index)
            }
        }

        // Emit and checkpoint Phase 1 immediately so abrupt app kill preserves discovered folders
        onIncrementalBatch?.invoke(tracks.toList(), true)

        // === Phase 2: Bounded 4-worker ID3/Vorbis metadata refinement ===
        if (indicesNeedingTagExtraction.isNotEmpty()) {
            val semaphore = Semaphore(4)
            for (chunk in indicesNeedingTagExtraction.chunked(24)) {
                val results = coroutineScope {
                    chunk.map { idx ->
                        async(Dispatchers.IO) {
                            semaphore.withPermit {
                                val entry = discoveredEntries[idx]
                                idx to extractMetadataSafely(entry.fileUri)
                            }
                        }
                    }.awaitAll()
                }
                for ((idx, extracted) in results) {
                    val entry = discoveredEntries[idx]
                    val uriStr = entry.fileUri.toString()
                    if (extracted != null) {
                        metadataCache[uriStr] = extracted
                        tracks[idx] = buildTrackFromEntryAndMetadata(entry, rootFolderName, extracted)
                    } else {
                        // Cache fallback so unreadable/corrupt files are not retried endlessly
                        val fallbackTrack = tracks[idx]
                        metadataCache[uriStr] = CachedTagMetadata(
                            title = fallbackTrack.title,
                            artist = fallbackTrack.artist,
                            album = fallbackTrack.album,
                            genre = fallbackTrack.genre,
                            durationMs = fallbackTrack.durationMs,
                            cdTrackTag = null,
                            discTag = null,
                            mimeType = fallbackTrack.mimeType
                        )
                    }
                }
                onIncrementalBatch?.invoke(tracks.toList(), true)
            }
        }

        return tracks
    }

    /**
     * Extracts ID3/Vorbis metadata from [fileUri] with an 800ms safety timeout so corrupt or
     * stalled files never hang the library scan.
     */
    suspend fun extractMetadataSafely(fileUri: Uri): CachedTagMetadata? {
        return withTimeoutOrNull(800L) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, fileUri)
                val title = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()
                val artist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim()
                    ?: retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)?.trim()
                val album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim()
                val genre = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)?.trim()
                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                val cdTrackTag = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)?.trim()
                val discTag = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)?.trim()
                val mimeType = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)?.trim()
                CachedTagMetadata(
                    title = title,
                    artist = artist,
                    album = album,
                    genre = genre,
                    durationMs = durationMs,
                    cdTrackTag = cdTrackTag,
                    discTag = discTag,
                    mimeType = mimeType
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Could not extract ID3 tags from $fileUri", t)
                null
            } finally {
                try {
                    retriever.release()
                } catch (_: Throwable) {}
            }
        }
    }

    // === Discovery Strategy Implementations ===

    private fun discoverViaDocumentsContract(
        uri: Uri,
        rootFolderName: String,
        discoveredEntries: MutableList<DiscoveredAudioEntry>,
        seenUris: MutableSet<String>,
        folderUriStr: String
    ) {
        try {
            if (!DocumentsContract.isTreeUri(uri)) return
            val rootDocId = DocumentsContract.getTreeDocumentId(uri)
            val visitedDocs = mutableSetOf<String>()

            fun traverse(docId: String, currentFolderName: String, parentFolderName: String?, depth: Int) {
                if (depth > 12 || !visitedDocs.add(docId)) return
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(uri, docId)
                val projection = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                )
                context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                    val docIdCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)

                    while (c.moveToNext()) {
                        val childDocId = c.safeString(docIdCol) ?: continue
                        val childName = c.safeString(nameCol)?.takeIf { it.isNotBlank() }
                            ?: childDocId.substringAfterLast('/').substringAfterLast(':')
                        val childMime = c.safeString(mimeCol)

                        if (childMime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            traverse(
                                docId = childDocId,
                                currentFolderName = childName.ifBlank { currentFolderName },
                                parentFolderName = currentFolderName,
                                depth = depth + 1
                            )
                        } else if (TrackMetadataParser.isAudioFile(childMime, childName)) {
                            val fileUri = DocumentsContract.buildDocumentUriUsingTree(uri, childDocId)
                            if (seenUris.add(fileUri.toString())) {
                                discoveredEntries.add(
                                    DiscoveredAudioEntry(
                                        fileUri = fileUri,
                                        displayName = childName.ifBlank { "Unknown" },
                                        mimeType = childMime,
                                        parentFolderName = currentFolderName,
                                        grandParentFolderName = parentFolderName,
                                        resolvedFilePath = TrackMetadataParser.resolveFilePathFromDocId(childDocId)
                                    )
                                )
                            }
                        }
                    }
                }
            }

            traverse(rootDocId, rootFolderName, null, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "DocumentsContract tree scan fallback for $folderUriStr", t)
        }
    }

    private fun discoverViaDocumentFile(
        uri: Uri,
        rootFolderName: String,
        discoveredEntries: MutableList<DiscoveredAudioEntry>,
        seenUris: MutableSet<String>,
        folderUriStr: String
    ) {
        try {
            val rootDoc = DocumentFile.fromTreeUri(context, uri) ?: return
            val visitedDocUris = mutableSetOf<String>()

            fun scanDocFolder(currentFolder: DocumentFile, currentFolderName: String, parentFolderName: String?, depth: Int) {
                if (depth > 12 || !visitedDocUris.add(currentFolder.uri.toString())) return
                for (docFile in currentFolder.listFiles()) {
                    val name = docFile.name ?: docFile.uri.lastPathSegment?.substringAfterLast('/') ?: "Unknown"
                    val mime = docFile.type
                    if (docFile.isDirectory) {
                        scanDocFolder(docFile, name, currentFolderName, depth + 1)
                    } else if (TrackMetadataParser.isAudioFile(mime, name)) {
                        val fileUri = docFile.uri
                        if (seenUris.add(fileUri.toString())) {
                            val docId = try {
                                DocumentsContract.getDocumentId(fileUri)
                            } catch (_: Throwable) {
                                null
                            }
                            discoveredEntries.add(
                                DiscoveredAudioEntry(
                                    fileUri = fileUri,
                                    displayName = name,
                                    mimeType = mime,
                                    parentFolderName = currentFolderName,
                                    grandParentFolderName = parentFolderName,
                                    resolvedFilePath = docId?.let { TrackMetadataParser.resolveFilePathFromDocId(it) }
                                )
                            )
                        }
                    }
                }
            }

            scanDocFolder(rootDoc, rootFolderName, null, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "DocumentFile fallback failed for $folderUriStr", t)
        }
    }

    private fun discoverViaLocalFiles(
        localRootDir: File,
        rootFolderName: String,
        discoveredEntries: MutableList<DiscoveredAudioEntry>,
        seenUris: MutableSet<String>,
        folderUriStr: String
    ) {
        try {
            fun scanJavaDir(dir: File, parentName: String?, depth: Int) {
                if (depth > 12) return
                val files = dir.listFiles() ?: return
                for (f in files) {
                    if (f.isDirectory) {
                        scanJavaDir(f, dir.name, depth + 1)
                    } else if (f.isFile && TrackMetadataParser.isAudioFile(null, f.name)) {
                        val fUri = Uri.fromFile(f)
                        if (seenUris.add(fUri.toString())) {
                            discoveredEntries.add(
                                DiscoveredAudioEntry(
                                    fileUri = fUri,
                                    displayName = f.name,
                                    mimeType = TrackMetadataParser.guessMimeTypeFromName(f.name),
                                    parentFolderName = dir.name.ifBlank { rootFolderName },
                                    grandParentFolderName = parentName,
                                    resolvedFilePath = f.absolutePath
                                )
                            )
                        }
                    }
                }
            }
            scanJavaDir(localRootDir, null, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "Java File fallback failed for $folderUriStr", t)
        }
    }

    private fun buildTrackFromEntryAndMetadata(
        entry: DiscoveredAudioEntry,
        rootFolderName: String,
        cached: CachedTagMetadata?
    ): Track {
        val nameWithoutExt = entry.displayName.substringBeforeLast('.')
        val cleanedFileTitle = TrackMetadataParser.cleanTrackTitleFromFilename(nameWithoutExt)

        val parentIsDiscFolder = TrackMetadataParser.DISC_FOLDER_REGEX.containsMatchIn(entry.parentFolderName)
        val inferredAlbum = if (parentIsDiscFolder) {
            entry.grandParentFolderName?.takeIf { it.isNotBlank() } ?: rootFolderName
        } else {
            entry.parentFolderName.ifBlank { rootFolderName }
        }

        val title = cached?.title?.takeIf { it.isNotBlank() } ?: cleanedFileTitle.ifBlank { nameWithoutExt }
        val artist = cached?.artist?.takeIf { it.isNotBlank() && !it.contains("<unknown>", ignoreCase = true) }
            ?: "Unknown Artist"
        val album = cached?.album?.takeIf { it.isNotBlank() && !it.contains("<unknown>", ignoreCase = true) }
            ?: inferredAlbum
        val genre = cached?.genre?.takeIf { it.isNotBlank() && !it.contains("<unknown>", ignoreCase = true) }
            ?: "General"
        val durationMs = cached?.durationMs ?: 0L
        val mimeType = cached?.mimeType?.takeIf { it.isNotBlank() }
            ?: entry.mimeType?.takeIf { it.isNotBlank() }
            ?: TrackMetadataParser.guessMimeTypeFromName(entry.displayName)

        val (discNum, trackNum) = TrackMetadataParser.parseDiscAndTrackNumbers(
            rawTrackColumn = null,
            cdTrackTag = cached?.cdTrackTag,
            discNumberTag = cached?.discTag,
            filePathOrName = entry.resolvedFilePath ?: entry.displayName,
            parentFolderName = entry.parentFolderName
        )

        val ext = entry.displayName.substringAfterLast('.', "").lowercase()
        val isWav = ext == "wav" || mimeType.contains("wav", ignoreCase = true) || ext == "mid" || ext == "midi"
        val hasArtwork = !isWav && ext in ARTWORK_EXTENSIONS

        val uriStr = entry.fileUri.toString()
        return Track(
            id = "folder_${uriStr.hashCode()}",
            title = title,
            artist = artist,
            album = album,
            genre = genre,
            trackNumber = trackNum,
            discNumber = discNum,
            durationMs = durationMs,
            uri = uriStr,
            filePath = entry.resolvedFilePath,
            mimeType = mimeType,
            folderPath = rootFolderName,
            hasEmbeddedArtwork = hasArtwork
        )
    }

    companion object {
        private const val TAG = "SafFolderScanner"
        private val ARTWORK_EXTENSIONS = setOf("mp3", "flac", "m4a", "ogg", "opus", "aac", "mp4")
    }
}
