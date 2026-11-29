package org.anmon.playback

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.anmon.data.ListeningStatsManager
import org.anmon.model.RepeatMode
import org.anmon.model.Track
import org.anmon.widget.WidgetUpdater

/**
 * Core gapless audio playback manager backed by Media3 [ExoPlayer].
 *
 * **Gapless Playback Contract**:
 * All tracks in the active album/playlist are loaded into ExoPlayer's native multi-item timeline
 * with [DefaultLoadControl] (15s–60s pre-buffering) and [C.WAKE_MODE_LOCAL] so track-to-track
 * transitions execute with zero decoder gap even with the screen off.
 *
 * **Battery & Recomposition Optimization**:
 * - Structural state ([playbackState]) emits ONLY on track changes, play/pause, seek, queue edits,
 *   or repeat/shuffle changes — never on 250ms ticks.
 * - High-frequency progress ticks emit exclusively on [playbackPositionMs] (250ms when UI is
 *   foregrounded, slowing to 1000ms in the background for listening-time accounting).
 * - Heavy queue JSON serialization runs only when queue structure changes ([PlaybackSessionStore]),
 *   while periodic playback checkpoints write only two numeric primitives every 10 seconds.
 */
class PlaybackManager(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val TAG = "PlaybackManager"
    private val sessionStore = PlaybackSessionStore(context)
    val listeningStatsManager = ListeningStatsManager.get(context)

    // Tuned LoadControl for rock-solid gapless pre-buffering of local audio files
    private val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            /* minBufferMs = */ 15_000,
            /* maxBufferMs = */ 60_000,
            /* bufferForPlaybackMs = */ 500,
            /* bufferForPlaybackAfterRebufferMs = */ 1_000
        )
        .setPrioritizeTimeOverSizeThresholds(true)
        .setBackBuffer(10_000, false)
        .build()

    var isReleased: Boolean = false
        private set

    private var _exoPlayer: ExoPlayer? = null
    val exoPlayer: ExoPlayer
        get() = ensurePlayerActive()

    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private val _playbackPositionMs = MutableStateFlow(0L)
    val playbackPositionMs: StateFlow<Long> = _playbackPositionMs.asStateFlow()

    @Volatile
    private var isUiForegrounded: Boolean = true

    private var activeQueue: List<Track> = emptyList()
    private var progressJob: Job? = null
    private var lastPersistedPosTickMs: Long = 0L
    private var lastStatsTickMs: Long = 0L

    private val interruptionController = AudioInterruptionController(
        context = context,
        scope = scope,
        isCurrentlyPlaying = { _playbackState.value.isPlaying },
        getCurrentSuppressionReason = { _exoPlayer?.playbackSuppressionReason ?: Player.PLAYBACK_SUPPRESSION_REASON_NONE },
        forcePausePlayer = {
            _exoPlayer?.playWhenReady = false
            _exoPlayer?.pause()
        },
        onInterruptionPausedUi = {
            val pos = resolvedCurrentPositionMs()
            updatePosition(pos)
            updateState { it.copy(isPlaying = false, currentPositionMs = pos) }
            sessionStore.savePlaybackPosition(_playbackState.value.currentIndex, pos)
            syncWidgetsAndNotification()
        },
        onAutoResumeAllowed = {
            resumePlayback(fromExplicitUserAction = false)
        }
    )

    // === Public Interruption State Delegators (Preserves Existing API & Robolectric Hooks) ===

    val userIntendsPlayback: Boolean
        get() = interruptionController.userIntendsPlayback
    val isWaitingForCallOrFocusRecovery: Boolean
        get() = interruptionController.isWaitingForCallOrFocusRecovery
    val isWaitingForBluetoothOrOutputReconnect: Boolean
        get() = interruptionController.isWaitingForBluetoothOrOutputReconnect
    val wasPlayingOnExternalOutput: Boolean
        get() = interruptionController.wasPlayingOnExternalOutput
    val externalOutputDisconnectedDuringInterruption: Boolean
        get() = interruptionController.externalOutputDisconnectedDuringInterruption
    val isWaitingToAutoResume: Boolean
        get() = interruptionController.isWaitingToAutoResume

    var externalOutputConnectedOverrideForTesting: Boolean?
        get() = interruptionController.externalOutputConnectedOverrideForTesting
        set(value) {
            interruptionController.externalOutputConnectedOverrideForTesting = value
        }

    init {
        restorePlaybackSession()
        interruptionController.registerMonitoring()
        ensurePlayerActive()
    }

    /** Notifies the progress ticker whether the app UI is visible so background tick frequency can drop to 1Hz. */
    fun setUiForegrounded(foregrounded: Boolean) {
        isUiForegrounded = foregrounded
    }

    fun isPhoneCallActive(): Boolean = interruptionController.isPhoneCallActive()
    fun isExternalMediaOutputConnected(): Boolean = interruptionController.isExternalMediaOutputConnected()
    fun requiresExternalOutputForAutoResume(): Boolean = interruptionController.requiresExternalOutputForAutoResume()
    fun canAutoResumeAfterCallEnded(): Boolean = interruptionController.canAutoResumeAfterCallEnded()
    fun onBluetoothOrOutputDisconnected() = interruptionController.onBluetoothOrOutputDisconnected()
    fun onBluetoothOrOutputReconnected() = interruptionController.onBluetoothOrOutputReconnected()
    fun onCallOrFocusInterruptionStarted(verifyCallStarted: Boolean = false) =
        interruptionController.onCallOrFocusInterruptionStarted(verifyCallStarted)

    // === ExoPlayer Initialization & Gapless Listener Wiring ===

    fun ensurePlayerActive(): ExoPlayer {
        val existing = _exoPlayer
        if (existing != null && !isReleased) {
            return existing
        }
        isReleased = false
        interruptionController.registerMonitoring()
        val newPlayer = createExoPlayer()
        _exoPlayer = newPlayer
        attachListeners(newPlayer)

        if (activeQueue.isNotEmpty() && newPlayer.mediaItemCount == 0) {
            try {
                val mediaItems = activeQueue.map { it.toMediaItem() }
                val startIdx = _playbackState.value.currentIndex.coerceIn(0, activeQueue.size - 1)
                val startPos = _playbackPositionMs.value.coerceAtLeast(0L)
                newPlayer.setMediaItems(mediaItems, startIdx, startPos)
                newPlayer.prepare()
            } catch (e: Exception) {
                Log.w(TAG, "Unable to pre-populate restored queue into ExoPlayer", e)
            }
        }
        return newPlayer
    }

    private fun createExoPlayer(): ExoPlayer {
        return ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build().apply {
                repeatMode = when (_playbackState.value.repeatMode) {
                    RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                    RepeatMode.ALL -> Player.REPEAT_MODE_ALL
                    RepeatMode.ONE -> Player.REPEAT_MODE_ONE
                }
                shuffleModeEnabled = _playbackState.value.isShuffleEnabled
            }
    }

    private fun attachListeners(player: ExoPlayer) {
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                updateCurrentTrackFromPlayer()
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
                    _playbackState.value.currentTrack?.let { track ->
                        listeningStatsManager.recordTrackPlay(
                            track = track,
                            forceCount = reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
                        )
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    // Guard against ExoPlayer auto-resuming onto phone speakers after a call when Bluetooth was lost
                    if (requiresExternalOutputForAutoResume() && !isExternalMediaOutputConnected()) {
                        player.playWhenReady = false
                        player.pause()
                        interruptionController.isWaitingForCallOrFocusRecovery = false
                        interruptionController.isWaitingForBluetoothOrOutputReconnect = true
                        updateState { it.copy(isPlaying = false) }
                        savePlaybackPositionCheckpoint()
                        syncWidgetsAndNotification()
                        return
                    }
                    if (isExternalMediaOutputConnected()) {
                        interruptionController.wasPlayingOnExternalOutput = true
                        interruptionController.externalOutputDisconnectedDuringInterruption = false
                    }
                }

                val resolvedPos = resolvedCurrentPositionMs()
                val resolvedDur = if (player.duration > 0L) player.duration else _playbackState.value.durationMs
                updatePosition(resolvedPos)
                updateState {
                    it.copy(
                        isPlaying = isPlaying,
                        currentPositionMs = resolvedPos,
                        durationMs = resolvedDur
                    )
                }
                if (isPlaying) {
                    interruptionController.userIntendsPlayback = true
                    startProgressTicker()
                } else {
                    stopProgressTicker()
                    savePlaybackPositionCheckpoint()
                }
                syncWidgetsAndNotification()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!playWhenReady) {
                    val pos = resolvedCurrentPositionMs()
                    updatePosition(pos)
                    updateState { it.copy(currentPositionMs = pos) }
                    savePlaybackPositionCheckpoint()

                    when (reason) {
                        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> {
                            interruptionController.wasPlayingOnExternalOutput = true
                            interruptionController.externalOutputDisconnectedDuringInterruption = true
                            if (isPhoneCallActive() || isWaitingForCallOrFocusRecovery) {
                                interruptionController.isWaitingForBluetoothOrOutputReconnect = true
                                onCallOrFocusInterruptionStarted(verifyCallStarted = false)
                            } else {
                                onBluetoothOrOutputDisconnected()
                            }
                        }
                        Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> {
                            onCallOrFocusInterruptionStarted(
                                verifyCallStarted = !(isPhoneCallActive() || isWaitingForCallOrFocusRecovery)
                            )
                        }
                        else -> Unit
                    }
                }
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                if (playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                    onCallOrFocusInterruptionStarted(verifyCallStarted = false)
                } else {
                    if (requiresExternalOutputForAutoResume() && !isExternalMediaOutputConnected()) {
                        player.playWhenReady = false
                        player.pause()
                        val pos = resolvedCurrentPositionMs()
                        updatePosition(pos)
                        updateState { it.copy(isPlaying = false, currentPositionMs = pos) }
                        savePlaybackPositionCheckpoint()
                        syncWidgetsAndNotification()
                    }
                    if (isWaitingForCallOrFocusRecovery && userIntendsPlayback && !isPhoneCallActive()) {
                        interruptionController.startCallAndFocusRecoveryMonitor(verifyCallStarted = false)
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> {
                        val resolvedPos = resolvedCurrentPositionMs()
                        val resolvedDur = if (player.duration > 0L) player.duration else _playbackState.value.durationMs
                        updatePosition(resolvedPos)
                        updateState {
                            it.copy(
                                durationMs = resolvedDur,
                                currentPositionMs = resolvedPos,
                                isPreloaded = player.hasNextMediaItem()
                            )
                        }
                        savePlaybackPositionCheckpoint()
                    }
                    Player.STATE_ENDED -> {
                        if (player.repeatMode == Player.REPEAT_MODE_OFF && !player.hasNextMediaItem()) {
                            interruptionController.onPlaybackEndedNormally()
                            updatePosition(0L)
                            updateState { it.copy(isPlaying = false, currentPositionMs = 0L) }
                            stopProgressTicker()
                            savePlaybackPositionCheckpoint()
                        }
                    }
                    else -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "ExoPlayer error encountered; preserving session for clean recovery", error)
                val pos = resolvedCurrentPositionMs()
                updatePosition(pos)
                updateState { it.copy(isPlaying = false, currentPositionMs = pos) }
                savePlaybackPositionCheckpoint()
                syncWidgetsAndNotification()
            }
        })
    }

    // === Adaptive Progress & Listening-Time Ticker ===

    private fun startProgressTicker() {
        progressJob?.cancel()
        lastStatsTickMs = System.currentTimeMillis()
        lastPersistedPosTickMs = lastStatsTickMs
        progressJob = scope.launch(Dispatchers.Main) {
            while (isActive) {
                val player = _exoPlayer
                if (player != null && player.isPlaying) {
                    if (!interruptionController.wasPlayingOnExternalOutput && isExternalMediaOutputConnected()) {
                        interruptionController.wasPlayingOnExternalOutput = true
                    }

                    val now = System.currentTimeMillis()
                    val elapsedMs = (now - lastStatsTickMs).coerceIn(1L, 2_500L)
                    lastStatsTickMs = now
                    _playbackState.value.currentTrack?.let { currentTrack ->
                        listeningStatsManager.recordListeningDuration(currentTrack, elapsedMs)
                    }

                    val pos = player.currentPosition.coerceAtLeast(0L)
                    updatePosition(pos)

                    // Only touch structural PlaybackState if duration or preloaded flag actually changed
                    val dur = if (player.duration > 0L) player.duration else _playbackState.value.durationMs
                    val preloaded = player.hasNextMediaItem()
                    val cur = _playbackState.value
                    if (dur != cur.durationMs || preloaded != cur.isPreloaded) {
                        updateState { it.copy(durationMs = dur, isPreloaded = preloaded) }
                    }

                    // Write only 2 lightweight numeric primitives every 10s (zero JSON work)
                    if (now - lastPersistedPosTickMs >= POSITION_CHECKPOINT_INTERVAL_MS) {
                        lastPersistedPosTickMs = now
                        sessionStore.savePlaybackPosition(cur.currentIndex, pos)
                    }
                } else {
                    lastStatsTickMs = System.currentTimeMillis()
                }
                delay(if (isUiForegrounded) FOREGROUND_TICK_MS else BACKGROUND_TICK_MS)
            }
        }
    }

    private fun stopProgressTicker() {
        progressJob?.cancel()
        progressJob = null
        listeningStatsManager.flushToDisk()
    }

    // === Playback & Gapless Queue Controls ===

    /**
     * Plays [tracks] starting at [startIndex]. All items are loaded into ExoPlayer immediately
     * so Media3 pre-buffers the next track for true gapless playback.
     */
    fun playQueue(tracks: List<Track>, startIndex: Int = 0) {
        if (tracks.isEmpty()) return

        interruptionController.onExplicitUserPlayStarted()

        val safeIndex = startIndex.coerceIn(0, tracks.size - 1)
        val player = ensurePlayerActive()
        activeQueue = tracks
        val mediaItems = tracks.map { it.toMediaItem() }

        player.setMediaItems(mediaItems, safeIndex, 0L)
        player.prepare()
        if (player.playWhenReady && !player.isPlaying) {
            player.playWhenReady = false
        }
        player.playWhenReady = true
        player.play()

        val currentTrack = tracks.getOrNull(safeIndex)
        currentTrack?.let { listeningStatsManager.recordTrackPlay(it, forceCount = true) }
        updatePosition(0L)
        updateState {
            it.copy(
                queue = tracks,
                currentIndex = safeIndex,
                currentTrack = currentTrack,
                durationMs = currentTrack?.durationMs ?: 0L,
                currentPositionMs = 0L,
                isPlaying = true,
                isPreloaded = tracks.size > 1
            )
        }
        savePlaybackSession(asyncQueueWrite = false)
        syncWidgetsAndNotification()
    }

    /** Appends [track] to the active queue (or plays immediately if queue is empty). */
    fun addToQueue(track: Track, playNext: Boolean = false) {
        val player = ensurePlayerActive()
        if (activeQueue.isEmpty()) {
            playQueue(listOf(track), 0)
            return
        }

        val currentIndex = player.currentMediaItemIndex.takeIf { it in activeQueue.indices }
            ?: _playbackState.value.currentIndex.coerceIn(0, activeQueue.size - 1)
        val insertIndex = if (playNext && currentIndex in activeQueue.indices) currentIndex + 1 else activeQueue.size

        val newQueue = activeQueue.toMutableList()
        newQueue.add(insertIndex, track)
        activeQueue = newQueue

        if (player.mediaItemCount > 0) {
            player.addMediaItem(insertIndex.coerceAtMost(player.mediaItemCount), track.toMediaItem())
        } else {
            player.setMediaItems(activeQueue.map { it.toMediaItem() }, currentIndex, _playbackPositionMs.value)
            player.prepare()
        }

        updateState { it.copy(queue = newQueue, isPreloaded = player.hasNextMediaItem()) }
        savePlaybackSession(asyncQueueWrite = true)
    }

    fun playPause() {
        val player = ensurePlayerActive()
        if (player.isPlaying || _playbackState.value.isPlaying) {
            interruptionController.onExplicitUserPaused()
            val pos = resolvedCurrentPositionMs()
            player.pause()
            updatePosition(pos)
            updateState { it.copy(isPlaying = false, currentPositionMs = pos) }
            savePlaybackSession(asyncQueueWrite = false)
            syncWidgetsAndNotification()
        } else {
            resumePlayback(fromExplicitUserAction = true)
        }
    }

    /**
     * Handles pause requests from external MediaSession callbacks (e.g. car Bluetooth AVRCP).
     */
    fun onExternalPauseRequest() {
        if (interruptionController.shouldIgnoreDuplicateAvrcpPause()) return
        interruptionController.markExternalPauseTimestamp()
        val player = ensurePlayerActive()

        if (isPhoneCallActive() || isWaitingForCallOrFocusRecovery) {
            onCallOrFocusInterruptionStarted(verifyCallStarted = false)
            player.pause()
            return
        }

        interruptionController.userIntendsPlayback = false
        val pos = resolvedCurrentPositionMs()
        player.pause()
        updatePosition(pos)
        updateState { it.copy(isPlaying = false, currentPositionMs = pos) }
        savePlaybackSession(asyncQueueWrite = false)
        syncWidgetsAndNotification()
    }

    /**
     * Resumes playback reliably after focus loss, car stereo reboot, or service recreation.
     * Automatic recovery (`fromExplicitUserAction = false`) never leaks audio to phone speakers
     * if playback started on a Bluetooth/external output that is now disconnected.
     */
    fun resumePlayback(fromExplicitUserAction: Boolean = true) {
        if (!fromExplicitUserAction && requiresExternalOutputForAutoResume() && !isExternalMediaOutputConnected()) {
            _exoPlayer?.playWhenReady = false
            _exoPlayer?.pause()
            interruptionController.isWaitingForCallOrFocusRecovery = false
            interruptionController.isWaitingForBluetoothOrOutputReconnect = true
            updateState { it.copy(isPlaying = false) }
            savePlaybackPositionCheckpoint()
            syncWidgetsAndNotification()
            return
        }

        val player = ensurePlayerActive()
        if (activeQueue.isEmpty()) restorePlaybackSession()
        if (activeQueue.isEmpty()) return

        interruptionController.userIntendsPlayback = true
        if (fromExplicitUserAction) {
            interruptionController.wasPlayingOnExternalOutput = isExternalMediaOutputConnected()
            interruptionController.externalOutputDisconnectedDuringInterruption = false
            interruptionController.isWaitingForCallOrFocusRecovery = false
            interruptionController.isWaitingForBluetoothOrOutputReconnect = false
        } else if (isExternalMediaOutputConnected()) {
            interruptionController.wasPlayingOnExternalOutput = true
            interruptionController.externalOutputDisconnectedDuringInterruption = false
        }

        val targetIndex = _playbackState.value.currentIndex.coerceIn(0, activeQueue.size - 1)
        val playerPos = if (player.currentMediaItemIndex == targetIndex) player.currentPosition else 0L
        val targetPosition = maxOf(playerPos, _playbackPositionMs.value, _playbackState.value.currentPositionMs, 0L)

        if (player.mediaItemCount == 0 || player.playbackState == Player.STATE_IDLE || player.playerError != null) {
            player.setMediaItems(activeQueue.map { it.toMediaItem() }, targetIndex, targetPosition)
            player.prepare()
        } else if (player.playbackState == Player.STATE_ENDED) {
            player.seekTo(targetIndex, 0L)
        } else if (player.currentMediaItemIndex != targetIndex) {
            player.seekTo(targetIndex, targetPosition)
        }

        if (player.playWhenReady && !player.isPlaying) {
            player.playWhenReady = false
        }
        player.playWhenReady = true
        player.play()

        val currentTrack = activeQueue.getOrNull(targetIndex)
        val finalPos = if (player.playbackState == Player.STATE_ENDED) 0L else targetPosition
        updatePosition(finalPos)
        updateState {
            it.copy(
                queue = activeQueue,
                currentIndex = targetIndex,
                currentTrack = currentTrack,
                durationMs = if (player.duration > 0L) player.duration else (currentTrack?.durationMs ?: it.durationMs),
                currentPositionMs = finalPos,
                isPlaying = true,
                isPreloaded = activeQueue.size > 1
            )
        }
        savePlaybackPositionCheckpoint()
        syncWidgetsAndNotification()
    }

    fun skipToNext() {
        val player = ensurePlayerActive()
        if (activeQueue.isEmpty()) restorePlaybackSession()
        if (activeQueue.isEmpty()) return

        interruptionController.userIntendsPlayback = true
        interruptionController.wasPlayingOnExternalOutput = isExternalMediaOutputConnected()
        interruptionController.externalOutputDisconnectedDuringInterruption = false

        if (player.mediaItemCount == 0 || player.playbackState == Player.STATE_IDLE || player.playerError != null) {
            val nextIdx = ((_playbackState.value.currentIndex + 1) % activeQueue.size).coerceIn(0, activeQueue.size - 1)
            player.setMediaItems(activeQueue.map { it.toMediaItem() }, nextIdx, 0L)
            player.prepare()
        } else if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
        } else if (player.repeatMode == Player.REPEAT_MODE_ALL && activeQueue.isNotEmpty()) {
            player.seekTo(0, 0L)
        }

        if (player.playWhenReady && !player.isPlaying) {
            player.playWhenReady = false
        }
        player.playWhenReady = true
        player.play()
        updateCurrentTrackFromPlayer()
    }

    fun skipToPrevious() {
        val player = ensurePlayerActive()
        if (activeQueue.isEmpty()) restorePlaybackSession()
        if (activeQueue.isEmpty()) return

        interruptionController.userIntendsPlayback = true
        interruptionController.wasPlayingOnExternalOutput = isExternalMediaOutputConnected()
        interruptionController.externalOutputDisconnectedDuringInterruption = false

        if (player.mediaItemCount == 0 || player.playbackState == Player.STATE_IDLE || player.playerError != null) {
            val prevIdx = (_playbackState.value.currentIndex - 1).coerceAtLeast(0)
            player.setMediaItems(activeQueue.map { it.toMediaItem() }, prevIdx, 0L)
            player.prepare()
        } else if (player.currentPosition > 3000) {
            player.seekTo(0L)
        } else if (player.hasPreviousMediaItem()) {
            player.seekToPreviousMediaItem()
        } else {
            player.seekTo(0L)
        }

        if (player.playWhenReady && !player.isPlaying) {
            player.playWhenReady = false
        }
        player.playWhenReady = true
        player.play()
        updateCurrentTrackFromPlayer()
    }

    fun seekTo(positionMs: Long) {
        val safePos = positionMs.coerceAtLeast(0L)
        val player = ensurePlayerActive()
        player.seekTo(safePos)
        updatePosition(safePos)
        updateState { it.copy(currentPositionMs = safePos) }
        savePlaybackPositionCheckpoint()
    }

    fun toggleShuffle() {
        val player = ensurePlayerActive()
        val newShuffle = !_playbackState.value.isShuffleEnabled
        player.shuffleModeEnabled = newShuffle
        updateState { it.copy(isShuffleEnabled = newShuffle) }
        savePlaybackSession(asyncQueueWrite = true)
    }

    fun cycleRepeatMode() {
        val player = ensurePlayerActive()
        val nextMode = when (_playbackState.value.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        player.repeatMode = when (nextMode) {
            RepeatMode.OFF -> Player.REPEAT_MODE_OFF
            RepeatMode.ALL -> Player.REPEAT_MODE_ALL
            RepeatMode.ONE -> Player.REPEAT_MODE_ONE
        }
        updateState { it.copy(repeatMode = nextMode) }
        savePlaybackSession(asyncQueueWrite = true)
    }

    fun jumpToQueueIndex(index: Int) {
        val player = ensurePlayerActive()
        if (index !in activeQueue.indices) return
        interruptionController.userIntendsPlayback = true
        interruptionController.wasPlayingOnExternalOutput = isExternalMediaOutputConnected()
        interruptionController.externalOutputDisconnectedDuringInterruption = false
        if (player.mediaItemCount == 0 || player.playbackState == Player.STATE_IDLE || player.playerError != null) {
            player.setMediaItems(activeQueue.map { it.toMediaItem() }, index, 0L)
            player.prepare()
        } else {
            player.seekTo(index, 0L)
        }
        if (player.playWhenReady && !player.isPlaying) {
            player.playWhenReady = false
        }
        player.playWhenReady = true
        player.play()
        updateCurrentTrackFromPlayer()
    }

    fun removeFromQueue(index: Int) {
        val player = ensurePlayerActive()
        if (index !in activeQueue.indices) return

        val newQueue = activeQueue.toMutableList()
        newQueue.removeAt(index)
        activeQueue = newQueue

        if (index < player.mediaItemCount) {
            player.removeMediaItem(index)
        }

        val updatedIndex = if (newQueue.isEmpty()) -1 else player.currentMediaItemIndex.coerceIn(0, newQueue.size - 1)
        val updatedTrack = newQueue.getOrNull(updatedIndex)

        updateState {
            it.copy(
                queue = newQueue,
                currentIndex = updatedIndex,
                currentTrack = updatedTrack,
                isPreloaded = player.hasNextMediaItem()
            )
        }
        savePlaybackSession(asyncQueueWrite = true)
    }

    // === Session Persistence & Service Coordination ===

    fun savePlaybackSession(asyncQueueWrite: Boolean = false) {
        val state = _playbackState.value
        val queueToSave = activeQueue.ifEmpty { state.queue }
        if (queueToSave.isEmpty() || state.currentTrack == null) return

        sessionStore.saveQueueStructure(
            queue = queueToSave,
            currentIndex = state.currentIndex,
            positionMs = resolvedCurrentPositionMs(),
            isShuffleEnabled = state.isShuffleEnabled,
            repeatMode = state.repeatMode,
            async = asyncQueueWrite
        )
    }

    fun savePlaybackPositionCheckpoint() {
        val state = _playbackState.value
        if (state.currentTrack == null) return
        sessionStore.savePlaybackPosition(state.currentIndex, resolvedCurrentPositionMs())
    }

    fun restorePlaybackSession() {
        val restored = sessionStore.restoreSession() ?: return
        activeQueue = restored.queue
        val currentTrack = restored.queue[restored.currentIndex]
        val clampedPos = restored.currentPositionMs.coerceAtMost(
            if (currentTrack.durationMs > 0L) currentTrack.durationMs else Long.MAX_VALUE
        )
        updatePosition(clampedPos)
        updateState {
            it.copy(
                queue = restored.queue,
                currentIndex = restored.currentIndex,
                currentTrack = currentTrack,
                durationMs = currentTrack.durationMs,
                currentPositionMs = clampedPos,
                isPlaying = false,
                isShuffleEnabled = restored.isShuffleEnabled,
                repeatMode = restored.repeatMode,
                isPreloaded = restored.queue.size > 1
            )
        }
    }

    fun release() {
        if (isReleased) return
        savePlaybackSession(asyncQueueWrite = false)
        isReleased = true
        stopProgressTicker()
        interruptionController.release()
        try {
            _exoPlayer?.release()
        } catch (_: Exception) {}
        _exoPlayer = null
    }

    // === Private State & MediaItem Helpers ===

    private fun updateCurrentTrackFromPlayer() {
        val player = _exoPlayer ?: return
        if (activeQueue.isEmpty()) return
        val index = player.currentMediaItemIndex.coerceIn(0, activeQueue.size - 1)
        val currentTrack = activeQueue.getOrNull(index)
        val dur = if (player.duration > 0L) player.duration else (currentTrack?.durationMs ?: 0L)
        val pos = player.currentPosition.coerceAtLeast(0L)

        updatePosition(pos)
        updateState {
            it.copy(
                currentIndex = index,
                currentTrack = currentTrack,
                durationMs = dur,
                currentPositionMs = pos,
                isPreloaded = player.hasNextMediaItem()
            )
        }
        savePlaybackPositionCheckpoint()
        syncWidgetsAndNotification()
    }

    private fun resolvedCurrentPositionMs(): Long {
        val playerPos = _exoPlayer?.currentPosition ?: 0L
        return if (playerPos > 0L) {
            playerPos
        } else {
            maxOf(_playbackPositionMs.value, _playbackState.value.currentPositionMs, 0L)
        }
    }

    private fun updateState(transform: (PlaybackState) -> PlaybackState) {
        val updated = transform(_playbackState.value)
        _playbackState.value = updated
        PlaybackManagerProvider.updateSharedState(updated)
    }

    private fun updatePosition(positionMs: Long) {
        val safePos = positionMs.coerceAtLeast(0L)
        _playbackPositionMs.value = safePos
        PlaybackManagerProvider.updateSharedPosition(safePos)
    }

    private fun syncWidgetsAndNotification() {
        val state = _playbackState.value
        WidgetUpdater.updateAllWidgets(context, state.currentTrack, state.isPlaying)

        if (!MediaPlaybackService.isServiceRunning) {
            try {
                val serviceIntent = Intent(context, MediaPlaybackService::class.java)
                if (state.isPlaying) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(serviceIntent)
                    } else {
                        context.startService(serviceIntent)
                    }
                } else if (state.currentTrack != null) {
                    context.startService(serviceIntent)
                }
            } catch (_: Exception) {
                MediaNotificationManager.updateNotification(context, state.currentTrack, state.isPlaying)
            }
        }
    }

    private fun Track.toMediaItem(): MediaItem {
        return MediaItem.Builder()
            .setMediaId(id)
            .setUri(Uri.parse(uri))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(artist)
                    .setAlbumTitle(album)
                    .build()
            )
            .build()
    }

    companion object {
        const val SESSION_PREFS_NAME = PlaybackSessionStore.SESSION_PREFS_NAME
        private const val FOREGROUND_TICK_MS = 250L
        private const val BACKGROUND_TICK_MS = 1_000L
        private const val POSITION_CHECKPOINT_INTERVAL_MS = 10_000L
    }
}
