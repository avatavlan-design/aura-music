package org.anmon.data

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.anmon.model.Album
import org.anmon.model.Artist
import org.anmon.model.Playlist
import org.anmon.model.Track
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Central public facade for Aura Music's offline audio library.
 *
 * Delegates heavy scanning and parsing work to focused collaborators:
 * - [LibraryCacheStore]: Atomic JSON snapshots of scanned tracks, folders, and extracted tags
 * - [StorageFingerprintCalculator]: Order-independent disk signature checks to skip unchanged rescans
 * - [MediaStoreScanner]: Multi-volume, fallback-projection MediaStore queries
 * - [SafFolderScanner]: 3-strategy SAF/local directory traversal + 4-worker bounded tag extraction
 * - [M3uPlaylistCoordinator]: `.m3u`/`.m3u8` discovery and import
 * - [TrackMetadataParser]: Multi-disc sorting, deduplication, and filename parsing
 *
 * **Conditional Sample Lifecycle**: Built-in synth WAV samples (~9.2 MB) are generated and displayed
 * exclusively when no real user music exists; once real device or folder audio is discovered, sample
 * tracks are hidden and their WAV files are deleted from internal storage.
 */
class MusicRepository(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val prefs = context.getSharedPreferences("aura_music_prefs", Context.MODE_PRIVATE)
    private val cacheStore = LibraryCacheStore(context)
    private val metadataCache = ConcurrentHashMap<String, CachedTagMetadata>()

    private val fingerprintCalculator = StorageFingerprintCalculator(context)
    private val mediaStoreScanner = MediaStoreScanner(context)
    private val safFolderScanner = SafFolderScanner(context, metadataCache)
    private val m3uCoordinator = M3uPlaylistCoordinator(context)

    private val scanMutex = Mutex()
    private val pendingRescanRequest = AtomicBoolean(false)

    /** Counter incremented every time a full library scan runs (used to verify cache hits in tests). */
    val fullScanCount = AtomicInteger(0)

    @Volatile
    private var lastKnownFingerprint: String = ""

    @Volatile
    private var lastKnownTagsComplete: Boolean = false

    // === Reactive Library State ===

    private val _favorites = MutableStateFlow<Set<String>>(loadFavorites())
    val favorites: StateFlow<Set<String>> = _favorites.asStateFlow()

    private val _includedFolders = MutableStateFlow<List<String>>(loadIncludedFolders())
    val includedFolders: StateFlow<List<String>> = _includedFolders.asStateFlow()

    private val _tracks = MutableStateFlow<List<Track>>(emptyList())
    val tracks: StateFlow<List<Track>> = _tracks.asStateFlow()

    private val _userPlaylists = MutableStateFlow<List<Playlist>>(loadPlaylists())
    private val _m3uPlaylists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = combine(_userPlaylists, _m3uPlaylists) { userPls, m3uPls ->
        val existingIds = userPls.map { it.id }.toSet()
        val nonDuplicateM3us = m3uPls.filterNot { existingIds.contains(it.id) }
        userPls + nonDuplicateM3us
    }.stateIn(scope, SharingStarted.Eagerly, _userPlaylists.value)

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    val favoriteTracks: StateFlow<List<Track>> = _tracks.map { allTracks ->
        val favSet = _favorites.value
        allTracks.filter { favSet.contains(it.id) }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val albums: StateFlow<List<Album>> = _tracks.map { trackList ->
        val usedIds = mutableSetOf<String>()
        trackList.groupBy { it.album.trim().ifEmpty { "Unknown Album" } }
            .map { (albumTitle, albumTracks) ->
                val sortedAlbumTracks = sortAlbumTracks(albumTracks)
                val primaryArtist = sortedAlbumTracks.firstOrNull()?.artist ?: "Unknown Artist"
                val baseId = albumTitle.lowercase().replace(" ", "_").ifEmpty { "unknown_album" }
                var uniqueId = baseId
                var counter = 2
                while (!usedIds.add(uniqueId)) {
                    uniqueId = "${baseId}_$counter"
                    counter++
                }
                Album(
                    id = uniqueId,
                    title = albumTitle,
                    artist = primaryArtist,
                    trackCount = sortedAlbumTracks.size,
                    totalDurationMs = sortedAlbumTracks.sumOf { it.durationMs },
                    tracks = sortedAlbumTracks
                )
            }
            .sortedBy { it.title.lowercase() }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    val artists: StateFlow<List<Artist>> = _tracks.map { trackList ->
        val usedIds = mutableSetOf<String>()
        trackList.groupBy { it.artist.trim().ifEmpty { "Unknown Artist" } }
            .map { (artistName, artistTracks) ->
                val albumCount = artistTracks.map { it.album }.distinct().size
                val baseId = artistName.lowercase().replace(" ", "_").ifEmpty { "unknown_artist" }
                var uniqueId = baseId
                var counter = 2
                while (!usedIds.add(uniqueId)) {
                    uniqueId = "${baseId}_$counter"
                    counter++
                }
                Artist(
                    id = uniqueId,
                    name = artistName,
                    trackCount = artistTracks.size,
                    albumCount = albumCount,
                    tracks = artistTracks.sortedBy { it.title.lowercase() }
                )
            }
            .sortedBy { it.name.lowercase() }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        // 1. Hydrate cached ID3 tags, folders, tracks & playlists synchronously on launch
        cacheStore.loadTagCache(metadataCache)
        val cachedSnapshot = cacheStore.loadLibraryCache(_favorites.value)
        if (cachedSnapshot != null) {
            if (_includedFolders.value.isEmpty() && cachedSnapshot.includedFolders.isNotEmpty()) {
                _includedFolders.value = cachedSnapshot.includedFolders
                saveIncludedFolders(cachedSnapshot.includedFolders)
            }
            lastKnownFingerprint = cachedSnapshot.fingerprint
            lastKnownTagsComplete = cachedSnapshot.tagsComplete
            if (cachedSnapshot.tracks.isNotEmpty()) {
                publishTracks(stripSamplesIfRealMusicExists(cachedSnapshot.tracks))
            }
            if (cachedSnapshot.m3uPlaylists.isNotEmpty()) {
                _m3uPlaylists.value = cachedSnapshot.m3uPlaylists
            }
        }

        // 2. Verify storage fingerprint asynchronously; only rescan if disk or folder list changed
        scope.launch {
            ensureLibraryUpToDate()
        }
    }

    // === Cache Lifecycle & Fingerprinting ===

    /**
     * Synchronously flushes current tracks, included folders, and extracted tags to disk.
     * Invoked from `Activity.onStop()` so killing the app never loses scanned progress.
     */
    fun flushCacheNow() {
        val currentTracks = _tracks.value
        if (currentTracks.isEmpty()) return
        try {
            if (metadataCache.isNotEmpty()) {
                cacheStore.saveTagCache(metadataCache)
            }
            cacheStore.saveLibraryCache(
                fingerprint = lastKnownFingerprint,
                tagsComplete = lastKnownTagsComplete,
                includedFolders = _includedFolders.value,
                tracks = currentTracks,
                m3uPlaylists = _m3uPlaylists.value
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed flushing library cache", t)
        }
    }

    /**
     * Checks whether the cached library matches the current disk & folder fingerprint.
     * Returns `true` if a full rescan ran, or `false` if the persisted cache was reused.
     */
    suspend fun ensureLibraryUpToDate(): Boolean = withContext(Dispatchers.IO) {
        val cached = cacheStore.loadLibraryCache(_favorites.value)
        if (cached == null || cached.tracks.isEmpty()) {
            rescanLibrary()
            return@withContext true
        }

        val normalizedCachedTracks = stripSamplesIfRealMusicExists(cached.tracks)
        val hasRealTracks = normalizedCachedTracks.any { !it.id.startsWith("sample_") }

        if (_tracks.value.isEmpty()) {
            publishTracks(normalizedCachedTracks)
            if (cached.m3uPlaylists.isNotEmpty()) {
                _m3uPlaylists.value = cached.m3uPlaylists
            }
        }

        val currentFingerprint = computeStorageFingerprint()
        if (cached.fingerprint.isNotBlank() && cached.fingerprint == currentFingerprint) {
            lastKnownFingerprint = currentFingerprint
            lastKnownTagsComplete = cached.tagsComplete

            if (hasRealTracks) {
                SampleAudioGenerator.deleteSampleTracksIfPresent(context)
            } else {
                try {
                    SampleAudioGenerator.ensureSampleTracks(context)
                } catch (_: Throwable) {}
            }

            if (!cached.tagsComplete) {
                resumePendingTagExtraction(currentFingerprint)
            }
            return@withContext false
        }

        rescanLibrary()
        return@withContext true
    }

    /** Computes the current order-independent storage fingerprint for MediaStore + included folders. */
    fun computeStorageFingerprint(): String {
        return fingerprintCalculator.computeStorageFingerprint(_includedFolders.value)
    }

    // === Full Library Scanning & Tag Recovery ===

    /** Performs a serialized full rescan of MediaStore, user folders, and M3U playlists. */
    suspend fun rescanLibrary() = withContext(Dispatchers.IO) {
        pendingRescanRequest.set(true)
        if (!scanMutex.tryLock()) {
            scanMutex.withLock {
                if (pendingRescanRequest.getAndSet(false)) {
                    try {
                        _isScanning.value = true
                        performRescanInternal()
                    } finally {
                        _isScanning.value = false
                    }
                }
            }
            return@withContext
        }

        try {
            _isScanning.value = true
            while (pendingRescanRequest.getAndSet(false)) {
                performRescanInternal()
            }
        } finally {
            _isScanning.value = false
            scanMutex.unlock()
        }
    }

    private suspend fun performRescanInternal() {
        fullScanCount.incrementAndGet()
        val foldersSnapshot = _includedFolders.value.toList()
        val scanFingerprint = computeStorageFingerprint()
        lastKnownFingerprint = scanFingerprint
        lastKnownTagsComplete = false

        // Keep cached tracks from unscanned included folders visible while rescanning
        val existingTracksSnapshot = _tracks.value.filterNot { it.id.startsWith("sample_") }
        val remainingFolderNames = foldersSnapshot
            .map { resolveFolderDisplayName(context, it) }
            .toMutableSet()

        fun buildNonDestructiveDisplayList(currentFound: List<Track>): List<Track> {
            if (remainingFolderNames.isEmpty() || existingTracksSnapshot.isEmpty()) {
                return currentFound
            }
            val preservedTracks = existingTracksSnapshot.filter { remainingFolderNames.contains(it.folderPath) }
            return if (preservedTracks.isEmpty()) {
                currentFound
            } else {
                mergeTracksDeduplicated(
                    baseTracks = currentFound,
                    incomingTracks = preservedTracks,
                    preferIncomingFolderPath = false
                )
            }
        }

        var realFound = mutableListOf<Track>()

        // 1. Query device MediaStore
        val mediaStoreTracks = try {
            mediaStoreScanner.queryMediaStore()
        } catch (t: Throwable) {
            Log.e(TAG, "Error querying MediaStore", t)
            emptyList()
        }

        if (mediaStoreTracks.isNotEmpty()) {
            realFound = mergeTracksDeduplicated(
                baseTracks = realFound,
                incomingTracks = mediaStoreTracks,
                preferIncomingFolderPath = false
            ).toMutableList()
            publishTracks(buildNonDestructiveDisplayList(realFound))
        }

        // 2. Scan user-included folders (SAF & local directories) with incremental checkpoints
        for (folderUriStr in foldersSnapshot) {
            val folderName = resolveFolderDisplayName(context, folderUriStr)
            try {
                val folderTracks = safFolderScanner.scanFolder(
                    folderUriStr = folderUriStr,
                    mediaStoreTracks = mediaStoreTracks,
                    onIncrementalBatch = { partialFolderTracks, persistCheckpoint ->
                        remainingFolderNames.remove(folderName)
                        val mergedPartial = mergeTracksDeduplicated(
                            baseTracks = realFound,
                            incomingTracks = partialFolderTracks,
                            preferIncomingFolderPath = true
                        )
                        publishTracks(buildNonDestructiveDisplayList(mergedPartial))
                        if (persistCheckpoint) {
                            cacheStore.saveTagCache(metadataCache)
                            cacheStore.saveLibraryCache(
                                fingerprint = scanFingerprint,
                                tagsComplete = false,
                                includedFolders = foldersSnapshot,
                                tracks = _tracks.value,
                                m3uPlaylists = _m3uPlaylists.value
                            )
                        }
                    }
                )
                remainingFolderNames.remove(folderName)
                if (folderTracks.isNotEmpty()) {
                    realFound = mergeTracksDeduplicated(
                        baseTracks = realFound,
                        incomingTracks = folderTracks,
                        preferIncomingFolderPath = true
                    ).toMutableList()
                    publishTracks(buildNonDestructiveDisplayList(realFound))
                    cacheStore.saveTagCache(metadataCache)
                    cacheStore.saveLibraryCache(
                        fingerprint = scanFingerprint,
                        tagsComplete = false,
                        includedFolders = foldersSnapshot,
                        tracks = _tracks.value,
                        m3uPlaylists = _m3uPlaylists.value
                    )
                }
            } catch (t: Throwable) {
                remainingFolderNames.remove(folderName)
                Log.e(TAG, "Error scanning folder: $folderUriStr", t)
            }
        }

        // 3. Conditional built-in sample tracks: keep ONLY when real library is empty; delete ~9.2 MB WAVs otherwise
        val finalTracks: List<Track> = if (realFound.isNotEmpty()) {
            SampleAudioGenerator.deleteSampleTracksIfPresent(context)
            realFound
        } else {
            try {
                SampleAudioGenerator.ensureSampleTracks(context)
            } catch (t: Throwable) {
                Log.e(TAG, "Error generating fallback sample tracks", t)
                emptyList()
            }
        }

        publishTracks(finalTracks)

        val finalFingerprint = computeStorageFingerprint()
        lastKnownFingerprint = finalFingerprint
        lastKnownTagsComplete = true
        cacheStore.saveTagCache(metadataCache)
        cacheStore.saveLibraryCache(
            fingerprint = finalFingerprint,
            tagsComplete = true,
            includedFolders = _includedFolders.value,
            tracks = _tracks.value,
            m3uPlaylists = _m3uPlaylists.value
        )

        // 4. Discover M3U/M3U8 playlists and persist final cache snapshot
        try {
            val m3uPlaylists = m3uCoordinator.scanM3uPlaylists(_tracks.value, _includedFolders.value)
            _m3uPlaylists.value = m3uPlaylists
            cacheStore.saveLibraryCache(
                fingerprint = finalFingerprint,
                tagsComplete = true,
                includedFolders = _includedFolders.value,
                tracks = _tracks.value,
                m3uPlaylists = m3uPlaylists
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Error discovering M3U playlists", t)
        }
    }

    private suspend fun resumePendingTagExtraction(fingerprint: String) = withContext(Dispatchers.IO) {
        if (!scanMutex.tryLock()) return@withContext
        try {
            val workingTracks = _tracks.value.toMutableList()
            val pendingIndices = workingTracks.indices.filter { idx ->
                val t = workingTracks[idx]
                t.id.startsWith("folder_") && !metadataCache.containsKey(t.uri)
            }
            if (pendingIndices.isEmpty()) {
                lastKnownTagsComplete = true
                lastKnownFingerprint = fingerprint
                cacheStore.saveLibraryCache(
                    fingerprint = fingerprint,
                    tagsComplete = true,
                    includedFolders = _includedFolders.value,
                    tracks = _tracks.value,
                    m3uPlaylists = _m3uPlaylists.value
                )
                return@withContext
            }

            _isScanning.value = true
            val semaphore = Semaphore(4)
            var processed = 0
            for (chunk in pendingIndices.chunked(24)) {
                val results = coroutineScope {
                    chunk.map { idx ->
                        async(Dispatchers.IO) {
                            semaphore.withPermit {
                                val track = workingTracks[idx]
                                idx to safFolderScanner.extractMetadataSafely(Uri.parse(track.uri))
                            }
                        }
                    }.awaitAll()
                }
                var anyUpdated = false
                for ((idx, extracted) in results) {
                    val track = workingTracks[idx]
                    metadataCache[track.uri] = extracted ?: CachedTagMetadata(
                        title = track.title,
                        artist = track.artist,
                        album = track.album,
                        genre = track.genre,
                        durationMs = track.durationMs,
                        cdTrackTag = null,
                        discTag = null,
                        mimeType = track.mimeType
                    )
                    if (extracted != null) {
                        val (discNum, trackNum) = parseDiscAndTrackNumbers(
                            rawTrackColumn = null,
                            cdTrackTag = extracted.cdTrackTag,
                            discNumberTag = extracted.discTag,
                            filePathOrName = track.filePath ?: track.title,
                            parentFolderName = track.folderPath
                        )
                        workingTracks[idx] = track.copy(
                            title = extracted.title?.takeIf { it.isNotBlank() } ?: track.title,
                            artist = extracted.artist?.takeIf { it.isNotBlank() && !it.contains("<unknown>", ignoreCase = true) } ?: track.artist,
                            album = extracted.album?.takeIf { it.isNotBlank() && !it.contains("<unknown>", ignoreCase = true) } ?: track.album,
                            genre = extracted.genre?.takeIf { it.isNotBlank() && !it.contains("<unknown>", ignoreCase = true) } ?: track.genre,
                            durationMs = extracted.durationMs ?: track.durationMs,
                            mimeType = extracted.mimeType?.takeIf { it.isNotBlank() } ?: track.mimeType,
                            discNumber = discNum,
                            trackNumber = trackNum
                        )
                        anyUpdated = true
                    }
                    processed++
                }
                if (anyUpdated) publishTracks(workingTracks)
                cacheStore.saveTagCache(metadataCache)
                cacheStore.saveLibraryCache(
                    fingerprint = fingerprint,
                    tagsComplete = processed >= pendingIndices.size,
                    includedFolders = _includedFolders.value,
                    tracks = _tracks.value,
                    m3uPlaylists = _m3uPlaylists.value
                )
            }

            lastKnownFingerprint = fingerprint
            lastKnownTagsComplete = true
            cacheStore.saveTagCache(metadataCache)
            cacheStore.saveLibraryCache(
                fingerprint = fingerprint,
                tagsComplete = true,
                includedFolders = _includedFolders.value,
                tracks = _tracks.value,
                m3uPlaylists = _m3uPlaylists.value
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Error resuming tag extraction", t)
        } finally {
            _isScanning.value = false
            scanMutex.unlock()
        }
    }

    private fun stripSamplesIfRealMusicExists(tracks: List<Track>): List<Track> {
        val realTracks = tracks.filterNot { it.id.startsWith("sample_") }
        return if (realTracks.isNotEmpty()) realTracks else tracks
    }

    private fun publishTracks(rawTracks: List<Track>) {
        val favSet = _favorites.value
        val usedIds = mutableSetOf<String>()
        val mapped = rawTracks.map { track ->
            var safeId = track.id
            var suffix = 2
            while (!usedIds.add(safeId)) {
                safeId = "${track.id}_$suffix"
                suffix++
            }
            track.copy(
                id = safeId,
                isFavorite = favSet.contains(safeId) || favSet.contains(track.id)
            )
        }
        _tracks.value = mapped
    }

    // === Favorites, Folders & Playlists Mutations ===

    fun toggleFavorite(trackId: String) {
        val current = _favorites.value.toMutableSet()
        if (!current.add(trackId)) current.remove(trackId)
        _favorites.value = current
        saveFavorites(current)

        _tracks.value = _tracks.value.map { track ->
            if (track.id == trackId) track.copy(isFavorite = current.contains(trackId)) else track
        }
    }

    fun addIncludedFolder(folderUriStr: String) {
        val current = _includedFolders.value.toMutableList()
        if (!current.contains(folderUriStr)) {
            current.add(folderUriStr)
            _includedFolders.value = current
            saveIncludedFolders(current)
        }
        scope.launch { rescanLibrary() }
    }

    suspend fun addIncludedFolderAndScan(folderUriStr: String): Int {
        val current = _includedFolders.value.toMutableList()
        if (!current.contains(folderUriStr)) {
            current.add(folderUriStr)
            _includedFolders.value = current
            saveIncludedFolders(current)
        }
        rescanLibrary()
        return _tracks.value.size
    }

    fun removeIncludedFolder(folderUriStr: String) {
        val current = _includedFolders.value.toMutableList()
        if (current.remove(folderUriStr)) {
            val removedFolderName = resolveFolderDisplayName(context, folderUriStr)
            _includedFolders.value = current
            saveIncludedFolders(current)
            val remaining = _tracks.value.filterNot { it.folderPath == removedFolderName }
            _tracks.value = remaining
            scope.launch(Dispatchers.IO) {
                cacheStore.saveLibraryCache(
                    fingerprint = "",
                    tagsComplete = lastKnownTagsComplete,
                    includedFolders = current,
                    tracks = remaining,
                    m3uPlaylists = _m3uPlaylists.value
                )
                rescanLibrary()
            }
        }
    }

    fun createPlaylist(name: String, trackIds: List<String> = emptyList()) {
        val newPlaylist = Playlist(
            id = "pl_${System.currentTimeMillis()}",
            name = name,
            trackIds = trackIds
        )
        val current = _userPlaylists.value + newPlaylist
        _userPlaylists.value = current
        savePlaylists(current)
    }

    fun addTrackToPlaylist(playlistId: String, trackId: String) {
        val currentUsers = _userPlaylists.value.map { pl ->
            if (pl.id == playlistId && !pl.trackIds.contains(trackId)) {
                pl.copy(trackIds = pl.trackIds + trackId)
            } else pl
        }
        _userPlaylists.value = currentUsers
        savePlaylists(currentUsers)

        _m3uPlaylists.value = _m3uPlaylists.value.map { pl ->
            if (pl.id == playlistId && !pl.trackIds.contains(trackId)) {
                pl.copy(trackIds = pl.trackIds + trackId)
            } else pl
        }
    }

    fun removeTrackFromPlaylist(playlistId: String, trackId: String) {
        val currentUsers = _userPlaylists.value.map { pl ->
            if (pl.id == playlistId) pl.copy(trackIds = pl.trackIds.filter { it != trackId }) else pl
        }
        _userPlaylists.value = currentUsers
        savePlaylists(currentUsers)

        _m3uPlaylists.value = _m3uPlaylists.value.map { pl ->
            if (pl.id == playlistId) pl.copy(trackIds = pl.trackIds.filter { it != trackId }) else pl
        }
    }

    fun deletePlaylist(playlistId: String) {
        val currentUsers = _userPlaylists.value.toMutableList()
        if (currentUsers.removeAll { it.id == playlistId }) {
            _userPlaylists.value = currentUsers
            savePlaylists(currentUsers)
            return
        }

        val currentM3us = _m3uPlaylists.value.toMutableList()
        val targetM3u = currentM3us.find { it.id == playlistId } ?: return
        if (targetM3u.filePath != null && !targetM3u.filePath.startsWith("content:")) {
            try {
                File(targetM3u.filePath).delete()
            } catch (e: Exception) {
                Log.w(TAG, "Could not delete playlist file", e)
            }
        }
        currentM3us.remove(targetM3u)
        _m3uPlaylists.value = currentM3us
    }

    suspend fun importM3uPlaylist(uri: Uri, playlistName: String? = null): Playlist? {
        val imported = m3uCoordinator.importM3uPlaylist(uri, _tracks.value, playlistName) ?: return null
        val current = _m3uPlaylists.value.toMutableList()
        current.removeAll { it.id == imported.id }
        current.add(0, imported)
        _m3uPlaylists.value = current
        return imported
    }

    // === SharedPreferences Helpers ===

    private fun loadFavorites(): Set<String> = prefs.getStringSet("favorite_ids", emptySet()) ?: emptySet()

    private fun saveFavorites(favs: Set<String>) {
        prefs.edit().putStringSet("favorite_ids", favs).apply()
    }

    private fun loadIncludedFolders(): List<String> {
        val json = prefs.getString("included_folders", "[]") ?: "[]"
        return try {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { i ->
                array.optString(i, "").takeIf { it.isNotBlank() }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveIncludedFolders(folders: List<String>) {
        val array = JSONArray()
        folders.forEach { array.put(it) }
        // Synchronous commit() ensures newly selected folders survive immediate app kills
        prefs.edit().putString("included_folders", array.toString()).commit()
    }

    private fun loadPlaylists(): List<Playlist> {
        val json = prefs.getString("user_playlists", null) ?: return emptyList()
        return try {
            val array = JSONArray(json)
            val list = mutableListOf<Playlist>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val trackIdsArr = obj.getJSONArray("trackIds")
                val trackIds = (0 until trackIdsArr.length()).map { j -> trackIdsArr.getString(j) }
                list.add(
                    Playlist(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        trackIds = trackIds,
                        createdDate = obj.optLong("createdDate", System.currentTimeMillis())
                    )
                )
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun savePlaylists(playlists: List<Playlist>) {
        val array = JSONArray()
        for (pl in playlists) {
            val obj = JSONObject().apply {
                put("id", pl.id)
                put("name", pl.name)
                put("createdDate", pl.createdDate)
                val trackIdsArr = JSONArray()
                pl.trackIds.forEach { trackIdsArr.put(it) }
                put("trackIds", trackIdsArr)
            }
            array.put(obj)
        }
        prefs.edit().putString("user_playlists", array.toString()).apply()
    }

    // === Public Static Facade Delegators (Backward Compatibility for Callers & Tests) ===

    companion object {
        private const val TAG = "MusicRepository"

        fun isSameTrack(a: Track, b: Track): Boolean = TrackMetadataParser.isSameTrack(a, b)

        fun mergeTracksDeduplicated(
            baseTracks: List<Track>,
            incomingTracks: List<Track>,
            preferIncomingFolderPath: Boolean = false
        ): List<Track> = TrackMetadataParser.mergeTracksDeduplicated(baseTracks, incomingTracks, preferIncomingFolderPath)

        fun resolveFolderDisplayName(context: Context, folderUriStr: String): String =
            TrackMetadataParser.resolveFolderDisplayName(context, folderUriStr)

        fun resolveFilePathFromDocId(docId: String): String? =
            TrackMetadataParser.resolveFilePathFromDocId(docId)

        fun resolveLocalDirectoryFromUri(uri: Uri): File? =
            TrackMetadataParser.resolveLocalDirectoryFromUri(uri)

        fun cleanTrackTitleFromFilename(nameWithoutExt: String): String =
            TrackMetadataParser.cleanTrackTitleFromFilename(nameWithoutExt)

        fun sortAlbumTracks(tracks: List<Track>): List<Track> =
            TrackMetadataParser.sortAlbumTracks(tracks)

        fun parseDiscAndTrackNumbers(
            rawTrackColumn: Int? = null,
            cdTrackTag: String? = null,
            discNumberTag: String? = null,
            filePathOrName: String? = null,
            parentFolderName: String? = null
        ): Pair<Int, Int> = TrackMetadataParser.parseDiscAndTrackNumbers(
            rawTrackColumn = rawTrackColumn,
            cdTrackTag = cdTrackTag,
            discNumberTag = discNumberTag,
            filePathOrName = filePathOrName,
            parentFolderName = parentFolderName
        )
    }
}
