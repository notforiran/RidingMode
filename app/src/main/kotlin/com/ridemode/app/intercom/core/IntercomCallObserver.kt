package com.ridemode.app.intercom.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/**
 * Observes phone call state (API 31+ TelephonyCallback) strictly for the Intercom module so
 * incoming/active cellular or GSM calls pause Intercom capture & playout cleanly.
 */
class IntercomCallObserver(context: Context) {
    private val appContext = context.applicationContext
    private val telephony = appContext.getSystemService(TelephonyManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()

    private var callback: TelephonyCallback? = null

    fun start(onCallStateChanged: (Int) -> Unit) {
        stop()
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                onCallStateChanged(state)
            }
        }
        callback = cb
        registerInternal(cb)
    }

    @SuppressLint("MissingPermission")
    private fun registerInternal(cb: TelephonyCallback) {
        try {
            telephony?.registerTelephonyCallback(executor, cb)
        } catch (_: Exception) {
            callback = null
        }
    }

    fun stop() {
        callback?.let { cb ->
            try {
                telephony?.unregisterTelephonyCallback(cb)
            } catch (_: Exception) {
            }
        }
        callback = null
    }
}
