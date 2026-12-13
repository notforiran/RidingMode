package com.ridemode.app.intercom.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

data class BatteryTelemetry(
    val phonePercent: Int? = null,
    val headsetPercent: Int? = null,
)

private const val ACTION_BT_BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
private const val EXTRA_BT_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"

@SuppressLint("MissingPermission")
@Composable
fun rememberIntercomBatteryTelemetry(): BatteryTelemetry {
    val context = LocalContext.current
    var telemetry by remember { mutableStateOf(BatteryTelemetry(phonePercent = readPhoneBattery(context))) }

    DisposableEffect(context) {
        val btManager = context.getSystemService(BluetoothManager::class.java)
        val btAdapter: BluetoothAdapter? = btManager?.adapter
        var headsetProxy: BluetoothHeadset? = null

        fun refreshHeadsetFromProxy(proxy: BluetoothHeadset?) {
            val devices = try {
                proxy?.connectedDevices.orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
            val pct = devices.firstNotNullOfOrNull { readBtDeviceBattery(it) }
                ?: readAnyConnectedBondedBattery(btAdapter, context)
            telemetry = telemetry.copy(headsetPercent = pct)
        }

        fun hasBtPerm(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH) ==
                PackageManager.PERMISSION_GRANTED
        }

        val profileListener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                if (profile == BluetoothProfile.HEADSET) {
                    headsetProxy = proxy as? BluetoothHeadset
                    refreshHeadsetFromProxy(headsetProxy)
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                if (profile == BluetoothProfile.HEADSET) {
                    headsetProxy = null
                }
            }
        }

        if (btAdapter != null && hasBtPerm()) {
            try {
                btAdapter.getProfileProxy(context, profileListener, BluetoothProfile.HEADSET)
            } catch (_: Exception) {
            }
            refreshHeadsetFromProxy(null)
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_BATTERY_CHANGED -> {
                        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                        if (level >= 0 && scale > 0) {
                            telemetry = telemetry.copy(phonePercent = ((level * 100f) / scale).toInt().coerceIn(0, 100))
                        }
                    }
                    ACTION_BT_BATTERY_LEVEL_CHANGED -> {
                        val level = intent.getIntExtra(EXTRA_BT_BATTERY_LEVEL, -1)
                        if (level in 0..100) {
                            telemetry = telemetry.copy(headsetPercent = level)
                        } else if (hasBtPerm()) {
                            refreshHeadsetFromProxy(headsetProxy)
                        }
                    }
                    BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                        if (hasBtPerm()) {
                            refreshHeadsetFromProxy(headsetProxy)
                        }
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(ACTION_BT_BATTERY_LEVEL_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)

        onDispose {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            if (btAdapter != null && headsetProxy != null) {
                try {
                    btAdapter.closeProfileProxy(BluetoothProfile.HEADSET, headsetProxy)
                } catch (_: Exception) {
                }
            }
        }
    }

    return telemetry
}

private fun readPhoneBattery(context: Context): Int? {
    val bm = context.getSystemService(BatteryManager::class.java)
    val cap = try {
        bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    } catch (_: Exception) {
        -1
    }
    if (cap in 0..100) return cap
    val sticky = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
    val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
    val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
    return if (level >= 0 && scale > 0) ((level * 100f) / scale).toInt().coerceIn(0, 100) else null
}

@SuppressLint("MissingPermission")
private fun readAnyConnectedBondedBattery(adapter: BluetoothAdapter?, context: Context): Int? {
    if (adapter == null) return null
    val hasPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH) ==
            PackageManager.PERMISSION_GRANTED
    }
    if (!hasPerm) return null
    return try {
        adapter.bondedDevices.orEmpty().firstNotNullOfOrNull { dev ->
            if (isDeviceConnected(dev)) readBtDeviceBattery(dev) else null
        }
    } catch (_: Exception) {
        null
    }
}

private fun isDeviceConnected(device: BluetoothDevice): Boolean = try {
    val method = device.javaClass.getMethod("isConnected")
    (method.invoke(device) as? Boolean) == true
} catch (_: Exception) {
    false
}

private fun readBtDeviceBattery(device: BluetoothDevice): Int? = try {
    val method = device.javaClass.getMethod("getBatteryLevel")
    val level = method.invoke(device) as? Int
    if (level != null && level in 0..100) level else null
} catch (_: Exception) {
    null
}
