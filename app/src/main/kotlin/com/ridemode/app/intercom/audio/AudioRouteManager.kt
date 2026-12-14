package com.ridemode.app.intercom.audio

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.intercom.diag.IntercomLog
import com.ridemode.app.settings.InputSource
import com.ridemode.app.settings.IntercomAudioOutput
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class PlayoutTarget(
    val device: AudioDeviceInfo?,
    val useMediaUsage: Boolean,
    val label: String,
    val isBluetoothComm: Boolean,
)

/**
 * Manages Bluetooth SCO/BLE/A2DP, wired headset, and Phone speaker routing (§8.1).
 * Supports Android 12+ (API 31+) `setCommunicationDevice` and Android 10-11 (API 29-30) `startBluetoothSco`,
 * actively locks the chosen output route against OS route drift, and sets `AudioTrack.preferredDevice`.
 */
class AudioRouteManager(
    private val context: Context,
    private val log: IntercomLog,
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listenerExecutor = Executors.newSingleThreadExecutor()

    private var focusRequest: AudioFocusRequest? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var activeHeadset: AudioDeviceInfo? = null
    private var pendingLostRunnable: Runnable? = null

    @Volatile private var preferredOutputMode: IntercomAudioOutput = IntercomAudioOutput.AUTO
    @Volatile private var routeActive: Boolean = false
    @Volatile private var currentTarget: PlayoutTarget = PlayoutTarget(
        device = null,
        useMediaUsage = false,
        label = "Auto",
        isBluetoothComm = false,
    )

    private var activeCommGuardListener: Any? = null
    private var activeScoGuardReceiver: BroadcastReceiver? = null
    private val reassertPending = AtomicBoolean(false)

    fun setPreferredOutputMode(mode: IntercomAudioOutput) {
        preferredOutputMode = mode
    }

    fun getPreferredOutputMode(): IntercomAudioOutput = preferredOutputMode

    fun currentPlayoutTarget(): PlayoutTarget = currentTarget

    fun resolvePreviewOutputLabel(mode: IntercomAudioOutput = preferredOutputMode): String {
        if (routeActive) return currentTarget.label
        return when (mode) {
            IntercomAudioOutput.PHONE_SPEAKER -> "Phone speaker"
            IntercomAudioOutput.BLUETOOTH -> {
                val bt = findConnectedBluetoothAny()
                deviceDisplayName(bt, "Bluetooth earbuds")
            }
            IntercomAudioOutput.AUTO -> {
                val hs = findConnectedHeadsetAny()
                if (hs != null) deviceDisplayName(hs, "Headset") else "Phone speaker"
            }
        }
    }

    fun hasBluetoothConnect(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH) ==
                PackageManager.PERMISSION_GRANTED
        }

    fun findConnectedHeadset(): AudioDeviceInfo? {
        if (!hasBluetoothConnect()) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices.firstOrNull {
                isBtCommType(it.type)
            }
        } else {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
        }
    }

    fun findConnectedHeadsetAny(): AudioDeviceInfo? {
        if (!hasBluetoothConnect()) return null
        return findConnectedCommDevice(includeWired = true) ?: findConnectedA2dpOutput()
    }

    private fun findConnectedBluetoothAny(): AudioDeviceInfo? {
        if (!hasBluetoothConnect()) return null
        return findConnectedCommDevice(includeWired = false) ?: findConnectedA2dpOutput()
    }

    private fun findConnectedCommDevice(includeWired: Boolean): AudioDeviceInfo? {
        if (!hasBluetoothConnect()) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devs = audioManager.availableCommunicationDevices
            devs.firstOrNull { isBtCommType(it.type) }
                ?: if (includeWired) devs.firstOrNull { isWiredHeadsetType(it.type) } else null
        } else {
            val outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                ?: if (includeWired) outs.firstOrNull { isWiredHeadsetType(it.type) } else null
        }
    }

    private fun findConnectedA2dpOutput(): AudioDeviceInfo? {
        if (!hasBluetoothConnect()) return null
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }
    }

    private fun findBuiltInSpeakerDevice(): AudioDeviceInfo? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } ?: audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
        } else {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
        }

    fun findConnectedInputDevice(inputSource: InputSource = InputSource.AUTO): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val builtIn = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        if (inputSource == InputSource.PHONE_MIC) return builtIn
        if (preferredOutputMode == IntercomAudioOutput.PHONE_SPEAKER && inputSource != InputSource.EARBUD_MIC) {
            return builtIn
        }
        if (currentTarget.useMediaUsage) {
            // A2DP-only fallback uses normal mode playback; keep phone mic so SCO isn't hijacked.
            return builtIn
        }
        if (!hasBluetoothConnect()) return builtIn
        return inputs.firstOrNull { isBtCommType(it.type) } ?: builtIn
    }

    fun startWatchingHeadset(onLost: () -> Unit, onReturned: () -> Unit) {
        stopWatchingHeadset()
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (preferredOutputMode == IntercomAudioOutput.PHONE_SPEAKER || findConnectedHeadsetAny() != null) {
                    pendingLostRunnable?.let { mainHandler.removeCallbacks(it) }
                    pendingLostRunnable = null
                    onReturned()
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (preferredOutputMode == IntercomAudioOutput.PHONE_SPEAKER) return
                if (findConnectedHeadsetAny() == null && pendingLostRunnable == null) {
                    val runnable = Runnable {
                        pendingLostRunnable = null
                        if (preferredOutputMode != IntercomAudioOutput.PHONE_SPEAKER && findConnectedHeadsetAny() == null) {
                            onLost()
                        }
                    }
                    pendingLostRunnable = runnable
                    // Debounce brief BT A2DP <-> SCO profile transitions on Samsung One UI.
                    mainHandler.postDelayed(runnable, 600L)
                }
            }
        }
        deviceCallback = cb
        audioManager.registerAudioDeviceCallback(cb, mainHandler)
    }

    fun stopWatchingHeadset() {
        pendingLostRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLostRunnable = null
        deviceCallback?.let {
            try {
                audioManager.unregisterAudioDeviceCallback(it)
            } catch (_: Exception) {
            }
        }
        deviceCallback = null
    }

    /**
     * Requests audio focus and applies the selected [preferredOutputMode]:
     * - [IntercomAudioOutput.PHONE_SPEAKER]: routes directly to phone loudspeaker.
     * - [IntercomAudioOutput.BLUETOOTH] / [IntercomAudioOutput.AUTO]: locks Bluetooth SCO/BLE
     *   (or wired headset in AUTO), falling back to A2DP media route if AirPods have A2DP-only,
     *   and never silently leaking to phone speaker when earbuds are connected.
     */
    fun acquireRoute(): Boolean {
        stopActiveRouteGuards()
        val mode = preferredOutputMode

        if (mode == IntercomAudioOutput.PHONE_SPEAKER) {
            return acquireSpeakerRoute()
        }

        val includeWired = (mode == IntercomAudioOutput.AUTO)
        val commDevice = findConnectedCommDevice(includeWired = includeWired)
        val a2dpFallback = findConnectedA2dpOutput()

        if (commDevice == null && a2dpFallback == null) {
            if (mode == IntercomAudioOutput.AUTO) {
                return acquireSpeakerRoute()
            }
            log.event(DiagCode.INTERCOM_ROUTE_ERROR, Outcome.REJECTED)
            return false
        }

        requestVoiceFocus(useMedia = false)

        if (commDevice != null && isWiredHeadsetType(commDevice.type)) {
            @Suppress("DEPRECATION")
            try {
                audioManager.isSpeakerphoneOn = false
                audioManager.isBluetoothScoOn = false
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    audioManager.setCommunicationDevice(commDevice)
                }
            } catch (_: Exception) {
            }
            activeHeadset = commDevice
            currentTarget = PlayoutTarget(
                device = commDevice,
                useMediaUsage = false,
                label = deviceDisplayName(commDevice, "Wired headset"),
                isBluetoothComm = false,
            )
            routeActive = true
            startActiveRouteGuards(commDevice)
            log.event(DiagCode.INTERCOM_ROUTE_READY)
            return true
        }

        // Attempt Bluetooth SCO / BLE communication route first.
        if (commDevice != null) {
            @Suppress("DEPRECATION")
            try {
                audioManager.isSpeakerphoneOn = false
            } catch (_: Exception) {
            }
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

            val commOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                var res = trySetCommunicationDeviceApi31(commDevice)
                if (!res) {
                    val retryDevice = findConnectedCommDevice(includeWired = false)
                    if (retryDevice != null) res = trySetCommunicationDeviceApi31(retryDevice)
                }
                res
            } else {
                try {
                    Thread.sleep(150L)
                } catch (_: InterruptedException) {
                }
                var res = tryAcquireLegacySco()
                if (!res) {
                    resetLegacyScoBeforeRetry()
                    res = tryAcquireLegacySco()
                }
                res
            }

            if (commOk) {
                val resolvedDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    audioManager.communicationDevice ?: commDevice
                } else {
                    findConnectedCommDevice(includeWired = false) ?: commDevice
                }
                activeHeadset = resolvedDevice
                currentTarget = PlayoutTarget(
                    device = resolvedDevice,
                    useMediaUsage = false,
                    label = deviceDisplayName(resolvedDevice, "Bluetooth earbuds"),
                    isBluetoothComm = true,
                )
                routeActive = true
                startActiveRouteGuards(resolvedDevice)
                log.event(DiagCode.INTERCOM_ROUTE_READY)
                return true
            }
        }

        // If SCO/BLE failed or wasn't exposed (e.g. AirPods A2DP-only), route over A2DP instead of phone speaker!
        if (a2dpFallback != null) {
            return acquireA2dpMediaRoute(a2dpFallback)
        }

        releaseRoute()
        log.event(DiagCode.INTERCOM_ROUTE_ERROR, Outcome.ERROR)
        return false
    }

    @Suppress("DEPRECATION")
    private fun acquireSpeakerRoute(): Boolean {
        requestVoiceFocus(useMedia = false)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                if (audioManager.isBluetoothScoOn) audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            val speaker = findBuiltInSpeakerDevice()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && speaker != null) {
                audioManager.setCommunicationDevice(speaker)
            }
            audioManager.isSpeakerphoneOn = true
            activeHeadset = speaker
            currentTarget = PlayoutTarget(
                device = speaker,
                useMediaUsage = false,
                label = "Phone speaker",
                isBluetoothComm = false,
            )
            routeActive = true
            if (speaker != null) {
                startActiveRouteGuards(speaker)
            }
            log.event(DiagCode.INTERCOM_ROUTE_READY)
            return true
        } catch (_: Exception) {
            releaseRoute()
            log.event(DiagCode.INTERCOM_ROUTE_ERROR, Outcome.ERROR)
            return false
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireA2dpMediaRoute(a2dpDevice: AudioDeviceInfo): Boolean {
        requestVoiceFocus(useMedia = true)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                if (audioManager.isBluetoothScoOn) audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
            activeHeadset = a2dpDevice
            currentTarget = PlayoutTarget(
                device = a2dpDevice,
                useMediaUsage = true,
                label = "${deviceDisplayName(a2dpDevice, "Bluetooth")} (Media)",
                isBluetoothComm = false,
            )
            routeActive = true
            log.event(DiagCode.INTERCOM_ROUTE_READY)
            return true
        } catch (_: Exception) {
            releaseRoute()
            log.event(DiagCode.INTERCOM_ROUTE_ERROR, Outcome.ERROR)
            return false
        }
    }

    private fun requestVoiceFocus(useMedia: Boolean) {
        focusRequest?.let { old ->
            try {
                audioManager.abandonAudioFocusRequest(old)
            } catch (_: Exception) {
            }
            focusRequest = null
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(if (useMedia) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { }
            .build()
        val focusRes = audioManager.requestAudioFocus(req)
        if (focusRes == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            focusRequest = req
        }
    }

    private fun startActiveRouteGuards(targetDevice: AudioDeviceInfo) {
        stopActiveRouteGuards()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val guard = AudioManager.OnCommunicationDeviceChangedListener { current ->
                if (!routeActive) return@OnCommunicationDeviceChangedListener
                val desiredType = targetDevice.type
                val drifted = when {
                    preferredOutputMode == IntercomAudioOutput.PHONE_SPEAKER ->
                        current?.type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    isBtCommType(desiredType) ->
                        current == null || !isBtCommType(current.type)
                    isWiredHeadsetType(desiredType) ->
                        current == null || !isWiredHeadsetType(current.type)
                    else -> false
                }
                if (drifted && reassertPending.compareAndSet(false, true)) {
                    mainHandler.postDelayed({
                        reassertPending.set(false)
                        if (!routeActive) return@postDelayed
                        try {
                            val refreshTarget = when {
                                preferredOutputMode == IntercomAudioOutput.PHONE_SPEAKER -> findBuiltInSpeakerDevice()
                                isBtCommType(desiredType) -> findConnectedCommDevice(includeWired = false)
                                else -> findConnectedCommDevice(includeWired = true)
                            } ?: targetDevice
                            @Suppress("DEPRECATION")
                            audioManager.isSpeakerphoneOn = (preferredOutputMode == IntercomAudioOutput.PHONE_SPEAKER)
                            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                            audioManager.setCommunicationDevice(refreshTarget)
                        } catch (_: Exception) {
                        }
                    }, 120L)
                }
            }
            activeCommGuardListener = guard
            try {
                audioManager.addOnCommunicationDeviceChangedListener(listenerExecutor, guard)
            } catch (_: Exception) {
            }
        } else if (isBtCommType(targetDevice.type)) {
            val receiver = object : BroadcastReceiver() {
                @Suppress("DEPRECATION")
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (!routeActive || isInitialStickyBroadcast) return
                    if (preferredOutputMode == IntercomAudioOutput.PHONE_SPEAKER) return
                    val state = intent?.getIntExtra(
                        AudioManager.EXTRA_SCO_AUDIO_STATE,
                        AudioManager.SCO_AUDIO_STATE_ERROR,
                    ) ?: return
                    if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED &&
                        findConnectedCommDevice(includeWired = false) != null &&
                        reassertPending.compareAndSet(false, true)
                    ) {
                        mainHandler.postDelayed({
                            reassertPending.set(false)
                            if (!routeActive || preferredOutputMode == IntercomAudioOutput.PHONE_SPEAKER) return@postDelayed
                            try {
                                audioManager.isSpeakerphoneOn = false
                                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                                audioManager.startBluetoothSco()
                                audioManager.isBluetoothScoOn = true
                            } catch (_: Exception) {
                            }
                        }, 200L)
                    }
                }
            }
            activeScoGuardReceiver = receiver
            try {
                appContext.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
            } catch (_: Exception) {
            }
        }
    }

    private fun stopActiveRouteGuards() {
        reassertPending.set(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (activeCommGuardListener as? AudioManager.OnCommunicationDeviceChangedListener)?.let {
                try {
                    audioManager.removeOnCommunicationDeviceChangedListener(it)
                } catch (_: Exception) {
                }
            }
            activeCommGuardListener = null
        }
        activeScoGuardReceiver?.let {
            try {
                appContext.unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        activeScoGuardReceiver = null
    }

    private fun deviceDisplayName(device: AudioDeviceInfo?, fallback: String): String {
        val raw = device?.productName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        return raw ?: fallback
    }

    private fun isWiredHeadsetType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET

    private fun isBtCommType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    @RequiresApi(Build.VERSION_CODES.S)
    private fun isSameBtCommDevice(current: AudioDeviceInfo?, target: AudioDeviceInfo): Boolean {
        if (current == null) return false
        return current.id == target.id || (isBtCommType(current.type) && isBtCommType(target.type))
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun trySetCommunicationDeviceApi31(device: AudioDeviceInfo): Boolean {
        if (isSameBtCommDevice(audioManager.communicationDevice, device)) return true
        val latch = CountDownLatch(1)
        val listener = AudioManager.OnCommunicationDeviceChangedListener { dev ->
            if (isSameBtCommDevice(dev, device)) {
                latch.countDown()
            }
        }
        return try {
            audioManager.addOnCommunicationDeviceChangedListener(listenerExecutor, listener)
            val requested = audioManager.setCommunicationDevice(device)
            if (!requested) return false
            if (isSameBtCommDevice(audioManager.communicationDevice, device)) return true
            latch.await(2_500L, TimeUnit.MILLISECONDS)
            isSameBtCommDevice(audioManager.communicationDevice, device)
        } catch (_: Exception) {
            false
        } finally {
            try {
                audioManager.removeOnCommunicationDeviceChangedListener(listener)
            } catch (_: Exception) {
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resetLegacyScoBeforeRetry() {
        try {
            audioManager.isBluetoothScoOn = false
            audioManager.stopBluetoothSco()
            Thread.sleep(200L)
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun tryAcquireLegacySco(): Boolean {
        if (audioManager.isBluetoothScoOn) return true
        val latch = CountDownLatch(1)
        val connected = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (isInitialStickyBroadcast) return
                val state = intent?.getIntExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_ERROR,
                ) ?: return
                when (state) {
                    AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                        try {
                            audioManager.isBluetoothScoOn = true
                        } catch (_: Exception) {
                        }
                        connected.set(true)
                        latch.countDown()
                    }
                    AudioManager.SCO_AUDIO_STATE_ERROR -> {
                        latch.countDown()
                    }
                }
            }
        }
        return try {
            appContext.registerReceiver(receiver, IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED))
            audioManager.startBluetoothSco()
            latch.await(3_500L, TimeUnit.MILLISECONDS)
            if (connected.get() || audioManager.isBluetoothScoOn) {
                audioManager.isBluetoothScoOn = true
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        } finally {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
        }
    }

    @Suppress("DEPRECATION")
    fun releaseRoute() {
        routeActive = false
        stopActiveRouteGuards()
        try {
            audioManager.isSpeakerphoneOn = false
        } catch (_: Exception) {
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                if (audioManager.isBluetoothScoOn) {
                    audioManager.isBluetoothScoOn = false
                }
                audioManager.stopBluetoothSco()
            }
        } catch (_: Exception) {
        }
        try {
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {
        }
        focusRequest?.let { req ->
            try {
                audioManager.abandonAudioFocusRequest(req)
            } catch (_: Exception) {
            }
        }
        focusRequest = null
        activeHeadset = null
        currentTarget = PlayoutTarget(
            device = null,
            useMediaUsage = false,
            label = resolvePreviewOutputLabel(),
            isBluetoothComm = false,
        )
    }
}
