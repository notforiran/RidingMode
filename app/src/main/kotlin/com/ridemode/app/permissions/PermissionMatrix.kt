package com.ridemode.app.permissions

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat

data class PermissionStatus(
    val recordAudio: Boolean,
    val bluetoothConnect: Boolean,
    val postNotifications: Boolean,
    val readContacts: Boolean,
    val callPhone: Boolean,
    val answerPhoneCalls: Boolean,
    val readPhoneState: Boolean,
    val readCallLog: Boolean,
    val notificationListenerEnabled: Boolean,
    val batteryOptimizationIgnored: Boolean,
) {
    /** Essential permissions required before ENGINE START can launch the microphone FGS. */
    val essentialGranted: Boolean
        get() = recordAudio && bluetoothConnect && postNotifications

    val missingEssentialList: List<String>
        get() = buildList {
            if (!recordAudio) add(Manifest.permission.RECORD_AUDIO)
            if (!bluetoothConnect) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (!postNotifications) add(Manifest.permission.POST_NOTIFICATIONS)
        }

    val allRuntimePermissionsToRequest: List<String>
        get() = listOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
        )
}

object PermissionChecker {
    fun check(context: Context, listenerComponent: ComponentName): PermissionStatus {
        fun granted(perm: String): Boolean =
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

        val enabledListeners = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners",
        ) ?: ""
        val listenerEnabled = enabledListeners.split(':').any {
            ComponentName.unflattenFromString(it) == listenerComponent
        }

        val pm = context.getSystemService(PowerManager::class.java)
        val batteryIgnored = pm?.isIgnoringBatteryOptimizations(context.packageName) == true

        return PermissionStatus(
            recordAudio = granted(Manifest.permission.RECORD_AUDIO),
            bluetoothConnect = granted(Manifest.permission.BLUETOOTH_CONNECT),
            postNotifications = granted(Manifest.permission.POST_NOTIFICATIONS),
            readContacts = granted(Manifest.permission.READ_CONTACTS),
            callPhone = granted(Manifest.permission.CALL_PHONE),
            answerPhoneCalls = granted(Manifest.permission.ANSWER_PHONE_CALLS),
            readPhoneState = granted(Manifest.permission.READ_PHONE_STATE),
            readCallLog = granted(Manifest.permission.READ_CALL_LOG),
            notificationListenerEnabled = listenerEnabled,
            batteryOptimizationIgnored = batteryIgnored,
        )
    }

    fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun notificationListenerSettingsIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun batteryOptimizationSettingsIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}
