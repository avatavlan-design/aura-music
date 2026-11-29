package org.anmon.playback

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates audio routing provenance, Bluetooth/headphone disconnect guards, phone/VoIP call
 * interruption recovery, and partial recovery wake-locks for [PlaybackManager].
 *
 * **Core Safety Invariant**:
 * If playback started on an external output (Bluetooth A2DP/BLE, car stereo, USB/wired headset)
 * and that output disconnects during a cellular or third-party VoIP call (e.g. Snapchat), playback
 * MUST remain paused when the call ends rather than leaking audio through the phone's speakers.
 */
internal class AudioInterruptionController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val isCurrentlyPlaying: () -> Boolean,
    private val getCurrentSuppressionReason: () -> Int,
    private val forcePausePlayer: () -> Unit,
    private val onInterruptionPausedUi: () -> Unit,
    private val onAutoResumeAllowed: () -> Unit
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private var recoveryWakeLock: PowerManager.WakeLock? = null

    private var callRecoveryJob: Job? = null
    private var bluetoothReconnectJob: Job? = null

    // === Interruption & Output Provenance State ===

    @Volatile
    var userIntendsPlayback: Boolean = false

    @Volatile
    var isWaitingForCallOrFocusRecovery: Boolean = false

    @Volatile
    var isWaitingForBluetoothOrOutputReconnect: Boolean = false

    @Volatile
    var wasPlayingOnExternalOutput: Boolean = false

    @Volatile
    var externalOutputDisconnectedDuringInterruption: Boolean = false

    /** Optional override for deterministic unit testing of external audio output connectivity. */
    var externalOutputConnectedOverrideForTesting: Boolean? = null

    val isWaitingToAutoResume: Boolean
        get() = userIntendsPlayback && (isWaitingForCallOrFocusRecovery || isWaitingForBluetoothOrOutputReconnect)

    private var lastInterruptionTimestampMs: Long = 0L
    private var lastExternalPauseTimestampMs: Long = 0L
    private var lastAutoResumeTimestampMs: Long = 0L
    private var initialDeviceCallbackFired: Boolean = false
    private var audioDeviceCallbackRegistered: Boolean = false
    private var noisyReceiverRegistered: Boolean = false

    // === System Receivers & AudioDeviceCallback ===

    /** Stays registered even while ExoPlayer is suppressed during a call so mid-call BT loss is never missed. */
    private val noisyBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                if (userIntendsPlayback || isCurrentlyPlaying() || isWaitingForCallOrFocusRecovery) {
                    wasPlayingOnExternalOutput = true
                    externalOutputDisconnectedDuringInterruption = true
                    onBluetoothOrOutputDisconnected()
                }
            }
        }
    }

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (!initialDeviceCallbackFired) {
                initialDeviceCallbackFired = true
                if (addedDevices.any { it.isSink && isExternalMediaOutputDevice(it.type) } &&
                    (isCurrentlyPlaying() || userIntendsPlayback)
                ) {
                    wasPlayingOnExternalOutput = true
                }
                return
            }

            val hasScoCallDevice = addedDevices.any { it.isSink && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            if (hasScoCallDevice) {
                onCallOrFocusInterruptionStarted(verifyCallStarted = false)
            }

            val hasExternalMediaOutput = addedDevices.any { it.isSink && isExternalMediaOutputDevice(it.type) }
            if (hasExternalMediaOutput) {
                if (isCurrentlyPlaying() || userIntendsPlayback) {
                    wasPlayingOnExternalOutput = true
                }
                externalOutputDisconnectedDuringInterruption = false
                onBluetoothOrOutputReconnected()
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val removedExternalMediaOutput = removedDevices.any { it.isSink && isExternalMediaOutputDevice(it.type) }
            if (removedExternalMediaOutput) {
                if (userIntendsPlayback || isCurrentlyPlaying() || isWaitingForCallOrFocusRecovery ||
                    (System.currentTimeMillis() - lastExternalPauseTimestampMs) <= 4_000L
                ) {
                    wasPlayingOnExternalOutput = true
                    externalOutputDisconnectedDuringInterruption = true
                }
                onBluetoothOrOutputDisconnected()
            }

            val removedScoCallDevice = removedDevices.any { it.isSink && it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            if (removedScoCallDevice && isWaitingForCallOrFocusRecovery && userIntendsPlayback) {
                startCallAndFocusRecoveryMonitor(verifyCallStarted = false)
            }
        }
    }

    // === Lifecycle Registration ===

    fun registerMonitoring() {
        if (!audioDeviceCallbackRegistered) {
            try {
                initialDeviceCallbackFired = false
                audioManager?.registerAudioDeviceCallback(
                    audioDeviceCallback,
                    Handler(Looper.getMainLooper())
                )
                audioDeviceCallbackRegistered = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register AudioDeviceCallback", e)
            }
        }
        if (!noisyReceiverRegistered) {
            try {
                ContextCompat.registerReceiver(
                    context,
                    noisyBroadcastReceiver,
                    IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    ContextCompat.RECEIVER_EXPORTED
                )
                noisyReceiverRegistered = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to register noisy broadcast receiver", e)
            }
        }
    }

    fun unregisterMonitoring() {
        if (audioDeviceCallbackRegistered) {
            try {
                audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
            } catch (_: Exception) {}
            audioDeviceCallbackRegistered = false
        }
        if (noisyReceiverRegistered) {
            try {
                context.unregisterReceiver(noisyBroadcastReceiver)
            } catch (_: Exception) {}
            noisyReceiverRegistered = false
        }
    }

    // === Routing & Interruption Queries ===

    fun isPhoneCallActive(): Boolean {
        val am = audioManager ?: return false
        return when (am.mode) {
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_CALL_SCREENING -> true
            else -> false
        }
    }

    fun isExternalMediaOutputConnected(): Boolean {
        externalOutputConnectedOverrideForTesting?.let { return it }
        val am = audioManager ?: return false
        return try {
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.any { it.isSink && isExternalMediaOutputDevice(it.type) }
        } catch (_: Exception) {
            false
        }
    }

    fun requiresExternalOutputForAutoResume(): Boolean {
        return wasPlayingOnExternalOutput || externalOutputDisconnectedDuringInterruption
    }

    /**
     * Synchronous check used when a phone/VoIP call ends to decide whether playback is allowed
     * to auto-resume or must stay paused because the Bluetooth device disconnected.
     */
    fun canAutoResumeAfterCallEnded(): Boolean {
        if (!userIntendsPlayback || isPhoneCallActive()) return false
        if (requiresExternalOutputForAutoResume() && !isExternalMediaOutputConnected()) {
            return false
        }
        return true
    }

    fun shouldIgnoreDuplicateAvrcpPause(): Boolean {
        return (System.currentTimeMillis() - lastAutoResumeTimestampMs) < 2_000L && isCurrentlyPlaying()
    }

    fun markExternalPauseTimestamp() {
        lastExternalPauseTimestampMs = System.currentTimeMillis()
    }

    fun onExplicitUserPlayStarted() {
        userIntendsPlayback = true
        wasPlayingOnExternalOutput = isExternalMediaOutputConnected()
        externalOutputDisconnectedDuringInterruption = false
        isWaitingForCallOrFocusRecovery = false
        isWaitingForBluetoothOrOutputReconnect = false
        callRecoveryJob?.cancel()
        bluetoothReconnectJob?.cancel()
    }

    fun onExplicitUserPaused() {
        userIntendsPlayback = false
        isWaitingForCallOrFocusRecovery = false
        isWaitingForBluetoothOrOutputReconnect = false
        externalOutputDisconnectedDuringInterruption = false
        callRecoveryJob?.cancel()
        bluetoothReconnectJob?.cancel()
        releaseRecoveryWakeLock()
    }

    fun onPlaybackEndedNormally() {
        userIntendsPlayback = false
        isWaitingForCallOrFocusRecovery = false
        isWaitingForBluetoothOrOutputReconnect = false
        externalOutputDisconnectedDuringInterruption = false
        releaseRecoveryWakeLock()
    }

    // === Interruption State Machine ===

    fun onBluetoothOrOutputDisconnected() {
        val now = System.currentTimeMillis()
        val recentlyExternallyPaused = (now - lastExternalPauseTimestampMs) <= 4_000L
        if (userIntendsPlayback || isCurrentlyPlaying() || isWaitingForCallOrFocusRecovery || recentlyExternallyPaused) {
            userIntendsPlayback = true
            wasPlayingOnExternalOutput = true
            externalOutputDisconnectedDuringInterruption = true
            isWaitingForBluetoothOrOutputReconnect = true
            lastInterruptionTimestampMs = now
            acquireRecoveryWakeLock()

            // Force ExoPlayer paused even if suppressed by an ongoing call so audio never leaks on speakers
            forcePausePlayer()
            onInterruptionPausedUi()
        }
    }

    fun onBluetoothOrOutputReconnected() {
        val now = System.currentTimeMillis()
        val withinRecoveryWindow = (now - lastInterruptionTimestampMs) <= AUTO_RESUME_WINDOW_MS
        if (!userIntendsPlayback ||
            (!isWaitingForBluetoothOrOutputReconnect && !isWaitingForCallOrFocusRecovery) ||
            !withinRecoveryWindow
        ) {
            return
        }

        externalOutputDisconnectedDuringInterruption = false
        bluetoothReconnectJob?.cancel()
        bluetoothReconnectJob = scope.launch(Dispatchers.Main) {
            // Allow 750ms for Bluetooth A2DP sink routing handshake to stabilize
            delay(750)
            if (userIntendsPlayback && !isPhoneCallActive() && isExternalMediaOutputConnected()) {
                isWaitingForBluetoothOrOutputReconnect = false
                lastAutoResumeTimestampMs = System.currentTimeMillis()
                onAutoResumeAllowed()

                // Follow-up check for car head units that take an extra moment to activate A2DP
                delay(1500)
                if (userIntendsPlayback && !isPhoneCallActive() && !isCurrentlyPlaying() && isExternalMediaOutputConnected()) {
                    lastAutoResumeTimestampMs = System.currentTimeMillis()
                    onAutoResumeAllowed()
                }
                if (!isWaitingForCallOrFocusRecovery) {
                    releaseRecoveryWakeLock()
                }
            }
        }
    }

    fun onCallOrFocusInterruptionStarted(verifyCallStarted: Boolean = false) {
        val now = System.currentTimeMillis()
        val recentlyExternallyPaused = (now - lastExternalPauseTimestampMs) <= 4_000L
        if (!userIntendsPlayback && !isCurrentlyPlaying() && !recentlyExternallyPaused) {
            return
        }

        if (isExternalMediaOutputConnected()) {
            wasPlayingOnExternalOutput = true
        }

        userIntendsPlayback = true
        isWaitingForCallOrFocusRecovery = true
        lastInterruptionTimestampMs = now
        acquireRecoveryWakeLock()

        onInterruptionPausedUi()
        startCallAndFocusRecoveryMonitor(verifyCallStarted)
    }

    fun startCallAndFocusRecoveryMonitor(verifyCallStarted: Boolean) {
        callRecoveryJob?.cancel()
        callRecoveryJob = scope.launch(Dispatchers.Main) {
            if (verifyCallStarted) {
                var detectedCallOrTransient = false
                for (i in 0 until 10) {
                    val suppression = getCurrentSuppressionReason()
                    if (isPhoneCallActive() || suppression != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                        detectedCallOrTransient = true
                        break
                    }
                    delay(250)
                }
                if (!detectedCallOrTransient && !isWaitingForBluetoothOrOutputReconnect) {
                    // Permanent focus loss to another standalone media player app (not a phone call)
                    isWaitingForCallOrFocusRecovery = false
                    userIntendsPlayback = false
                    releaseRecoveryWakeLock()
                    return@launch
                }
            }

            while (isActive && userIntendsPlayback && isWaitingForCallOrFocusRecovery) {
                val suppression = getCurrentSuppressionReason()
                val callActive = isPhoneCallActive()
                if (!callActive && suppression == Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                    if (requiresExternalOutputForAutoResume() && !isExternalMediaOutputConnected()) {
                        forcePausePlayer()
                    }

                    // Wait briefly for voice-to-media audio route (e.g. car HFP -> A2DP) to settle
                    delay(750)
                    val stillClear = !isPhoneCallActive() &&
                        getCurrentSuppressionReason() == Player.PLAYBACK_SUPPRESSION_REASON_NONE

                    if (stillClear && userIntendsPlayback) {
                        if (requiresExternalOutputForAutoResume()) {
                            // Allow up to 1.5s for HFP -> A2DP handover if BT did not explicitly disconnect
                            if (!externalOutputDisconnectedDuringInterruption && !isExternalMediaOutputConnected()) {
                                for (attempt in 0 until 6) {
                                    delay(250)
                                    if (isExternalMediaOutputConnected()) break
                                }
                            }

                            if (!isExternalMediaOutputConnected()) {
                                // Bluetooth disconnected: stay paused instead of playing out of phone speakers
                                forcePausePlayer()
                                isWaitingForCallOrFocusRecovery = false
                                isWaitingForBluetoothOrOutputReconnect = true
                                onInterruptionPausedUi()
                                break
                            }
                        }

                        isWaitingForCallOrFocusRecovery = false
                        isWaitingForBluetoothOrOutputReconnect = false
                        externalOutputDisconnectedDuringInterruption = false
                        lastInterruptionTimestampMs = System.currentTimeMillis()
                        lastAutoResumeTimestampMs = System.currentTimeMillis()
                        onAutoResumeAllowed()

                        delay(1800)
                        if (userIntendsPlayback && !isPhoneCallActive() && !isCurrentlyPlaying() && canAutoResumeAfterCallEnded()) {
                            lastAutoResumeTimestampMs = System.currentTimeMillis()
                            onAutoResumeAllowed()
                        }
                        releaseRecoveryWakeLock()
                        break
                    }
                }
                delay(400)
            }
        }
    }

    fun release() {
        userIntendsPlayback = false
        isWaitingForCallOrFocusRecovery = false
        isWaitingForBluetoothOrOutputReconnect = false
        wasPlayingOnExternalOutput = false
        externalOutputDisconnectedDuringInterruption = false
        callRecoveryJob?.cancel()
        bluetoothReconnectJob?.cancel()
        unregisterMonitoring()
        releaseRecoveryWakeLock()
    }

    // === WakeLock & Device Classification Helpers ===

    private fun acquireRecoveryWakeLock() {
        try {
            val wl = recoveryWakeLock ?: powerManager?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "AuraMusic:PlaybackRecoveryWakeLock"
            )?.apply {
                setReferenceCounted(false)
            }.also { recoveryWakeLock = it }

            if (wl != null && !wl.isHeld) {
                wl.acquire(RECOVERY_WAKELOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire recovery wake lock", e)
        }
    }

    private fun releaseRecoveryWakeLock() {
        try {
            recoveryWakeLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (_: Exception) {}
    }

    private fun isExternalMediaOutputDevice(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
            type == AudioDeviceInfo.TYPE_BLE_BROADCAST ||
            type == AudioDeviceInfo.TYPE_HEARING_AID ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG
    }

    companion object {
        private const val TAG = "AudioInterruptionCtrl"
        private const val AUTO_RESUME_WINDOW_MS = 30 * 60 * 1000L // 30 minutes
        private const val RECOVERY_WAKELOCK_TIMEOUT_MS = 15 * 60 * 1000L // 15 minutes
    }
}
