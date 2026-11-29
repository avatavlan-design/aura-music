package org.anmon.data

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.anmon.model.Playlist
import org.anmon.model.Track
import java.io.File

/**
 * Discovers, parses, and imports `.m3u` / `.m3u8` playlists across internal app directories,
 * `MediaStore`, user-selected SAF folders, and public external storage.
 */
internal class M3uPlaylistCoordinator(private val context: Context) {

    /**
     * Scans all accessible storage locations for `.m3u`/`.m3u8` playlists and resolves their
     * entries against [allFoundTracks].
     */
    fun scanM3uPlaylists(
        allFoundTracks: List<Track>,
        includedFolders: List<String>
    ): List<Playlist> {
        val m3uList = mutableListOf<Playlist>()
        val visitedPaths = mutableSetOf<String>()

        fun processM3uFile(file: File) {
            if (!file.exists() || !file.isFile) return
            val canonical = try { file.canonicalPath } catch (_: Exception) { file.absolutePath }
            if (!visitedPaths.add(canonical)) return

            try {
                val content = file.readText()
                val entries = M3uParser.parse(content)
                val trackIds = M3uParser.resolveTracks(entries, file.parentFile, allFoundTracks)
                val plName = file.nameWithoutExtension.replace('_', ' ')
                m3uList.add(
                    Playlist(
                        id = "m3u_${canonical.hashCode()}",
                        name = plName,
                        trackIds = trackIds,
                        createdDate = file.lastModified(),
                        isM3u = true,
                        filePath = canonical
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "Error reading M3U file: ${file.absolutePath}", e)
            }
        }

        // 1. Internal sample_music (only exists when user library is empty) & imported_m3u folders
        scanLocalDirectoryForM3u(File(context.filesDir, "sample_music"), ::processM3uFile)
        scanLocalDirectoryForM3u(File(context.filesDir, "imported_m3u"), ::processM3uFile)

        // 2. MediaStore Files table lookup
        try {
            val projection = arrayOf(
                MediaStore.Files.FileColumns._ID,
                MediaStore.Files.FileColumns.DISPLAY_NAME,
                MediaStore.Files.FileColumns.DATA
            )
            val selection = "${MediaStore.Files.FileColumns.DATA} LIKE '%.m3u' OR " +
                "${MediaStore.Files.FileColumns.DATA} LIKE '%.m3u8' OR " +
                "${MediaStore.Files.FileColumns.MIME_TYPE} = 'audio/x-mpegurl'"
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
            } else {
                MediaStore.Files.getContentUri("external")
            }
            context.contentResolver.query(collection, projection, selection, null, null)?.use { cursor ->
                val dataCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                if (dataCol >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.safeString(dataCol)?.let { processM3uFile(File(it)) }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore M3U query warning", e)
        }

        // 3. User-included SAF folders
        for (folderUriStr in includedFolders) {
            try {
                val uri = Uri.parse(folderUriStr)
                val docFolder = DocumentFile.fromTreeUri(context, uri) ?: continue
                for (docFile in docFolder.listFiles()) {
                    val name = docFile.name ?: ""
                    if (docFile.isFile && isM3uFileName(name)) {
                        try {
                            context.contentResolver.openInputStream(docFile.uri)?.use { stream ->
                                val content = stream.bufferedReader().readText()
                                val entries = M3uParser.parse(content)
                                val trackIds = M3uParser.resolveTracks(entries, null, allFoundTracks)
                                val plName = name.substringBeforeLast('.').replace('_', ' ')
                                m3uList.add(
                                    Playlist(
                                        id = "m3u_tree_${docFile.uri.hashCode()}",
                                        name = plName,
                                        trackIds = trackIds,
                                        createdDate = docFile.lastModified(),
                                        isM3u = true,
                                        filePath = docFile.uri.toString()
                                    )
                                )
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error parsing M3U docFile: ${docFile.uri}", e)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error scanning included folder for M3Us", e)
            }
        }

        // 4. Public Music & app external files directories
        try {
            scanLocalDirectoryForM3u(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
                ::processM3uFile
            )
            scanLocalDirectoryForM3u(context.getExternalFilesDir(null), ::processM3uFile)
        } catch (e: Exception) {
            Log.w(TAG, "External storage M3U check error", e)
        }

        return m3uList
    }

    /**
     * Copies an imported `.m3u`/`.m3u8` document into internal app storage and resolves its tracks.
     */
    suspend fun importM3uPlaylist(
        uri: Uri,
        allTracks: List<Track>,
        playlistName: String? = null
    ): Playlist? = withContext(Dispatchers.IO) {
        try {
            val stream = context.contentResolver.openInputStream(uri) ?: return@withContext null
            val content = stream.bufferedReader().use { it.readText() }

            val name = playlistName ?: run {
                var fileName = "Imported Playlist"
                context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && cursor.moveToFirst()) {
                        fileName = cursor.safeString(nameIndex) ?: "Imported Playlist"
                    }
                }
                fileName.substringBeforeLast('.').replace('_', ' ')
            }

            val importedDir = File(context.filesDir, "imported_m3u").apply { mkdirs() }
            val localFile = File(importedDir, "${name.replace(' ', '_')}_${System.currentTimeMillis()}.m3u")
            localFile.writeText(content)

            val entries = M3uParser.parse(content)
            val resolvedIds = M3uParser.resolveTracks(entries, localFile.parentFile, allTracks)

            Playlist(
                id = "m3u_${localFile.name.hashCode()}",
                name = name,
                trackIds = resolvedIds,
                createdDate = System.currentTimeMillis(),
                isM3u = true,
                filePath = localFile.absolutePath
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to import M3U playlist", e)
            null
        }
    }

    private fun scanLocalDirectoryForM3u(dir: File?, processor: (File) -> Unit) {
        if (dir == null || !dir.exists()) return
        dir.listFiles()?.filter { isM3uFileName(it.name) }?.forEach(processor)
    }

    private fun isM3uFileName(name: String): Boolean {
        return name.endsWith(".m3u", ignoreCase = true) || name.endsWith(".m3u8", ignoreCase = true)
    }

    companion object {
        private const val TAG = "M3uPlaylistCoordinator"
    }
}
