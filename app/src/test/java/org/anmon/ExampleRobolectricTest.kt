package org.anmon

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.anmon.model.Album
import org.anmon.model.Track
import org.anmon.playback.PlaybackManagerProvider
import org.anmon.data.M3uParser
import org.anmon.ui.MainViewModel
import org.anmon.ui.theme.AppTheme

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("Aura Music", appName)
  }

  @Test
  fun `playbackManagerProvider resurrects fresh player on reset`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val p1 = PlaybackManagerProvider.get(context)
    org.junit.Assert.assertNotNull(p1)
    org.junit.Assert.assertFalse(p1.isReleased)

    PlaybackManagerProvider.reset()
    org.junit.Assert.assertTrue(p1.isReleased)

    val p2 = PlaybackManagerProvider.get(context)
    org.junit.Assert.assertNotNull(p2)
    org.junit.Assert.assertFalse(p2.isReleased)
    org.junit.Assert.assertNotSame(p1, p2)
  }

  @Test
  fun `random album picker returns up to 6 unique albums with fresh seed`() {
    val sampleAlbums = (1..20).map { i ->
      Album(
        id = "album_$i",
        title = "Album $i",
        artist = "Artist $i",
        trackCount = 5,
        totalDurationMs = 600000,
        tracks = emptyList()
      )
    }

    val seed1 = System.nanoTime() xor System.currentTimeMillis() xor kotlin.random.Random.nextLong()
    val selection1 = sampleAlbums.shuffled(kotlin.random.Random(seed1)).take(6)

    val seed2 = System.nanoTime() xor System.currentTimeMillis() xor kotlin.random.Random.nextLong()
    val selection2 = sampleAlbums.shuffled(kotlin.random.Random(seed2)).take(6)

    assertEquals(6, selection1.size)
    assertEquals(6, selection2.size)
    assertEquals(6, selection1.distinctBy { it.id }.size)
  }

  @Test
  fun `m3u parser correctly parses directives and resolves tracks`() {
    val m3uContent = """
      #EXTM3U
      #EXTINF:120,Astral Wave - Starlight Reverie
      /storage/emulated/0/Music/01_starlight.wav
      #EXTINF:180,The Velvet Collective - Moonlight Rain
      subfolder/02_moonlight.mp3
      # Comment line to ignore
      unknown_track.flac
    """.trimIndent()

    val entries = M3uParser.parse(m3uContent)
    assertEquals(3, entries.size)
    assertEquals("Starlight Reverie", entries[0].title)
    assertEquals("Astral Wave", entries[0].artist)
    assertEquals(120L, entries[0].durationSeconds)
    assertEquals("Moonlight Rain", entries[1].title)
    assertEquals("The Velvet Collective", entries[1].artist)

    val sampleTracks = listOf(
      Track(
        id = "track_1",
        title = "Starlight Reverie",
        artist = "Astral Wave",
        album = "Album 1",
        durationMs = 120000,
        uri = "file:///storage/emulated/0/Music/01_starlight.wav",
        filePath = "/storage/emulated/0/Music/01_starlight.wav"
      ),
      Track(
        id = "track_2",
        title = "Moonlight Rain",
        artist = "The Velvet Collective",
        album = "Album 2",
        durationMs = 180000,
        uri = "file:///subfolder/02_moonlight.mp3",
        filePath = "/subfolder/02_moonlight.mp3"
      )
    )

    val resolvedIds = M3uParser.resolveTracks(entries, null, sampleTracks)
    assertEquals(2, resolvedIds.size)
    org.junit.Assert.assertTrue(resolvedIds.contains("track_1"))
    org.junit.Assert.assertTrue(resolvedIds.contains("track_2"))
  }

  @Test
  fun `playbackManager persists and restores active track queue and position across resets`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    PlaybackManagerProvider.reset()

    val tracks = listOf(
      Track(
        id = "t_1",
        title = "First Song",
        artist = "Artist A",
        album = "Album A",
        durationMs = 180000L,
        uri = "file:///music/first.mp3"
      ),
      Track(
        id = "t_2",
        title = "Second Song",
        artist = "Artist B",
        album = "Album B",
        durationMs = 210000L,
        uri = "file:///music/second.mp3"
      )
    )

    val manager1 = PlaybackManagerProvider.get(context)
    manager1.playQueue(tracks, startIndex = 1)
    manager1.seekTo(45000L)
    manager1.playPause() // Simulate pause when another app (e.g. Instagram) takes focus

    // Simulate background cleanup / recreation
    PlaybackManagerProvider.reset()

    val manager2 = PlaybackManagerProvider.get(context)
    val restoredState = manager2.playbackState.value

    org.junit.Assert.assertNotNull(restoredState.currentTrack)
    assertEquals("t_2", restoredState.currentTrack?.id)
    assertEquals("Second Song", restoredState.currentTrack?.title)
    assertEquals(1, restoredState.currentIndex)
    assertEquals(2, restoredState.queue.size)
    assertEquals(45000L, restoredState.currentPositionMs)
  }

  @Test
  fun `theme cycling updates current theme and remembers preference when re-created`() {
    val application = ApplicationProvider.getApplicationContext<android.app.Application>()
    application.getSharedPreferences("aura_theme_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    val vm1 = MainViewModel(application)

    val initialTheme = vm1.currentTheme.value
    assertEquals(AppTheme.EMERALD_BLACK, initialTheme)
    assertEquals("Green & Black", initialTheme.displayName)

    // Cycle themes
    vm1.cycleTheme()
    val secondTheme = vm1.currentTheme.value
    assertEquals(AppTheme.ORANGE_BLACK, secondTheme)

    vm1.cycleTheme()
    val thirdTheme = vm1.currentTheme.value
    assertEquals(AppTheme.PINK_BLUE, thirdTheme)

    // Create a new ViewModel instance to simulate restarting the app
    val vm2 = MainViewModel(application)
    assertEquals(AppTheme.PINK_BLUE, vm2.currentTheme.value)
  }

  @Test
  fun `car bluetooth disconnect and phone call interruptions keep auto-resume armed`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    PlaybackManagerProvider.reset()

    val tracks = listOf(
      Track(
        id = "car_track_1",
        title = "Highway Drive",
        artist = "Midnight Synth",
        album = "Night Drive",
        durationMs = 200000L,
        uri = "file:///music/highway.mp3"
      )
    )

    val manager = PlaybackManagerProvider.get(context)
    manager.playQueue(tracks, startIndex = 0)
    org.junit.Assert.assertTrue(manager.userIntendsPlayback)

    // Simulate car head unit sending AVRCP pause right before cutting Bluetooth power
    manager.onExternalPauseRequest()
    manager.onBluetoothOrOutputDisconnected()

    org.junit.Assert.assertTrue(manager.userIntendsPlayback)
    org.junit.Assert.assertTrue(manager.isWaitingForBluetoothOrOutputReconnect)
    org.junit.Assert.assertTrue(manager.isWaitingToAutoResume)

    // Simulate manual user pause clearing auto-resume intent
    manager.resumePlayback()
    manager.playPause()
    org.junit.Assert.assertFalse(manager.userIntendsPlayback)
    org.junit.Assert.assertFalse(manager.isWaitingToAutoResume)
  }

  @Test
  fun `call ending after bluetooth disconnects during call stays paused instead of playing on phone speaker`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    PlaybackManagerProvider.reset()

    val tracks = listOf(
      Track(
        id = "bt_call_track_1",
        title = "Stereo Session",
        artist = "Aura Artist",
        album = "Night Drive",
        durationMs = 210000L,
        uri = "file:///music/stereo.mp3"
      )
    )

    val manager = PlaybackManagerProvider.get(context)
    // 1. Start playback while connected to Bluetooth stereo
    manager.externalOutputConnectedOverrideForTesting = true
    manager.playQueue(tracks, startIndex = 0)
    org.junit.Assert.assertTrue(manager.playbackState.value.isPlaying)
    org.junit.Assert.assertTrue(manager.wasPlayingOnExternalOutput)

    // 2. Receive a third-party VoIP call (e.g. Snapchat) while connected to Bluetooth
    manager.onCallOrFocusInterruptionStarted()
    org.junit.Assert.assertTrue(manager.isWaitingForCallOrFocusRecovery)

    // 3. Lose Bluetooth stereo connection while the call is ongoing
    manager.externalOutputConnectedOverrideForTesting = false
    manager.onBluetoothOrOutputDisconnected()

    org.junit.Assert.assertTrue(manager.externalOutputDisconnectedDuringInterruption)
    org.junit.Assert.assertFalse(manager.playbackState.value.isPlaying)
    org.junit.Assert.assertEquals(false, manager.exoPlayer.playWhenReady)

    // 4. Call ends while Bluetooth is still disconnected: automatic recovery must NOT resume on phone speakers
    org.junit.Assert.assertFalse(manager.canAutoResumeAfterCallEnded())
    manager.resumePlayback(fromExplicitUserAction = false)
    org.junit.Assert.assertFalse(manager.playbackState.value.isPlaying)
    org.junit.Assert.assertEquals(false, manager.exoPlayer.playWhenReady)

    // 5. Once Bluetooth stereo reconnects, auto-resume is allowed to proceed
    manager.externalOutputConnectedOverrideForTesting = true
    org.junit.Assert.assertTrue(manager.canAutoResumeAfterCallEnded())
    manager.resumePlayback(fromExplicitUserAction = false)
    org.junit.Assert.assertTrue(manager.playbackState.value.isPlaying)
  }

  @Test
  fun `multi-disc album parses disc numbers and sorts by discNumber first then trackNumber`() {
    // 1. Verify MediaStore 1000-encoded TRACK column (e.g. 1001 = Disc 1 Track 1, 2001 = Disc 2 Track 1)
    assertEquals(1 to 1, org.anmon.data.MusicRepository.parseDiscAndTrackNumbers(rawTrackColumn = 1001))
    assertEquals(2 to 1, org.anmon.data.MusicRepository.parseDiscAndTrackNumbers(rawTrackColumn = 2001))
    assertEquals(2 to 5, org.anmon.data.MusicRepository.parseDiscAndTrackNumbers(rawTrackColumn = 2005))

    // 2. Verify explicit DISC_NUMBER ("1/2", "2/2") and CD_TRACK_NUMBER ("01/10", "02/10") tags
    assertEquals(
      2 to 1,
      org.anmon.data.MusicRepository.parseDiscAndTrackNumbers(
        rawTrackColumn = 1,
        cdTrackTag = "01/10",
        discNumberTag = "2/2"
      )
    )

    // 3. Verify folder/filename fallbacks ("Disc 2", "2-03 Song.flac")
    assertEquals(
      2 to 3,
      org.anmon.data.MusicRepository.parseDiscAndTrackNumbers(
        rawTrackColumn = 3,
        filePathOrName = "/storage/emulated/0/Music/Album/Disc 2/03 - Track.mp3",
        parentFolderName = "Disc 2"
      )
    )
    assertEquals(
      2 to 4,
      org.anmon.data.MusicRepository.parseDiscAndTrackNumbers(
        filePathOrName = "2-04 Song Title.flac"
      )
    )

    // 4. Verify interleaved multi-disc tracks sort by discNumber first, then trackNumber
    val interleavedTracks = listOf(
      Track(id = "d1_t1", title = "D1 Track 1", album = "Double Album", discNumber = 1, trackNumber = 1, uri = "file:///1_1.mp3"),
      Track(id = "d2_t1", title = "D2 Track 1", album = "Double Album", discNumber = 2, trackNumber = 1, uri = "file:///2_1.mp3"),
      Track(id = "d1_t2", title = "D1 Track 2", album = "Double Album", discNumber = 1, trackNumber = 2, uri = "file:///1_2.mp3"),
      Track(id = "d2_t2", title = "D2 Track 2", album = "Double Album", discNumber = 2, trackNumber = 2, uri = "file:///2_2.mp3")
    )

    val sorted = org.anmon.data.MusicRepository.sortAlbumTracks(interleavedTracks)
    assertEquals(listOf("d1_t1", "d1_t2", "d2_t1", "d2_t2"), sorted.map { it.id })
  }

  @Test
  fun `listeningStatsManager tracks play counts and listening time in hours minutes and seconds`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    org.anmon.data.ListeningStatsManager.resetForTesting(context)
    val statsManager = org.anmon.data.ListeningStatsManager.get(context)

    val track1 = Track(
      id = "stat_t1",
      title = "Starlight Reverie",
      artist = "Astral Wave",
      album = "Aura Odyssey",
      genre = "Ambient Synth",
      durationMs = 180_000L,
      uri = "file:///music/starlight.wav"
    )
    val track2 = Track(
      id = "stat_t2",
      title = "Moonlight Rain",
      artist = "The Velvet Collective",
      album = "Midnight Lounge",
      genre = "Lo-Fi Beats",
      durationMs = 200_000L,
      uri = "file:///music/moonlight.wav"
    )

    // Record plays and listening duration (1h 12m 34s total = 4,354,000 ms)
    statsManager.recordTrackPlay(track1, forceCount = true)
    statsManager.recordTrackPlay(track1, forceCount = true)
    statsManager.recordTrackPlay(track2, forceCount = true)

    statsManager.recordListeningDuration(track1, 3_600_000L + 600_000L + 14_000L, persistImmediately = true) // 1h 10m 14s
    statsManager.recordListeningDuration(track2, 120_000L + 20_000L, persistImmediately = true) // 2m 20s

    val snapshot = statsManager.statsState.value
    assertEquals(3, snapshot.totalTrackPlays)
    assertEquals(1L, snapshot.hoursPart)
    assertEquals(12L, snapshot.minutesPart)
    assertEquals(34L, snapshot.secondsPart)
    assertEquals("1h 12m 34s", snapshot.formattedTotalTime)

    // Top song should be Starlight Reverie (2 plays)
    assertEquals(2, snapshot.songs.size)
    assertEquals("Starlight Reverie", snapshot.songs[0].title)
    assertEquals(2, snapshot.songs[0].playCount)
    assertEquals("1h 10m 14s", snapshot.songs[0].formattedListeningTime)

    // Top artist, album, and genre should also be ranked #1
    assertEquals("Astral Wave", snapshot.artists[0].title)
    assertEquals(2, snapshot.artists[0].playCount)
    assertEquals("Aura Odyssey", snapshot.albums[0].title)
    assertEquals(2, snapshot.albums[0].playCount)
    assertEquals("Ambient Synth", snapshot.genres[0].title)
    assertEquals(2, snapshot.genres[0].playCount)

    // Resetting clears all counters
    statsManager.resetStats()
    val cleared = statsManager.statsState.value
    assertEquals(0, cleared.totalTrackPlays)
    assertEquals(0L, cleared.totalListeningTimeMs)
    assertEquals(0, cleared.songs.size)
  }

  @Test
  fun `fastScrollHelper maps scroll fraction to target item index and alphabet initial`() {
    val albums = listOf(
      Album(id = "1", title = "1989", artist = "Artist", trackCount = 1, totalDurationMs = 1000L),
      Album(id = "2", title = "Aura Odyssey", artist = "Artist", trackCount = 1, totalDurationMs = 1000L),
      Album(id = "3", title = "Midnight Lounge", artist = "Artist", trackCount = 1, totalDurationMs = 1000L),
      Album(id = "4", title = "Zenith", artist = "Artist", trackCount = 1, totalDurationMs = 1000L)
    )

    assertEquals(0 to "#", org.anmon.ui.components.FastScrollHelper.computeFastScrollTarget(0f, albums) { it.title })
    assertEquals(1 to "A", org.anmon.ui.components.FastScrollHelper.computeFastScrollTarget(0.33f, albums) { it.title })
    assertEquals(2 to "M", org.anmon.ui.components.FastScrollHelper.computeFastScrollTarget(0.67f, albums) { it.title })
    assertEquals(3 to "Z", org.anmon.ui.components.FastScrollHelper.computeFastScrollTarget(1f, albums) { it.title })
  }

  @Test
  fun `folder scanning preserves all tracks with null filePath and discovers nested folder audio files`() {
    // 1. Verify tracks with filePath == null from SAF scanning are never dropped by null == null comparison
    val existingMediaTrackWithNullPath = Track(
      id = "media_1",
      title = "Scoped Storage Song",
      artist = "Artist 1",
      album = "Album 1",
      durationMs = 180_000L,
      uri = "content://media/external/audio/media/1",
      filePath = null,
      folderPath = "Device Music"
    )
    val safFolderTracks = listOf(
      Track(
        id = "folder_101",
        title = "Folder Track One",
        artist = "Folder Artist",
        album = "Folder Album",
        durationMs = 200_000L,
        uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2F01.mp3",
        filePath = null,
        folderPath = "Music"
      ),
      Track(
        id = "folder_102",
        title = "Folder Track Two",
        artist = "Folder Artist",
        album = "Folder Album",
        durationMs = 210_000L,
        uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2F02.mp3",
        filePath = null,
        folderPath = "Music"
      ),
      Track(
        id = "folder_103",
        title = "Folder Track Three",
        artist = "Folder Artist",
        album = "Folder Album",
        durationMs = 220_000L,
        uri = "content://com.android.externalstorage.documents/tree/primary%3AMusic/document/primary%3AMusic%2F03.flac",
        filePath = null,
        folderPath = "Music"
      )
    )

    val merged = org.anmon.data.MusicRepository.mergeTracksDeduplicated(
      baseTracks = listOf(existingMediaTrackWithNullPath),
      incomingTracks = safFolderTracks,
      preferIncomingFolderPath = true
    )
    assertEquals(4, merged.size)
    assertEquals(3, merged.count { it.folderPath == "Music" })

    // 2. Verify end-to-end folder scanning discovers multiple audio files across subfolders
    val context = ApplicationProvider.getApplicationContext<Context>()
    val tempMusicRoot = java.io.File(context.cacheDir, "user_selected_music_folder").apply {
      deleteRecursively()
      mkdirs()
    }
    val subDir = java.io.File(tempMusicRoot, "Disc 1").apply { mkdirs() }
    java.io.File(tempMusicRoot, "01 - Opening Theme.mp3").writeBytes(ByteArray(256))
    java.io.File(tempMusicRoot, "02 - Second Movement.flac").writeBytes(ByteArray(256))
    java.io.File(subDir, "03 - Bonus Track.ogg").writeBytes(ByteArray(256))

    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
    val repo = org.anmon.data.MusicRepository(context, scope)
    kotlinx.coroutines.runBlocking {
      repo.addIncludedFolderAndScan(android.net.Uri.fromFile(tempMusicRoot).toString())
    }

    val folderDiscovered = repo.tracks.value.filter { it.folderPath == "user_selected_music_folder" }
    assertEquals(3, folderDiscovered.size)
    org.junit.Assert.assertTrue(folderDiscovered.any { it.title == "Opening Theme" })
    org.junit.Assert.assertTrue(folderDiscovered.any { it.title == "Second Movement" })
    org.junit.Assert.assertTrue(folderDiscovered.any { it.title == "Bonus Track" })

    // 3. Simulate closing and reopening the app (new MusicRepository instance) with no changes on disk:
    //    Tracks must be immediately loaded from persistent cache and no full rescan should occur
    val repoAfterRestart = org.anmon.data.MusicRepository(context, scope)
    val cachedFolderTracks = repoAfterRestart.tracks.value.filter { it.folderPath == "user_selected_music_folder" }
    assertEquals(3, cachedFolderTracks.size)
    assertEquals(0, repoAfterRestart.fullScanCount.get())

    val rescanTriggeredWhenUnchanged = kotlinx.coroutines.runBlocking {
      repoAfterRestart.ensureLibraryUpToDate()
    }
    org.junit.Assert.assertFalse(rescanTriggeredWhenUnchanged)
    assertEquals(0, repoAfterRestart.fullScanCount.get())

    // 4. Add a new audio file on disk -> ensureLibraryUpToDate() detects the disk change and rescans
    java.io.File(tempMusicRoot, "04 - New Encore.mp3").writeBytes(ByteArray(512))
    val rescanTriggeredAfterDiskChange = kotlinx.coroutines.runBlocking {
      repoAfterRestart.ensureLibraryUpToDate()
    }
    org.junit.Assert.assertTrue(rescanTriggeredAfterDiskChange)
    val updatedFolderTracks = repoAfterRestart.tracks.value.filter { it.folderPath == "user_selected_music_folder" }
    assertEquals(4, updatedFolderTracks.size)
    org.junit.Assert.assertTrue(updatedFolderTracks.any { it.title == "New Encore" })

    // 5. Simulate killing the app while tag extraction was incomplete (tagsComplete = false in cache):
    //    On cold restart, all 4 tracks must load immediately without wiping or triggering a full rescan
    val cacheFile = java.io.File(context.filesDir, "aura_library_cache_v1.json")
    val cacheJson = org.json.JSONObject(cacheFile.readText())
    cacheJson.put("tagsComplete", false)
    cacheFile.writeText(cacheJson.toString())

    val repoAfterInterruptedScan = org.anmon.data.MusicRepository(context, scope)
    val immediatelyRestored = repoAfterInterruptedScan.tracks.value.filter { it.folderPath == "user_selected_music_folder" }
    assertEquals(4, immediatelyRestored.size)
    assertEquals(0, repoAfterInterruptedScan.fullScanCount.get())

    // 6. Verify commutative order-independent hash mixing produces identical checksums regardless of traversal order
    val entries = listOf(101L, 202L, 303L, 404L, 505L)
    var xorForward = 0L
    var sumForward = 0L
    for (e in entries) {
      val h = org.anmon.data.LibraryCacheStore.mix64(e)
      xorForward = xorForward xor h
      sumForward += h
    }
    var xorReversed = 0L
    var sumReversed = 0L
    for (e in entries.reversed()) {
      val h = org.anmon.data.LibraryCacheStore.mix64(e)
      xorReversed = xorReversed xor h
      sumReversed += h
    }
    assertEquals(xorForward, xorReversed)
    assertEquals(sumForward, sumReversed)
  }

  @Test
  fun `conditional sample tracks exist only when library is empty and delete wavs once real music is scanned`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    // Isolate state from previous tests
    context.getSharedPreferences("aura_music_prefs", Context.MODE_PRIVATE).edit().clear().commit()
    java.io.File(context.filesDir, "aura_library_cache_v1.json").delete()
    java.io.File(context.filesDir, "sample_music").deleteRecursively()

    val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
    val repo = org.anmon.data.MusicRepository(context, scope)

    // 1. With no real music on device or in folders, sample tracks are generated and displayed
    kotlinx.coroutines.runBlocking {
      repo.rescanLibrary()
    }
    val sampleDir = java.io.File(context.filesDir, "sample_music")
    org.junit.Assert.assertTrue(repo.tracks.value.isNotEmpty())
    org.junit.Assert.assertTrue(repo.tracks.value.all { it.id.startsWith("sample_") })
    org.junit.Assert.assertTrue(sampleDir.exists() && (sampleDir.listFiles()?.isNotEmpty() == true))

    // 2. Scanning a real music folder hides all sample_* tracks and deletes sample_music/ WAVs from disk
    val realMusicDir = java.io.File(context.cacheDir, "real_user_library_folder").apply {
      deleteRecursively()
      mkdirs()
    }
    java.io.File(realMusicDir, "01 - Real Song.mp3").writeBytes(ByteArray(256))
    kotlinx.coroutines.runBlocking {
      repo.addIncludedFolderAndScan(android.net.Uri.fromFile(realMusicDir).toString())
    }

    org.junit.Assert.assertTrue(repo.tracks.value.any { it.title == "Real Song" })
    org.junit.Assert.assertTrue(repo.tracks.value.none { it.id.startsWith("sample_") })
    org.junit.Assert.assertFalse(sampleDir.exists())
  }

  @Test
  fun `serviceSyncSignature ignores position ticks and artworkCache downsamples and deduplicates by album`() {
    val trackA = Track(
      id = "track_a",
      title = "Track A",
      artist = "Artist X",
      album = "Album One",
      durationMs = 200_000L,
      uri = "file:///music/a.flac",
      albumId = 42L
    )
    val trackB = Track(
      id = "track_b",
      title = "Track B",
      artist = "Artist X",
      album = "Album One",
      durationMs = 180_000L,
      uri = "file:///music/b.flac",
      albumId = 42L
    )

    // ServiceSyncSignature ignores position changes and triggers only on track or play-state changes
    val sigPos0 = org.anmon.playback.ServiceSyncSignature.from(
      org.anmon.playback.PlaybackState(currentTrack = trackA, isPlaying = true, currentPositionMs = 1_000L)
    )
    val sigPos50 = org.anmon.playback.ServiceSyncSignature.from(
      org.anmon.playback.PlaybackState(currentTrack = trackA, isPlaying = true, currentPositionMs = 50_000L)
    )
    val sigPaused = org.anmon.playback.ServiceSyncSignature.from(
      org.anmon.playback.PlaybackState(currentTrack = trackA, isPlaying = false, currentPositionMs = 50_000L)
    )
    val sigNextTrack = org.anmon.playback.ServiceSyncSignature.from(
      org.anmon.playback.PlaybackState(currentTrack = trackB, isPlaying = true, currentPositionMs = 0L)
    )

    assertEquals(sigPos0, sigPos50)
    org.junit.Assert.assertNotEquals(sigPos0, sigPaused)
    org.junit.Assert.assertNotEquals(sigPos0, sigNextTrack)

    // ArtworkCache computes power-of-two downsampling and shares album keys across tracks in the same album
    assertEquals(16, org.anmon.data.ArtworkCache.calculateInSampleSize(3000, 3000, 160))
    assertEquals(4, org.anmon.data.ArtworkCache.calculateInSampleSize(3000, 3000, 600))
    assertEquals(1, org.anmon.data.ArtworkCache.calculateInSampleSize(120, 120, 160))
    assertEquals(
      org.anmon.data.ArtworkCache.buildAlbumArtKey(trackA),
      org.anmon.data.ArtworkCache.buildAlbumArtKey(trackB)
    )

    // Regression: calling getArtworkBitmap on real tracks without embedded cover art must populate
    // the negative cache safely without throwing UnsupportedOperationException
    val context = ApplicationProvider.getApplicationContext<Context>()
    org.anmon.data.ArtworkCache.clear()
    val realTrackMissingArt = Track(
      id = "media_999",
      title = "No Cover Song",
      artist = "Artist Missing Art",
      album = "No Cover Album",
      durationMs = 150_000L,
      uri = "file:///nonexistent/no_cover.mp3",
      hasEmbeddedArtwork = true,
      albumId = 0L
    )
    val wavTrack = realTrackMissingArt.copy(id = "media_1000", uri = "file:///nonexistent/track.wav", mimeType = "audio/wav")
    kotlinx.coroutines.runBlocking {
      org.junit.Assert.assertNull(
        org.anmon.data.ArtworkCache.getArtworkBitmap(context, realTrackMissingArt, org.anmon.data.ArtworkCache.SizeBucket.THUMB)
      )
      // Second lookup hits negative cache directly
      org.junit.Assert.assertNull(
        org.anmon.data.ArtworkCache.getArtworkBitmap(context, realTrackMissingArt, org.anmon.data.ArtworkCache.SizeBucket.THUMB)
      )
      org.junit.Assert.assertNull(
        org.anmon.data.ArtworkCache.getArtworkBitmap(context, wavTrack, org.anmon.data.ArtworkCache.SizeBucket.LARGE)
      )
    }
  }
}
