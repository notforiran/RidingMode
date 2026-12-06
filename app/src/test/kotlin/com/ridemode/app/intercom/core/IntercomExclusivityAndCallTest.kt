package com.ridemode.app.intercom.core

import com.ridemode.app.diagnostics.DiagBuffer
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.intercom.diag.IntercomLog
import com.ridemode.app.intercom.permissions.IntercomPermissionItem
import com.ridemode.app.intercom.permissions.IntercomPreconditions
import com.ridemode.app.intercom.security.IntercomPairRepository
import com.ridemode.app.intercom.security.PairingCrypto
import com.ridemode.app.intercom.security.StoredPairedRider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IntercomExclusivityAndCallTest {
    @Test
    fun startingIntercomStopsAssistantAndRestoresWhenEndedVisibleOrOnResume() {
        val repo = InMemoryRepo()
        val bridge = FakeBridge(assistantRunning = true, visible = false, musicPlaying = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val diag = DiagBuffer()
        val ctrl = IntercomController(
            log = IntercomLog(diag),
            scope = scope,
            preconditionsProvider = { okPreconditions() },
            startForegroundService = {},
            pairStore = repo,
            systemBridge = bridge,
            nowMonoMs = { System.nanoTime() / 1_000_000L },
        )
        try {
            ctrl.startSession()
            assertFalse("Assistant must stop when Intercom starts", bridge.assistantRunning)
            ctrl.onServiceForegroundReady()

            val deadline = System.currentTimeMillis() + 1_000L
            while (System.currentTimeMillis() < deadline && !bridge.callObserverActive) {
                Thread.sleep(20L)
            }
            assertTrue(bridge.callObserverActive)

            // End while activity is NOT visible -> should defer restore until visible
            ctrl.endSession()
            assertFalse(bridge.callObserverActive)
            assertFalse("Must not bypass Android 15 background FGS limit", bridge.assistantRunning)

            bridge.visible = true
            ctrl.onActivityVisibilityChanged(true)
            assertTrue("Assistant restores once app returns to foreground", bridge.assistantRunning)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun phoneCallPausesIntercomWithoutDisconnectToneAndResumesOnIdle() {
        val repo = InMemoryRepo()
        val bridge = FakeBridge(assistantRunning = false, visible = true, musicPlaying = false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val diag = DiagBuffer()
        val ctrl = IntercomController(
            log = IntercomLog(diag),
            scope = scope,
            preconditionsProvider = { okPreconditions() },
            startForegroundService = {},
            pairStore = repo,
            systemBridge = bridge,
            nowMonoMs = { System.nanoTime() / 1_000_000L },
        )
        try {
            ctrl.startSession()
            ctrl.onServiceForegroundReady()

            ctrl.onPhoneCallStateChanged(2) // OFFHOOK
            assertTrue(ctrl.state.value.pausedForCall)
            assertTrue(diag.snapshot().any { it.code == DiagCode.INTERCOM_CALL_PAUSED })
            assertFalse(
                "Call interrupt must NOT play disconnect tone",
                diag.snapshot().any { it.code == DiagCode.INTERCOM_TONE_DISCONNECT },
            )

            ctrl.onPhoneCallStateChanged(0) // IDLE
            assertFalse(ctrl.state.value.pausedForCall)
            assertTrue(diag.snapshot().any { it.code == DiagCode.INTERCOM_CALL_RESUMED })
        } finally {
            ctrl.endSession()
            scope.cancel()
        }
    }

    private fun okPreconditions() = IntercomPreconditions(
        permissions = listOf(IntercomPermissionItem("mic", "Mic", "", true)),
        locationEnabled = true,
        bluetoothEnabled = true,
        playServicesOk = true,
        earbudsConnected = true,
    )

    private class FakeBridge(
        var assistantRunning: Boolean,
        var visible: Boolean,
        var musicPlaying: Boolean,
    ) : IntercomSystemBridge {
        var callObserverActive = false
        var resumeMusicCount = 0

        override fun isAssistantActive(): Boolean = assistantRunning
        override fun stopAssistant() { assistantRunning = false }
        override fun restoreAssistant() { assistantRunning = true }
        override fun isActivityVisible(): Boolean = visible
        override fun isMusicPlaying(): Boolean = musicPlaying
        override fun resumeMusicIfNeeded() { resumeMusicCount++ }
        override fun startCallObserver(onCallStateChanged: (Int) -> Unit) { callObserverActive = true }
        override fun stopCallObserver() { callObserverActive = false }
    }

    private class InMemoryRepo : IntercomPairRepository {
        private val id = "00000000000000000000000000000001"
        private val peer = StoredPairedRider(
            peerIdHex = "00000000000000000000000000000002",
            peerName = "Partner",
            pairKey = PairingCrypto.randomBytes(32),
            pairedAtMs = 1_000L,
        )
        override fun deviceIdHex(): String = id
        override fun deviceIdBytes(): ByteArray = PairingCrypto.hexToBytes(id)
        override fun displayName(): String = "Rider"
        override fun setDisplayName(name: String) = Unit
        override fun listRiders(): List<PairedRider> = listOf(peer.toPublic())
        override fun allStoredRiders(): List<StoredPairedRider> = listOf(peer.copy(pairKey = peer.pairKey.copyOf()))
        override fun getRider(peerIdHex: String): StoredPairedRider? = peer.copy(pairKey = peer.pairKey.copyOf())
        override fun saveRider(peerIdHex: String, peerName: String, pairKey: ByteArray, pairedAtMs: Long) = Unit
        override fun updatePeerName(peerIdHex: String, peerName: String) = Unit
        override fun forgetRider(peerIdHex: String) = Unit
    }
}
