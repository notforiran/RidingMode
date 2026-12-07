package com.ridemode.app.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

sealed interface CallSignal {
    data class Ringing(val incomingNumber: String?) : CallSignal
    data object Offhook : CallSignal
    data object Idle : CallSignal
}

/**
 * Listens for telephony state changes while Ride Mode is active (ADR-003).
 * Registered dynamically inside the foreground service and unregistered on shutdown.
 */
class PhoneStateMonitor(private val context: Context) {
    private var receiver: BroadcastReceiver? = null
    private var lastState: String? = null

    fun start(onSignal: (CallSignal) -> Unit) {
        if (receiver != null) return
        val r = object : BroadcastReceiver() {
            @Suppress("DEPRECATION")
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
                val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
                when (state) {
                    TelephonyManager.EXTRA_STATE_RINGING -> {
                        val num = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
                        // Android often fires two RINGING broadcasts: one without number, one with.
                        if (lastState != state || !num.isNullOrBlank()) {
                            lastState = state
                            onSignal(CallSignal.Ringing(num))
                        }
                    }
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                        if (lastState != state) {
                            lastState = state
                            onSignal(CallSignal.Offhook)
                        }
                    }
                    TelephonyManager.EXTRA_STATE_IDLE -> {
                        if (lastState != null && lastState != state) {
                            lastState = state
                            onSignal(CallSignal.Idle)
                        } else {
                            lastState = state
                        }
                    }
                }
            }
        }
        receiver = r
        ContextCompat.registerReceiver(
            context,
            r,
            IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    fun stop() {
        receiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        receiver = null
        lastState = null
    }
}
