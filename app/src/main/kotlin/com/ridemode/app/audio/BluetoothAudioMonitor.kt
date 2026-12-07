package com.ridemode.app.audio

import android.content.ComponentName
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Subsystem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AudioRouteState(
    val earbudsConnected: Boolean = false,
    val outputLabel: String = "Phone speaker",
    val inputLabel: String = "Phone mic",
)

/**
 * Monitors Bluetooth & wired headset presence via [AudioManager.registerAudioDeviceCallback]
 * plus real-time external music playback so Smart Auto can keep BT mic ready when idle/paused
 * and preserve Stereo A2DP music when music plays.
 */
class BluetoothAudioMonitor(
    context: Context,
    private val diag: DiagSink,
    private val listenerComponent: ComponentName? = null,
    private val isOwnGuidancePlaying: () -> Boolean = { false },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val sessionManager = appContext.getSystemService(MediaSessionManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var registered = false
    private var playbackRegistered = false
    private var sessionsListenerRegistered = false
    private var prevBtCommAvailable = false
    private var onPresenceChanged: ((Boolean) -> Unit)? = null
    private val playbackLock = Any()
    private val musicTracker = MusicPlaybackTracker(pauseDebounceMs = 800L, pauseHintHoldMs = 700L, now = now)
    private val trackedControllers = mutableMapOf<MediaController, MediaController.Callback>()
    private val pauseDebounceRunnable = Runnable { evaluateMusicPlayback() }

    private val _route = MutableStateFlow(AudioRouteState())
    val route: StateFlow<AudioRouteState> = _route.asStateFlow()

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refresh(notify = onPresenceChanged != null)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refresh(notify = onPresenceChanged != null)
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            evaluateMusicPlayback()
        }
    }

    private val activeSessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        syncMediaControllerCallbacks(controllers.orEmpty())
        evaluateMusicPlayback()
    }

    /** Starts live UI tracking of connected audio devices. Safe to call once in Application.onCreate. */
    fun observePassive() {
        if (!registered) {
            audioManager.registerAudioDeviceCallback(callback, mainHandler)
            registered = true
        }
        refresh(notify = false)
    }

    fun start(onChanged: (Boolean) -> Unit): Boolean {
        onPresenceChanged = onChanged
        observePassive()
        startPlaybackMonitoring()
        return refresh(notify = false)
    }

    fun stop() {
        onPresenceChanged = null
        stopPlaybackMonitoring()
        clearEarbudMicRouting()
        refresh(notify = false)
    }

    fun isMusicPlaying(): Boolean = musicTracker.isPlaying

    fun activePlayingPackage(): String? {
        val component = listenerComponent ?: return null
        val ownPackage = appContext.packageName
        return try {
            sessionManager?.getActiveSessions(component).orEmpty()
                .firstOrNull { it.packageName != ownPackage && isSessionActivelyPlaying(it.playbackState?.state) }
                ?.packageName
        } catch (_: SecurityException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    fun isUsingEarbudMic(): Boolean = _route.value.inputLabel == "Headset mic"

    fun onExplicitPauseCommand() {
        mainHandler.removeCallbacks(pauseDebounceRunnable)
        synchronized(playbackLock) {
            musicTracker.onExplicitPauseCommand()
        }
    }

    fun onExplicitPlayCommand() {
        mainHandler.removeCallbacks(pauseDebounceRunnable)
        synchronized(playbackLock) {
            musicTracker.onExplicitPlayCommand()
        }
        mainHandler.post { evaluateMusicPlayback() }
    }

    fun refreshPlaybackState() {
        mainHandler.post { evaluateMusicPlayback() }
    }

    fun refreshPlaybackStateSync() {
        evaluateMusicPlayback()
    }

    private fun startPlaybackMonitoring() {
        if (!playbackRegistered) {
            try {
                audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
                playbackRegistered = true
            } catch (_: Exception) {
            }
        }
        val component = listenerComponent
        if (component != null && !sessionsListenerRegistered) {
            try {
                sessionManager?.addOnActiveSessionsChangedListener(activeSessionsListener, component, mainHandler)
                sessionsListenerRegistered = true
                syncMediaControllerCallbacks(sessionManager?.getActiveSessions(component).orEmpty())
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }
        synchronized(playbackLock) {
            musicTracker.reset(queryRawMusicPlaying())
        }
    }

    private fun stopPlaybackMonitoring() {
        mainHandler.removeCallbacks(pauseDebounceRunnable)
        if (playbackRegistered) {
            try {
                audioManager.unregisterAudioPlaybackCallback(playbackCallback)
            } catch (_: Exception) {
            }
            playbackRegistered = false
        }
        if (sessionsListenerRegistered) {
            try {
                sessionManager?.removeOnActiveSessionsChangedListener(activeSessionsListener)
            } catch (_: Exception) {
            }
            sessionsListenerRegistered = false
        }
        syncMediaControllerCallbacks(emptyList())
        synchronized(playbackLock) {
            musicTracker.reset(false)
        }
    }

    private fun syncMediaControllerCallbacks(controllers: List<MediaController>) {
        val ownPkg = appContext.packageName
        val external = controllers.filter { it.packageName != ownPkg }
        val toRemove = trackedControllers.keys.filter { it !in external }
        for (c in toRemove) {
            val cb = trackedControllers.remove(c)
            if (cb != null) {
                try {
                    c.unregisterCallback(cb)
                } catch (_: Exception) {
                }
            }
        }
        for (c in external) {
            if (c !in trackedControllers) {
                val cb = object : MediaController.Callback() {
                    override fun onPlaybackStateChanged(state: PlaybackState?) {
                        evaluateMusicPlayback()
                    }
                }
                try {
                    c.registerCallback(cb, mainHandler)
                    trackedControllers[c] = cb
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun evaluateMusicPlayback() {
        val raw = queryRawMusicPlaying()
        val stillPlaying = synchronized(playbackLock) {
            musicTracker.onRawState(raw)
            musicTracker.isPlaying
        }
        mainHandler.removeCallbacks(pauseDebounceRunnable)
        if (!raw && stillPlaying) {
            // Re-evaluate after debounce window so brief gaps between playlist tracks don't flip SCO.
            mainHandler.postDelayed(pauseDebounceRunnable, 820L)
        }
    }

    private fun queryRawMusicPlaying(): Boolean {
        val ownPackage = appContext.packageName
        val component = listenerComponent
        if (component != null) {
            try {
                val sessions = sessionManager?.getActiveSessions(component).orEmpty()
                    .filter { it.packageName != ownPackage }
                if (sessions.any { isSessionActivelyPlaying(it.playbackState?.state) }) {
                    return true
                }
                if (sessions.isNotEmpty() && !audioManager.isMusicActive) {
                    return false
                }
                if (sessions.any {
                        val st = it.playbackState?.state
                        st == PlaybackState.STATE_PAUSED || st == PlaybackState.STATE_STOPPED
                    }
                ) {
                    return false
                }
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            }
        }

        if (!audioManager.isMusicActive || isOwnGuidancePlaying()) {
            return false
        }
        val configs = try {
            audioManager.activePlaybackConfigurations
        } catch (_: Exception) {
            emptyList()
        }
        if (configs.isEmpty()) return true
        return configs.any { cfg ->
            val usage = cfg.audioAttributes.usage
            usage == AudioAttributes.USAGE_MEDIA ||
                usage == AudioAttributes.USAGE_GAME ||
                usage == AudioAttributes.USAGE_UNKNOWN
        }
    }

    private fun isSessionActivelyPlaying(state: Int?): Boolean = when (state) {
        PlaybackState.STATE_PLAYING,
        PlaybackState.STATE_BUFFERING,
        PlaybackState.STATE_FAST_FORWARDING,
        PlaybackState.STATE_REWINDING,
        PlaybackState.STATE_SKIPPING_TO_NEXT,
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
        PlaybackState.STATE_CONNECTING -> true
        else -> false
    }

    fun isEarbudsConnected(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { isExternalHeadsetOutput(it.type) }
    }

    fun isBluetoothHeadsetConnected(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || isBluetoothCommDevice(it.type) } ||
            hasBluetoothCommDevice()
    }

    private fun hasBluetoothCommDevice(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices.any { isBluetoothCommDevice(it.type) }
        } else {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).any { isBluetoothCommDevice(it.type) }
        }

    /** Uses Bluetooth earbud mic only when explicitly enabled AND connected; otherwise phone mic. Returns true if using earbud mic. */
    @Suppress("DEPRECATION")
    fun applyInputRouting(useEarbudMic: Boolean): Boolean {
        if (!useEarbudMic || !isBluetoothHeadsetConnected()) {
            val changed = _route.value.inputLabel != "Phone mic"
            clearEarbudMicRouting()
            _route.value = _route.value.copy(inputLabel = "Phone mic")
            if (changed) {
                diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.INPUT_PHONE_MIC))
            }
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val scoOrBle = audioManager.availableCommunicationDevices.firstOrNull {
                isBluetoothCommDevice(it.type)
            }
            if (scoOrBle != null) {
                try {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    audioManager.setCommunicationDevice(scoOrBle)
                } catch (_: Exception) {
                }
                val changed = _route.value.inputLabel != "Headset mic"
                _route.value = _route.value.copy(inputLabel = "Headset mic")
                if (changed) {
                    diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.INPUT_EARBUD_MIC))
                }
                return true
            }
        } else if (findBluetoothInputDevice() != null || audioManager.isBluetoothScoAvailableOffCall) {
            try {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                val changed = _route.value.inputLabel != "Headset mic"
                _route.value = _route.value.copy(inputLabel = "Headset mic")
                if (changed) {
                    diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.INPUT_EARBUD_MIC))
                }
                return true
            } catch (_: Exception) {
            }
        }
        clearEarbudMicRouting()
        _route.value = _route.value.copy(inputLabel = "Phone mic")
        diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.INPUT_PHONE_MIC))
        return false
    }

    @Suppress("DEPRECATION")
    fun ensureEarbudMicRoutingActive() {
        if (!isBluetoothHeadsetConnected()) return
        val needsReassert = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.mode != AudioManager.MODE_IN_COMMUNICATION ||
                !isBluetoothCommDevice(audioManager.communicationDevice?.type ?: -1)
        } else {
            audioManager.mode != AudioManager.MODE_IN_COMMUNICATION || !audioManager.isBluetoothScoOn
        }
        if (needsReassert) {
            applyInputRouting(true)
        }
    }

    fun findBluetoothInputDevice(): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return inputs.firstOrNull { isBluetoothCommDevice(it.type) }
    }

    fun findBuiltInMicDevice(): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    @Suppress("DEPRECATION")
    fun clearEarbudMicRouting() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                if (audioManager.isBluetoothScoOn) {
                    audioManager.isBluetoothScoOn = false
                }
                audioManager.stopBluetoothSco()
            }
            if (audioManager.mode != AudioManager.MODE_NORMAL) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {
        }
    }

    private fun refresh(notify: Boolean): Boolean {
        val prev = _route.value.earbudsConnected
        val prevComm = prevBtCommAvailable
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val extOut = outputs.firstOrNull { isExternalHeadsetOutput(it.type) }
        val connected = extOut != null
        val commAvail = hasBluetoothCommDevice()
        prevBtCommAvailable = commAvail
        val deviceName = extOut?.productName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val outLabel = when {
            extOut == null -> "Phone speaker"
            extOut.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || isBluetoothCommDevice(extOut.type) ->
                deviceName ?: "Bluetooth headset"
            extOut.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                extOut.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                extOut.type == AudioDeviceInfo.TYPE_USB_HEADSET -> deviceName ?: "Wired headset"
            else -> "Phone speaker"
        }
        val inLabel = if (!connected) "Phone mic" else _route.value.inputLabel
        _route.value = AudioRouteState(
            earbudsConnected = connected,
            outputLabel = outLabel,
            inputLabel = inLabel,
        )
        if (notify && connected != prev) {
            diag.record(
                DiagEvent(
                    now(),
                    Subsystem.AUDIO,
                    if (connected) DiagCode.BT_CONNECTED else DiagCode.BT_DISCONNECTED,
                ),
            )
        }
        if (notify && (connected != prev || commAvail != prevComm)) {
            onPresenceChanged?.invoke(connected)
        }
        return connected
    }

    private fun isBluetoothCommDevice(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    private fun isExternalHeadsetOutput(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            isBluetoothCommDevice(type) ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET
}
