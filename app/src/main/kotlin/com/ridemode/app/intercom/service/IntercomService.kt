package com.ridemode.app.intercom.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.ridemode.app.MainActivity
import com.ridemode.app.RideApp
import com.ridemode.app.intercom.core.IntercomMode
import com.ridemode.app.intercom.core.IntercomState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground service owning the active Rider Intercom session, WakeLock, and notification controls.
 */
class IntercomService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerStarted = false
    private var foregroundStarted = false
    private var latestStartId = -1
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val app = application as? RideApp ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        val controller = app.graph.intercomController

        when (intent?.action) {
            ACTION_TOGGLE_MUTE -> {
                controller.toggleMute()
                return START_NOT_STICKY
            }
            ACTION_END_SESSION -> {
                controller.endSession()
                return START_NOT_STICKY
            }
        }

        if (!observerStarted) {
            observerStarted = true
            scope.launch {
                controller.state.collectLatest { st ->
                    val nm = getSystemService(NotificationManager::class.java)
                    if (st.isSessionActive) {
                        nm.notify(NOTIFICATION_ID, buildNotification(st))
                    } else if (foregroundStarted) {
                        shutdownForeground(controller.state.value.isSessionActive)
                    }
                }
            }
        }

        if (!foregroundStarted) {
            foregroundStarted = true
            ensureChannel()
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            startForeground(
                NOTIFICATION_ID,
                buildNotification(controller.state.value),
                fgsType,
            )
            acquireWakeLock()
            controller.onServiceForegroundReady()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun shutdownForeground(sessionActiveNow: Boolean) {
        if (sessionActiveNow) return
        foregroundStarted = false
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (latestStartId >= 0) {
            stopSelf(latestStartId)
        } else {
            stopSelf()
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RideMode:IntercomWake").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Rider Intercom",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Active Rider Intercom voice link"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(st: IntercomState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).apply {
                putExtra(EXTRA_OPEN_INTERCOM, true)
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val muteIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, IntercomService::class.java).setAction(ACTION_TOGGLE_MUTE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val endIntent = PendingIntent.getService(
            this,
            12,
            Intent(this, IntercomService::class.java).setAction(ACTION_END_SESSION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val peer = st.activePeerName ?: "peer"
        val statusText = when {
            st.pausedForCall -> "You: ${st.displayName} · Paused for phone call"
            st.mode == IntercomMode.CONNECTED -> "You: ${st.displayName} · Connected to $peer (${st.linkQuality.label})"
            st.mode == IntercomMode.SEARCHING -> "You: ${st.displayName} · Searching for $peer..."
            else -> "You: ${st.displayName} · Starting Intercom..."
        }
        val muteLabel = if (st.isMuted) "Unmute" else "Mute"

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle("Rider Intercom")
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, muteLabel, muteIntent).build())
            .addAction(Notification.Action.Builder(null, "End session", endIntent).build())
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "ride_intercom_session"
        private const val NOTIFICATION_ID = 1002
        const val ACTION_TOGGLE_MUTE = "com.ridemode.app.intercom.ACTION_TOGGLE_MUTE"
        const val ACTION_END_SESSION = "com.ridemode.app.intercom.ACTION_END_SESSION"
        const val EXTRA_OPEN_INTERCOM = "open_intercom"

        fun startIntent(context: Context): Intent =
            Intent(context, IntercomService::class.java)
    }
}
