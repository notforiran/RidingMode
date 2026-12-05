package com.ridemode.app.notifications

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.ridemode.app.RideApp
import com.ridemode.app.core.TextFormatters
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The ONLY exported service in the manifest (ADR-007).
 * Provides notification reading for user-selected apps and unlocks MediaSessionManager.getActiveSessions.
 */
class RideNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        _connected.value = true
        (application as? RideApp)?.graph?.diag?.record(
            DiagEvent(System.currentTimeMillis(), Subsystem.NOTIFICATIONS, DiagCode.NOTIF_LISTENER_CONNECTED),
        )
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _connected.value = false
        (application as? RideApp)?.graph?.diag?.record(
            DiagEvent(System.currentTimeMillis(), Subsystem.NOTIFICATIONS, DiagCode.NOTIF_LISTENER_DISCONNECTED, Outcome.REJECTED),
        )
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val app = application as? RideApp ?: return
        app.graph.notificationBridge.onNotificationPosted(sbn)
    }

    companion object {
        private val _connected = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = _connected.asStateFlow()
    }
}

class NotificationBridge(
    private val ownPackage: String,
    private val appLabelResolver: (String) -> String,
    private val onSpeakOrHold: (String) -> Unit,
    private val selectedAppsProvider: () -> Set<String>,
    private val isRideActiveProvider: () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val filter = NotificationFilter(ownPackage)

    fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!isRideActiveProvider()) return
        val notif = sbn.notification ?: return
        val extras = notif.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = (extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras?.getCharSequence(Notification.EXTRA_TEXT))?.toString()

        val meta = IncomingNotifMeta(
            key = sbn.key,
            packageName = sbn.packageName,
            isOngoing = (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0 || sbn.isOngoing,
            isGroupSummary = (notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            textHash = "${title.orEmpty()}|${text.orEmpty()}".hashCode(),
            postedAtMs = sbn.postTime,
        )
        if (!filter.shouldAccept(meta, selectedAppsProvider(), now())) return

        val appLabel = appLabelResolver(sbn.packageName)
        val formatted = TextFormatters.formatNotification(appLabel, title, text)
        onSpeakOrHold(formatted)
    }

    fun reset() {
        filter.clear()
    }
}
