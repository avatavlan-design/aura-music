package org.anmon.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * Computes fast, deterministic, order-independent storage fingerprints so [MusicRepository]
 * can verify whether the persisted library cache is still valid without opening audio files
 * or invoking `MediaMetadataRetriever`.
 *
 * Uses SplitMix64 commutative XOR + SUM aggregation over file IDs, sizes, and modification
 * timestamps so filesystem or SQLite cursor ordering differences never trigger false rescans.
 */
internal class StorageFingerprintCalculator(private val context: Context) {

    /**
     * Produces a composite signature covering:
     * 1. Runtime audio read permission status
     * 2. Sorted user-included folder URIs
     * 3. MediaStore music rows (count, max ID/modified, commutative hash)
     * 4. Every included folder's audio tree signature
     */
    fun computeStorageFingerprint(includedFolders: List<String>): String {
        val sb = StringBuilder()
        sb.append("perm=").append(hasAudioReadPermission()).append(';')

        val sortedFolders = includedFolders.sorted()
        sb.append("folders=").append(sortedFolders.joinToString("|")).append(';')

        appendMediaStoreSignature(sb)

        for (folderUriStr in sortedFolders) {
            sb.append("f[").append(folderUriStr).append("]=")
            sb.append(computeFolderSignature(folderUriStr)).append(';')
        }

        return sb.toString()
    }

    // === MediaStore Summary ===

    private fun appendMediaStoreSignature(sb: StringBuilder) {
        try {
            val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val projection = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DATE_MODIFIED,
                MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media.DATA,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.MIME_TYPE,
                MediaStore.Audio.Media.IS_MUSIC
            )
            var count = 0
            var maxId = 0L
            var maxModified = 0L
            var hashXor = 0L
            var hashSum = 0L

            context.contentResolver.query(collection, projection, null, null, null)?.use { c ->
                val idCol = c.getColumnIndex(MediaStore.Audio.Media._ID)
                val modCol = c.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED)
                val sizeCol = c.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val dataCol = c.getColumnIndex(MediaStore.Audio.Media.DATA)
                val nameCol = c.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                val mimeCol = c.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
                val isMusicCol = c.getColumnIndex(MediaStore.Audio.Media.IS_MUSIC)

                while (c.moveToNext()) {
                    val id = c.safeLong(idCol) ?: continue
                    val isMusic = (c.safeInt(isMusicCol) ?: 0) != 0
                    val path = c.safeString(dataCol)
                    val displayName = c.safeString(nameCol)
                    val mime = c.safeString(mimeCol)

                    if (!isMusic) {
                        if (!TrackMetadataParser.isAudioFile(mime, displayName ?: path)) continue
                        if (TrackMetadataParser.isSystemNonMusicPath(path)) continue
                    }

                    count++
                    val mod = c.safeLong(modCol) ?: 0L
                    val sz = c.safeLong(sizeCol) ?: 0L
                    if (id > maxId) maxId = id
                    if (mod > maxModified) maxModified = mod

                    val entryHash = LibraryCacheStore.mix64(
                        id xor (sz * 31L) xor (mod * 131L)
                    )
                    hashXor = hashXor xor entryHash
                    hashSum += entryHash
                }
            }

            sb.append("ms=").append(count).append(':')
                .append(maxId).append(':')
                .append(maxModified).append(':')
                .append(hashXor).append(':')
                .append(hashSum).append(';')
        } catch (_: Throwable) {
            sb.append("ms=err;")
        }
    }

    // === Included Folder Summary ===

    private fun computeFolderSignature(folderUriStr: String): String {
        val uri = try {
            Uri.parse(folderUriStr)
        } catch (_: Throwable) {
            return "invalid"
        }

        // Strategy 1: SAF DocumentsContract tree query (matches SafFolderScanner Strategy 1)
        if (DocumentsContract.isTreeUri(uri)) {
            try {
                val rootDocId = DocumentsContract.getTreeDocumentId(uri)
                val visited = mutableSetOf<String>()
                var fileCount = 0
                var dirCount = 0
                var maxMod = 0L
                var totalBytes = 0L
                var hashXor = 0L
                var hashSum = 0L
                var queriedAnyDir = false

                fun walkSaf(docId: String, depth: Int) {
                    if (depth > 12 || !visited.add(docId)) return
                    val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(uri, docId)
                    val proj = arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                        DocumentsContract.Document.COLUMN_SIZE
                    )
                    context.contentResolver.query(childrenUri, proj, null, null, null)?.use { c ->
                        queriedAnyDir = true
                        val idCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                        val nameCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                        val mimeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                        val modCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                        val sizeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                        while (c.moveToNext()) {
                            val childId = c.safeString(idCol) ?: continue
                            val name = c.safeString(nameCol)
                            val mime = c.safeString(mimeCol)
                            val mod = c.safeLong(modCol) ?: 0L
                            val sz = c.safeLong(sizeCol) ?: 0L
                            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                                dirCount++
                                walkSaf(childId, depth + 1)
                            } else if (TrackMetadataParser.isAudioFile(mime, name ?: childId)) {
                                fileCount++
                                if (mod > maxMod) maxMod = mod
                                totalBytes += sz
                                val entryHash = LibraryCacheStore.mix64(
                                    childId.hashCode().toLong() xor (sz * 31L) xor (mod * 131L)
                                )
                                hashXor = hashXor xor entryHash
                                hashSum += entryHash
                            }
                        }
                    }
                }

                walkSaf(rootDocId, 0)
                if (queriedAnyDir) {
                    return "saf:$fileCount:$dirCount:$maxMod:$totalBytes:$hashXor:$hashSum"
                }
            } catch (_: Throwable) {}
        }

        // Strategy 2: Direct local File traversal for file:// or readable mapped folders
        val localDir = TrackMetadataParser.resolveLocalDirectoryFromUri(uri)
        if (localDir != null && localDir.exists() && localDir.canRead()) {
            var fileCount = 0
            var dirCount = 0
            var maxMod = 0L
            var totalBytes = 0L
            var hashXor = 0L
            var hashSum = 0L

            fun walkDir(dir: File, depth: Int) {
                if (depth > 12) return
                val children = dir.listFiles() ?: return
                for (child in children) {
                    if (child.isDirectory) {
                        dirCount++
                        walkDir(child, depth + 1)
                    } else if (child.isFile && TrackMetadataParser.isAudioFile(null, child.name)) {
                        fileCount++
                        val cMod = child.lastModified()
                        val cLen = child.length()
                        if (cMod > maxMod) maxMod = cMod
                        totalBytes += cLen
                        val entryHash = LibraryCacheStore.mix64(
                            child.absolutePath.hashCode().toLong() xor (cLen * 31L) xor (cMod * 131L)
                        )
                        hashXor = hashXor xor entryHash
                        hashSum += entryHash
                    }
                }
            }

            walkDir(localDir, 0)
            return "local:$fileCount:$dirCount:$maxMod:$totalBytes:$hashXor:$hashSum"
        }

        // Strategy 3: DocumentFile fallback
        return try {
            val doc = DocumentFile.fromTreeUri(context, uri)
            if (doc != null) {
                val children = doc.listFiles()
                "doc:${children.size}:${doc.lastModified()}"
            } else {
                "unknown"
            }
        } catch (_: Throwable) {
            "unknown"
        }
    }

    private fun hasAudioReadPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return try {
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }
}
