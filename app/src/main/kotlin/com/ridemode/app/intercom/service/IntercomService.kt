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
import com.ridemode.app.intercom.group.GroupMode
import com.ridemode.app.intercom.group.GroupRole
import com.ridemode.app.intercom.group.GroupState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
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
        val groupController = app.graph.groupIntercomController

        when (intent?.action) {
            ACTION_TOGGLE_MUTE -> {
                if (groupController.state.value.isSessionActive) groupController.toggleMute()
                else controller.toggleMute()
                return START_NOT_STICKY
            }
            ACTION_END_SESSION -> {
                if (groupController.state.value.isSessionActive) groupController.leaveOrEndGroup()
                if (controller.state.value.isSessionActive) controller.endSession()
                return START_NOT_STICKY
            }
        }

        if (!observerStarted) {
            observerStarted = true
            scope.launch {
                combine(controller.state, groupController.state) { duo, grp -> duo to grp }
                    .collectLatest { (duo, grp) ->
                        val nm = getSystemService(NotificationManager::class.java)
                        when {
                            grp.isSessionActive -> nm.notify(NOTIFICATION_ID, buildGroupNotification(grp))
                            duo.isSessionActive -> nm.notify(NOTIFICATION_ID, buildNotification(duo))
                            foregroundStarted -> shutdownForeground(
                                controller.state.value.isSessionActive || groupController.state.value.isSessionActive,
                            )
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
            val initialNotif = if (groupController.state.value.isSessionActive) {
                buildGroupNotification(groupController.state.value)
            } else {
                buildNotification(controller.state.value)
            }
            startForeground(
                NOTIFICATION_ID,
                initialNotif,
                fgsType,
            )
            acquireWakeLock()
        }
        if (groupController.state.value.isSessionActive) {
            groupController.onServiceForegroundReady()
        } else if (controller.state.value.isSessionActive) {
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

    private fun buildGroupNotification(st: GroupState): Notification {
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
        val gName = st.groupName.ifBlank { "Group" }
        val statusText = when {
            st.pausedForCall -> "$gName · Paused for phone call"
            st.role == GroupRole.HOST -> "Hosting $gName · ${st.members.size}/${st.maxMembers} riders"
            st.mode == GroupMode.CONNECTED -> "In $gName · ${st.members.size}/${st.maxMembers} riders"
            st.mode == GroupMode.RECONNECTING -> "Reconnecting to $gName..."
            else -> "Joining $gName..."
        }
        val muteLabel = if (st.isMuted) "Unmute" else "Mute"
        val endLabel = if (st.role == GroupRole.HOST) "End group" else "Leave group"
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle("Group Intercom")
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, muteLabel, muteIntent).build())
            .addAction(Notification.Action.Builder(null, endLabel, endIntent).build())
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
