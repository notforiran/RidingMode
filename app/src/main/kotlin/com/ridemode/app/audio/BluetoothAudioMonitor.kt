package com.ridemode.app.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
    val outputLabel: String = "None",
    val inputLabel: String = "Phone mic",
)

/**
 * Monitors Bluetooth earbud presence via [AudioManager.registerAudioDeviceCallback].
 * Never calls startBluetoothSco() unless the user explicitly selects EARBUD_MIC.
 */
class BluetoothAudioMonitor(
    context: Context,
    private val diag: DiagSink,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var registered = false
    private var onPresenceChanged: ((Boolean) -> Unit)? = null

    private val _route = MutableStateFlow(AudioRouteState())
    val route: StateFlow<AudioRouteState> = _route.asStateFlow()

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refresh(notify = true)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refresh(notify = true)
        }
    }

    fun start(onChanged: (Boolean) -> Unit): Boolean {
        onPresenceChanged = onChanged
        if (!registered) {
            audioManager.registerAudioDeviceCallback(callback, mainHandler)
            registered = true
        }
        return refresh(notify = false)
    }

    fun stop() {
        if (registered) {
            try {
                audioManager.unregisterAudioDeviceCallback(callback)
            } catch (_: Exception) {
            }
            registered = false
        }
        onPresenceChanged = null
        clearEarbudMicRouting()
    }

    fun isEarbudsConnected(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { isBluetoothOutput(it.type) }
    }

    /** Uses Bluetooth earbud mic when connected & enabled; otherwise falls back to phone mic. */
    fun applyInputRouting(useEarbudMic: Boolean) {
        if (!useEarbudMic || !isEarbudsConnected()) {
            clearEarbudMicRouting()
            _route.value = _route.value.copy(inputLabel = "Phone mic")
            diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.INPUT_PHONE_MIC))
            return
        }
        val scoOrBle = audioManager.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
        if (scoOrBle != null) {
            try {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager.setCommunicationDevice(scoOrBle)
            } catch (_: Exception) {
            }
            _route.value = _route.value.copy(inputLabel = "Earbud mic (Bluetooth)")
            diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.INPUT_EARBUD_MIC))
        } else {
            clearEarbudMicRouting()
            _route.value = _route.value.copy(inputLabel = "Phone mic (no BT mic device)")
            diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.INPUT_PHONE_MIC))
        }
    }

    fun findBluetoothInputDevice(): AudioDeviceInfo? {
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return inputs.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }

    private fun clearEarbudMicRouting() {
        try {
            audioManager.clearCommunicationDevice()
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {
        }
    }

    private fun refresh(notify: Boolean): Boolean {
        val prev = _route.value.earbudsConnected
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val btOut = outputs.firstOrNull { isBluetoothOutput(it.type) }
        val connected = btOut != null
        val outLabel = when (btOut?.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE Headset"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO"
            else -> "Phone speaker (muted)"
        }
        _route.value = _route.value.copy(earbudsConnected = connected, outputLabel = outLabel)
        if (notify && connected != prev) {
            diag.record(
                DiagEvent(
                    now(),
                    Subsystem.AUDIO,
                    if (connected) DiagCode.BT_CONNECTED else DiagCode.BT_DISCONNECTED,
                ),
            )
            onPresenceChanged?.invoke(connected)
        }
        return connected
    }

    private fun isBluetoothOutput(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
}
