package com.ridemode.app.service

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
import com.ridemode.app.MainActivity
import com.ridemode.app.RideApp
import com.ridemode.app.state.RideEvent
import com.ridemode.app.state.RideState
import com.ridemode.app.state.StopReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class RideForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerStarted = false
    private var sessionStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? RideApp ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        val graph = app.graph

        if (intent?.action == ACTION_RIDE_OFF) {
            graph.controller.dispatch(RideEvent.StopRequested(StopReason.NOTIFICATION))
            return START_NOT_STICKY
        }

        if (!observerStarted) {
            observerStarted = true
            scope.launch {
                graph.controller.state.collectLatest { state ->
                    val nm = getSystemService(NotificationManager::class.java)
                    when (state) {
                        RideState.Off, is RideState.Fault -> {
                            sessionStarted = false
                            graph.runMarker.clear()
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                        else -> {
                            nm.notify(NOTIFICATION_ID, buildNotification(state))
                        }
                    }
                }
            }
        }

        if (!sessionStarted) {
            sessionStarted = true
            ensureChannel()
            val notif = buildNotification(graph.controller.state.value)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
            graph.runMarker.markRunning()
            graph.coordinator.startSession()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val app = application as? RideApp
        app?.graph?.runMarker?.clear()
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Ride Mode Status",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shows when Ride Mode voice assistant is active"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(state: RideState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val offIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RideForegroundService::class.java).setAction(ACTION_RIDE_OFF),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val statusText = when (state) {
            RideState.Starting -> "Starting..."
            RideState.Listening -> "Listening for \"Ride\""
            is RideState.ResponseWindow -> "Waiting for response..."
            is RideState.InCall -> "In call (TTS muted)"
            RideState.WaitingForEarbuds -> "Waiting for earbuds (muted)"
            is RideState.Stopping -> "Stopping..."
            RideState.Off -> "Off"
            is RideState.Fault -> "Fault: ${state.reason}"
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Ride Mode")
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(null, "Ride Off", offIntent).build(),
            )
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "ride_mode_status"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_RIDE_OFF = "com.ridemode.app.ACTION_RIDE_OFF"

        fun startIntent(context: Context): Intent =
            Intent(context, RideForegroundService::class.java)
    }
}
