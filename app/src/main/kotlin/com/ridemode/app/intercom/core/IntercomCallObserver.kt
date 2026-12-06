package com.ridemode.app.intercom.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/**
 * Observes phone call state strictly for the Intercom module so incoming/active cellular
 * calls pause Intercom capture & playout cleanly.
 * Supports TelephonyCallback (API 31+) and PhoneStateListener (API 29-30 / Android 10-11).
 */
class IntercomCallObserver(context: Context) {
    private val appContext = context.applicationContext
    private val telephony = appContext.getSystemService(TelephonyManager::class.java)
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var callbackApi31: TelephonyCallback? = null
    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null

    fun start(onCallStateChanged: (Int) -> Unit) {
        stop()
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerApi31(onCallStateChanged)
        } else {
            registerLegacy(onCallStateChanged)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    @SuppressLint("MissingPermission")
    private fun registerApi31(onCallStateChanged: (Int) -> Unit) {
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                onCallStateChanged(state)
            }
        }
        callbackApi31 = cb
        try {
            telephony?.registerTelephonyCallback(executor, cb)
        } catch (_: Exception) {
            callbackApi31 = null
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun registerLegacy(onCallStateChanged: (Int) -> Unit) {
        mainHandler.post {
            try {
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        onCallStateChanged(state)
                    }
                }
                legacyListener = listener
                telephony?.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            } catch (_: Exception) {
                legacyListener = null
            }
        }
    }

    @Suppress("DEPRECATION")
    fun stop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            callbackApi31?.let { cb ->
                try {
                    telephony?.unregisterTelephonyCallback(cb)
                } catch (_: Exception) {
                }
            }
            callbackApi31 = null
        } else {
            val prev = legacyListener
            legacyListener = null
            if (prev != null) {
                mainHandler.post {
                    try {
                        telephony?.listen(prev, PhoneStateListener.LISTEN_NONE)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}
