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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages Bluetooth SCO/BLE headset communication routing (§8.1).
 * Supports Android 12+ (API 31+) `setCommunicationDevice` and Android 10-11 (API 29-30) `startBluetoothSco`.
 * Strict: requires Bluetooth earbuds; never falls back to phone mic or phone speaker.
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
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        } else {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
        }
    }

    fun findConnectedInputDevice(): AudioDeviceInfo? {
        if (!hasBluetoothConnect()) return null
        return audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
            isBtCommType(it.type)
        }
    }

    fun startWatchingHeadset(onLost: () -> Unit, onReturned: () -> Unit) {
        stopWatchingHeadset()
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (findConnectedHeadset() != null) {
                    pendingLostRunnable?.let { mainHandler.removeCallbacks(it) }
                    pendingLostRunnable = null
                    onReturned()
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (findConnectedHeadset() == null && pendingLostRunnable == null) {
                    val runnable = Runnable {
                        pendingLostRunnable = null
                        if (findConnectedHeadset() == null) {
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
     * Requests voice-communication audio focus, sets MODE_IN_COMMUNICATION, sets Bluetooth
     * communication device (API 31+) or SCO (API 29-30), and waits up to 4 s (one retry) for confirmation.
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

        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            var res = trySetCommunicationDeviceApi31(headset)
            if (!res) {
                val retryDevice = findConnectedHeadset()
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

        if (ok) {
            activeHeadset = headset
            log.event(DiagCode.INTERCOM_ROUTE_READY)
            return true
        }

        releaseRoute()
        log.event(DiagCode.INTERCOM_ROUTE_ERROR, Outcome.ERROR)
        return false
    }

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
    }
}
