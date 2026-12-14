package com.ridemode.app.intercom.permissions

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.ridemode.app.intercom.core.IntercomErrorReason

data class IntercomPermissionItem(
    val permission: String,
    val title: String,
    val reason: String,
    val granted: Boolean,
)

data class IntercomPreconditions(
    val permissions: List<IntercomPermissionItem>,
    val locationEnabled: Boolean,
    val bluetoothEnabled: Boolean,
    val playServicesOk: Boolean,
    val earbudsConnected: Boolean,
) {
    val allPermissionsGranted: Boolean
        get() = permissions.all { it.granted }

    val missingPermissions: List<String>
        get() = permissions.filterNot { it.granted }.map { it.permission }

    fun firstBlockingError(requireEarbuds: Boolean): IntercomErrorReason? = when {
        !allPermissionsGranted -> IntercomErrorReason.PERMISSION_MISSING
        !playServicesOk -> IntercomErrorReason.PLAY_SERVICES_MISSING
        !bluetoothEnabled -> IntercomErrorReason.BLUETOOTH_OFF
        !locationEnabled -> IntercomErrorReason.LOCATION_OFF
        requireEarbuds && !earbudsConnected -> IntercomErrorReason.EARBUDS_NOT_CONNECTED
        else -> null
    }
}

object IntercomPermissions {

    fun check(context: Context): IntercomPreconditions {
        val items = buildList {
            add(item(context, Manifest.permission.RECORD_AUDIO, "Microphone", "Capture your voice for Intercom"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(item(context, Manifest.permission.BLUETOOTH_CONNECT, "Bluetooth Connect", "Use Bluetooth earbuds mic & speaker"))
                add(item(context, Manifest.permission.BLUETOOTH_SCAN, "Bluetooth Scan", "Discover nearby rider phones"))
                add(item(context, Manifest.permission.BLUETOOTH_ADVERTISE, "Bluetooth Advertise", "Let a paired rider discover you"))
            }
            add(item(context, Manifest.permission.ACCESS_FINE_LOCATION, "Fine Location", "Required by Nearby Connections for offline discovery"))
            add(item(context, Manifest.permission.ACCESS_COARSE_LOCATION, "Coarse Location", "Required by Nearby Connections for peer discovery"))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(item(context, Manifest.permission.NEARBY_WIFI_DEVICES, "Nearby Wi-Fi Devices", "Upgrade link to Wi-Fi for 30-100m range"))
                add(item(context, Manifest.permission.POST_NOTIFICATIONS, "Notifications", "Show active Intercom notification with Mute & End"))
            }
        }

        val lm = context.getSystemService(LocationManager::class.java)
        val locationOn = lm?.isLocationEnabled == true

        val bm = context.getSystemService(BluetoothManager::class.java)
        val btOn = bm?.adapter?.isEnabled == true

        val gmsOk = try {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        } catch (_: Exception) {
            false
        }

        val am = context.getSystemService(AudioManager::class.java)
        val earbudsOn = try {
            val outputs = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
            val hasA2dpOrWired = outputs.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am?.availableCommunicationDevices?.any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                } == true || hasA2dpOrWired
            } else {
                hasA2dpOrWired
            }
        } catch (_: Exception) {
            false
        }

        return IntercomPreconditions(
            permissions = items,
            locationEnabled = locationOn,
            bluetoothEnabled = btOn,
            playServicesOk = gmsOk,
            earbudsConnected = earbudsOn,
        )
    }

    private fun item(context: Context, perm: String, title: String, reason: String): IntercomPermissionItem {
        val ok = ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        return IntercomPermissionItem(perm, title, reason, ok)
    }

    fun locationSettingsIntent(): Intent =
        Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun bluetoothSettingsIntent(): Intent =
        Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
