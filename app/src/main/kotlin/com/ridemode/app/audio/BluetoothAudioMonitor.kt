package com.ridemode.app.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
 * Monitors Bluetooth & wired headset presence via [AudioManager.registerAudioDeviceCallback].
 * Stays passively registered so the UI always reflects real-time connections even when Idle/Off.
 */
class BluetoothAudioMonitor(
    context: Context,
    private val diag: DiagSink,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var registered = false
    private var prevBtCommAvailable = false
    private var onPresenceChanged: ((Boolean) -> Unit)? = null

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
        return refresh(notify = false)
    }

    fun stop() {
        onPresenceChanged = null
        clearEarbudMicRouting()
        refresh(notify = false)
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
