package com.ridemode.app.intercom.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.intercom.diag.IntercomLog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Manages Bluetooth SCO/BLE headset communication routing (§8.1).
 * Strict: requires Bluetooth earbuds; never falls back to phone mic or phone speaker.
 */
class AudioRouteManager(
    private val context: Context,
    private val log: IntercomLog,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listenerExecutor = Executors.newSingleThreadExecutor()

    private var focusRequest: AudioFocusRequest? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var activeHeadset: AudioDeviceInfo? = null

    fun hasBluetoothConnect(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    fun findConnectedHeadset(): AudioDeviceInfo? {
        if (!hasBluetoothConnect()) return null
        return audioManager.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }

    fun startWatchingHeadset(onLost: () -> Unit, onReturned: () -> Unit) {
        stopWatchingHeadset()
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (findConnectedHeadset() != null) onReturned()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (findConnectedHeadset() == null) onLost()
            }
        }
        deviceCallback = cb
        audioManager.registerAudioDeviceCallback(cb, mainHandler)
    }

    fun stopWatchingHeadset() {
        deviceCallback?.let {
            try {
                audioManager.unregisterAudioDeviceCallback(it)
            } catch (_: Exception) {
            }
        }
        deviceCallback = null
    }

    /**
     * Requests voice-communication audio focus, sets MODE_IN_COMMUNICATION, sets Bluetooth
     * communication device, and waits up to 4 s (one retry) for confirmation.
     */
    fun acquireRoute(): Boolean {
        val headset = findConnectedHeadset() ?: run {
            log.event(DiagCode.INTERCOM_ROUTE_ERROR, Outcome.REJECTED)
            return false
        }

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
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

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

        var ok = trySetCommunicationDevice(headset)
        if (!ok) {
            val retryDevice = findConnectedHeadset()
            if (retryDevice != null) ok = trySetCommunicationDevice(retryDevice)
        }
        if (ok) {
            activeHeadset = headset
            log.event(DiagCode.INTERCOM_ROUTE_READY)
            return true
        }

        releaseRoute()
        log.event(DiagCode.INTERCOM_ROUTE_ERROR, Outcome.ERROR)
        return false
    }

    private fun trySetCommunicationDevice(device: AudioDeviceInfo): Boolean {
        if (audioManager.communicationDevice?.id == device.id) return true
        val latch = CountDownLatch(1)
        val listener = AudioManager.OnCommunicationDeviceChangedListener { dev ->
            if (dev != null && dev.id == device.id) {
                latch.countDown()
            }
        }
        return try {
            audioManager.addOnCommunicationDeviceChangedListener(listenerExecutor, listener)
            val requested = audioManager.setCommunicationDevice(device)
            if (!requested) return false
            if (audioManager.communicationDevice?.id == device.id) return true
            latch.await(4_000L, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            false
        } finally {
            try {
                audioManager.removeOnCommunicationDeviceChangedListener(listener)
            } catch (_: Exception) {
            }
        }
    }

    fun releaseRoute() {
        try {
            audioManager.clearCommunicationDevice()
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
    }
}
