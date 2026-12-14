package com.ridemode.app.intercom.ui

import com.ridemode.app.intercom.core.IntercomController
import com.ridemode.app.intercom.core.IntercomState
import com.ridemode.app.intercom.core.VisibleRider
import com.ridemode.app.settings.IntercomAudioOutput
import kotlinx.coroutines.flow.StateFlow

/** Thin state-only UI holder delegating all actions to [IntercomController]. */
class IntercomViewModel(private val controller: IntercomController) {
    val state: StateFlow<IntercomState> = controller.state

    fun setDisplayName(name: String) = controller.setDisplayName(name)
    fun clearAuthFeedback() = controller.clearAuthFeedback()
    fun startStandby() = controller.startStandby()
    fun refreshStandby() = controller.refreshStandby()
    fun stopStandby() = controller.stopStandby()
    fun startVisible(password: String) = controller.startVisible(password)
    fun stopVisible() = controller.stopVisible()
    fun startFinding() = controller.startFinding()
    fun stopFinding() = controller.stopFinding()
    fun connectToRider(rider: VisibleRider) = controller.connectToPairedRider(rider)
    fun pairWithRider(endpointId: String, password: String) = controller.pairWithRider(endpointId, password)
    fun forgetRider(peerIdHex: String) = controller.forgetRider(peerIdHex)
    fun startSession() = controller.startSession()
    fun toggleMute() = controller.toggleMute()
    fun setAudioOutput(output: IntercomAudioOutput) = controller.setAudioOutput(output)
    fun endSession() = controller.endSession()
    fun toggleLoopbackDebug() = controller.toggleLoopbackDebug()
    fun clearError() = controller.clearError()
}
