package com.ridemode.app.intercom.core

import com.ridemode.app.diagnostics.DiagBuffer
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.intercom.diag.IntercomLog
import com.ridemode.app.intercom.net.ControlMessage
import com.ridemode.app.intercom.net.ControlProtocol
import com.ridemode.app.intercom.net.IntercomTransport
import com.ridemode.app.intercom.net.TransportListener
import com.ridemode.app.intercom.permissions.IntercomPermissionItem
import com.ridemode.app.intercom.permissions.IntercomPreconditions
import com.ridemode.app.intercom.security.IntercomPairRepository
import com.ridemode.app.intercom.security.PairingCrypto
import com.ridemode.app.intercom.security.StoredPairedRider
import com.ridemode.app.settings.IntercomAudioOutput
import java.io.InputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectPolicyTest {
    @Test
    fun backoffMatchesSpec1s2s3s5sForever() {
        assertEquals(1_000L, IntercomController.backoffMillisForAttempt(0))
        assertEquals(2_000L, IntercomController.backoffMillisForAttempt(1))
        assertEquals(3_000L, IntercomController.backoffMillisForAttempt(2))
        assertEquals(5_000L, IntercomController.backoffMillisForAttempt(3))
        assertEquals(5_000L, IntercomController.backoffMillisForAttempt(4))
        assertEquals(5_000L, IntercomController.backoffMillisForAttempt(25))
    }

    @Test
    fun reconnectAttemptLoggingIsCompactWithoutSpam() {
        assertTrue(IntercomController.shouldLogReconnectAttempt(1))
        assertTrue(IntercomController.shouldLogReconnectAttempt(2))
        assertTrue(IntercomController.shouldLogReconnectAttempt(3))
        assertFalse(IntercomController.shouldLogReconnectAttempt(4))
        assertTrue(IntercomController.shouldLogReconnectAttempt(5))
        assertTrue(IntercomController.shouldLogReconnectAttempt(6))
        assertFalse(IntercomController.shouldLogReconnectAttempt(7))
        assertFalse(IntercomController.shouldLogReconnectAttempt(11))
        assertTrue(IntercomController.shouldLogReconnectAttempt(12))
        assertTrue(IntercomController.shouldLogReconnectAttempt(18))
    }

    @Test
    fun compactTelemetryThrottlesNormalPingsAndDuplicateBandwidthEvents() {
        val idInit = "00000000000000000000000000000001"
        val idResp = "00000000000000000000000000000002"
        val repoInit = FakePairRepo(idInit, "Alice")
        val repoResp = FakePairRepo(idResp, "Bob")
        val pairKey = PairingCrypto.randomBytes(32)
        repoInit.saveRider(idResp, "Bob", pairKey, 1_000L)
        repoResp.saveRider(idInit, "Alice", pairKey, 1_000L)

        var monoMs = 100_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val diag = DiagBuffer(100)
        val initTransport = FakeTransport()
        val respTransport = FakeTransport()
        val initCtrl = IntercomController(
            log = IntercomLog(diag),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoInit,
            transport = initTransport,
            nowMonoMs = { monoMs },
        )
        val respCtrl = IntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoResp,
            transport = respTransport,
            nowMonoMs = { monoMs },
        )
        initTransport.onSendBytes = { _, bytes -> respCtrl.onBytesReceived("ep-a", bytes) }
        respTransport.onSendBytes = { _, bytes -> initCtrl.onBytesReceived("ep-b", bytes) }

        try {
            initCtrl.startSession()
            respCtrl.startSession()
            initCtrl.onServiceForegroundReady()
            respCtrl.onServiceForegroundReady()
            val advDeadline = System.currentTimeMillis() + 1_500L
            while (System.currentTimeMillis() < advDeadline && respTransport.lastAdvInfo == null) {
                Thread.sleep(20L)
            }
            val respAdv = respTransport.lastAdvInfo!!
            initCtrl.onEndpointFound("ep-b", respAdv)
            val authBind = byteArrayOf(1, 2, 3, 4)
            initCtrl.onConnectionInitiated("ep-b", authBind, false, respAdv)
            respCtrl.onConnectionInitiated("ep-a", authBind, true, initTransport.lastRequestInfo!!)
            respCtrl.onConnectionResult("ep-a", true)
            initCtrl.onConnectionResult("ep-b", true)

            val deadline = System.currentTimeMillis() + 2_500L
            while (System.currentTimeMillis() < deadline && initCtrl.state.value.mode != IntercomMode.CONNECTED) {
                Thread.sleep(30L)
            }
            assertEquals(IntercomMode.CONNECTED, initCtrl.state.value.mode)

            // 5 normal pings (~40ms) inside 10s must collapse to 1 sampled log line.
            repeat(5) { idx ->
                monoMs = 100_000L + idx * 2_000L
                initCtrl.onBytesReceived("ep-b", ControlProtocol.encode(ControlMessage.Pong(idx, monoMs - 40L)))
            }
            assertEquals(1, diag.snapshot().count { it.code == DiagCode.INTERCOM_PING_RTT })

            // An abnormal ping (>= 250ms) logs immediately even inside the 60s window.
            monoMs += 2_000L
            initCtrl.onBytesReceived("ep-b", ControlProtocol.encode(ControlMessage.Pong(99, monoMs - 400L)))
            assertEquals(2, diag.snapshot().count { it.code == DiagCode.INTERCOM_PING_RTT })

            // Duplicate BW quality changes must not spam diagnostics.
            initCtrl.onBandwidthChanged("ep-b", LinkQuality.HIGH)
            initCtrl.onBandwidthChanged("ep-b", LinkQuality.HIGH)
            initCtrl.onBandwidthChanged("ep-b", LinkQuality.LOW)
            assertEquals(2, diag.snapshot().count { it.code == DiagCode.INTERCOM_BW_CHANGED })
        } finally {
            initCtrl.endSession()
            respCtrl.endSession()
            scope.cancel()
        }
    }

    @Test
    fun authHandshakeTimeoutLogsReasonAndKeepsReconnectingEndlessly() {
        val idInit = "00000000000000000000000000000001"
        val idResp = "00000000000000000000000000000002"
        val repoInit = FakePairRepo(idInit, "Alice")
        val pairKey = PairingCrypto.randomBytes(32)
        repoInit.saveRider(idResp, "Bob", pairKey, 1_000L)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val diag = DiagBuffer(100)
        val fakeTransport = FakeTransport()
        val ctrl = IntercomController(
            log = IntercomLog(diag),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoInit,
            transport = fakeTransport,
            connectNegotiationTimeoutMs = 400L,
            authHandshakeTimeoutMs = 150L,
        )
        try {
            ctrl.startSession()
            ctrl.onServiceForegroundReady()
            val peerAdv = PairingCrypto.encodeReconnectEndpointInfo(pairKey)
            ctrl.onEndpointFound("ep-b", peerAdv)
            ctrl.onConnectionInitiated("ep-b", byteArrayOf(9, 8, 7), false, peerAdv)
            // Transport connects, but peer never sends HelloChallenge -> auth watchdog fires.
            ctrl.onConnectionResult("ep-b", true)

            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline &&
                diag.snapshot().none { it.code == DiagCode.INTERCOM_AUTH_TIMEOUT }
            ) {
                Thread.sleep(25L)
            }
            assertTrue(diag.snapshot().any { it.code == DiagCode.INTERCOM_AUTH_TIMEOUT && it.outcome == Outcome.REJECTED })
            assertEquals("Must stay in SEARCHING forever until manual disconnect", IntercomMode.SEARCHING, ctrl.state.value.mode)
        } finally {
            ctrl.endSession()
            scope.cancel()
        }
    }

    @Test
    fun responderFallbackDialAfterWaitAndDropReasonLogging() {
        val idInit = "00000000000000000000000000000001"
        val idResp = "ffffffffffffffffffffffffffffffff"
        val repoInit = FakePairRepo(idInit, "Alice")
        val repoResp = FakePairRepo(idResp, "Bob")
        val pairKey = PairingCrypto.randomBytes(32)
        repoInit.saveRider(idResp, "Bob", pairKey, 1_000L)
        repoResp.saveRider(idInit, "Alice", pairKey, 1_000L)

        var monoMs = 10_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val respDiag = DiagBuffer(100)
        val initTransport = FakeTransport()
        val respTransport = FakeTransport()
        val initCtrl = IntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoInit,
            transport = initTransport,
            nowMonoMs = { monoMs },
        )
        val respCtrl = IntercomController(
            log = IntercomLog(respDiag),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoResp,
            transport = respTransport,
            nowMonoMs = { monoMs },
        )
        initTransport.onSendBytes = { _, bytes -> respCtrl.onBytesReceived("ep-a", bytes) }
        respTransport.onSendBytes = { _, bytes -> initCtrl.onBytesReceived("ep-b", bytes) }

        try {
            initCtrl.startSession()
            respCtrl.startSession()
            initCtrl.onServiceForegroundReady()
            respCtrl.onServiceForegroundReady()
            val advDeadline = System.currentTimeMillis() + 1_500L
            while (System.currentTimeMillis() < advDeadline && respTransport.lastAdvInfo == null) {
                Thread.sleep(20L)
            }
            val respAdv = respTransport.lastAdvInfo!!
            initCtrl.onEndpointFound("ep-b", respAdv)
            val authBind = byteArrayOf(7, 8, 9, 10)
            initCtrl.onConnectionInitiated("ep-b", authBind, false, respAdv)
            respCtrl.onConnectionInitiated("ep-a", authBind, true, initTransport.lastRequestInfo!!)
            respCtrl.onConnectionResult("ep-a", true)
            initCtrl.onConnectionResult("ep-b", true)

            val deadline = System.currentTimeMillis() + 2_500L
            while (System.currentTimeMillis() < deadline && respCtrl.state.value.mode != IntercomMode.CONNECTED) {
                Thread.sleep(30L)
            }
            assertEquals(IntercomMode.CONNECTED, respCtrl.state.value.mode)

            // Drop link -> must record explicit DROP_REASON_DISCONNECTED (3).
            respCtrl.onDisconnected("ep-a")
            assertEquals(IntercomMode.SEARCHING, respCtrl.state.value.mode)
            assertTrue(
                respDiag.snapshot().any {
                    it.code == DiagCode.INTERCOM_DROP_REASON && it.latencyMs == IntercomController.DROP_REASON_DISCONNECTED
                },
            )

            // Before 20s wait, responder skips dialing. After 20s, responder dials as symmetric fallback!
            val initToken = PairingCrypto.encodeReconnectEndpointInfo(pairKey)
            monoMs += 5_000L
            respCtrl.onEndpointFound("ep-a-2", initToken)
            assertFalse(respTransport.requestedEndpoints.contains("ep-a-2"))

            monoMs += IntercomController.RESPONDER_FALLBACK_DIAL_MS
            respCtrl.onEndpointFound("ep-a-3", initToken)
            assertTrue(respTransport.requestedEndpoints.contains("ep-a-3"))
        } finally {
            initCtrl.endSession()
            respCtrl.endSession()
            scope.cancel()
        }
    }

    @Test
    fun slowNegotiationExceeding5sIsNotPrematurelyKilled() {
        val idInit = "00000000000000000000000000000001"
        val idResp = "00000000000000000000000000000002"
        val repoInit = FakePairRepo(idInit, "Alice")
        val pairKey = PairingCrypto.randomBytes(32)
        repoInit.saveRider(idResp, "Bob", pairKey, 1_000L)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val diag = DiagBuffer(100)
        val fakeTransport = FakeTransport()
        val ctrl = IntercomController(
            log = IntercomLog(diag),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoInit,
            transport = fakeTransport,
        )
        try {
            assertTrue("Negotiation watchdog must allow >= 15s for BT->Wi-Fi recovery",
                IntercomController.CONNECT_NEGOTIATION_TIMEOUT_MS >= 15_000L)
            assertTrue("Auth watchdog must allow >= 6s once transport is up",
                IntercomController.AUTH_HANDSHAKE_TIMEOUT_MS >= 6_000L)

            ctrl.startSession()
            ctrl.onServiceForegroundReady()
            ctrl.onDiscoveryResult(false, 8007)
            assertTrue(diag.snapshot().any { it.code == DiagCode.INTERCOM_DISC_FAIL && it.latencyMs == 8007L })
        } finally {
            ctrl.endSession()
            scope.cancel()
        }
    }

    @Test
    fun unknownReconnectTokenIsRejectedBeforeHandshake() {
        val repoInit = FakePairRepo("00000000000000000000000000000001", "Alice")
        val repoResp = FakePairRepo("ffffffffffffffffffffffffffffffff", "Bob")
        val pairKey = PairingCrypto.randomBytes(32)
        val strangerKey = PairingCrypto.randomBytes(32)
        repoResp.saveRider(repoInit.deviceIdHex(), "Alice", pairKey, 1_000L)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val diag = DiagBuffer()
        val fakeTransport = FakeTransport()
        val controller = IntercomController(
            log = IntercomLog(diag),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoResp,
            transport = fakeTransport,
            nowMonoMs = { System.nanoTime() / 1_000_000L },
        )
        try {
            controller.startSession()
            controller.onServiceForegroundReady()

            val strangerInfo = PairingCrypto.encodeReconnectEndpointInfo(strangerKey)
            controller.onConnectionInitiated(
                endpointId = "ep-stranger",
                authBind = byteArrayOf(1, 2, 3),
                isIncomingConnection = true,
                endpointInfo = strangerInfo,
            )
            assertTrue("Unknown token must be rejected", fakeTransport.rejectedEndpoints.contains("ep-stranger"))
            assertFalse(fakeTransport.acceptedEndpoints.contains("ep-stranger"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun twoControllersReconnectAndReachConnectedOnTwoHeartbeats() {
        val idInit = "00000000000000000000000000000001"
        val idResp = "00000000000000000000000000000002"
        val repoInit = FakePairRepo(idInit, "Alice")
        val repoResp = FakePairRepo(idResp, "Bob")
        val pairKey = PairingCrypto.randomBytes(32)
        repoInit.saveRider(idResp, "Bob", pairKey, 1_000L)
        repoResp.saveRider(idInit, "Alice", pairKey, 1_000L)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val initTransport = FakeTransport()
        val respTransport = FakeTransport()
        val initCtrl = IntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoInit,
            transport = initTransport,
            nowMonoMs = { System.nanoTime() / 1_000_000L },
        )
        val respDiag = DiagBuffer()
        val respCtrl = IntercomController(
            log = IntercomLog(respDiag),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoResp,
            transport = respTransport,
            nowMonoMs = { System.nanoTime() / 1_000_000L },
        )
        // Cross-wire control bytes between both controllers
        initTransport.onSendBytes = { _, bytes -> respCtrl.onBytesReceived("ep-a", bytes) }
        respTransport.onSendBytes = { _, bytes -> initCtrl.onBytesReceived("ep-b", bytes) }

        try {
            initCtrl.startSession()
            respCtrl.startSession()
            initCtrl.onServiceForegroundReady()
            respCtrl.onServiceForegroundReady()

            val searchDeadline = System.currentTimeMillis() + 1_500L
            while (System.currentTimeMillis() < searchDeadline &&
                (!initTransport.discovering || !respTransport.advertising || respTransport.lastAdvInfo == null)
            ) {
                Thread.sleep(20L)
            }
            assertTrue(initTransport.discovering)
            assertTrue(respTransport.advertising)

            val respAdv = respTransport.lastAdvInfo!!
            initCtrl.onEndpointFound("ep-b", respAdv)
            assertTrue(initTransport.requestedEndpoints.contains("ep-b"))

            val authBind = byteArrayOf(7, 8, 9, 10)
            initCtrl.onConnectionInitiated("ep-b", authBind, false, respAdv)
            respCtrl.onConnectionInitiated("ep-a", authBind, true, initTransport.lastRequestInfo!!)
            assertTrue(initTransport.acceptedEndpoints.contains("ep-b"))
            assertTrue(respTransport.acceptedEndpoints.contains("ep-a"))

            // Trigger connection completion: Responder sends HelloChallenge -> ProofJ -> ProofH -> HB
            respCtrl.onConnectionResult("ep-a", true)
            initCtrl.onConnectionResult("ep-b", true)

            // Wait briefly for supervision coroutine first 2 HBs (~600ms max)
            val deadline = System.currentTimeMillis() + 2_500L
            while (System.currentTimeMillis() < deadline &&
                (initCtrl.state.value.mode != IntercomMode.CONNECTED ||
                    respCtrl.state.value.mode != IntercomMode.CONNECTED)
            ) {
                Thread.sleep(50L)
            }
            assertEquals(IntercomMode.CONNECTED, initCtrl.state.value.mode)
            assertEquals(IntercomMode.CONNECTED, respCtrl.state.value.mode)
            assertTrue(respDiag.snapshot().any { it.code == DiagCode.INTERCOM_LINK_UP && it.outcome == Outcome.OK })
        } finally {
            initCtrl.endSession()
            respCtrl.endSession()
            scope.cancel()
        }
    }

    @Test
    fun standbyListsNearbyPairedRiderAndConnectsDirectlyWithoutPasswordOrAutoConnect() {
        val idInit = "fffffffffffffffffffffffffffffffa" // Larger ID can still initiate via manual Connect button
        val idResp = "00000000000000000000000000000001"
        val idOldFirst = "00000000000000000000000000000099"
        val repoInit = FakePairRepo(idInit, "Amin")
        val repoResp = FakePairRepo(idResp, "Reza")
        val oldKey = PairingCrypto.randomBytes(32)
        val pairKey = PairingCrypto.randomBytes(32)
        // Put another rider first to verify multi-peer standby & direct connect work regardless of list order.
        repoInit.saveRider(idOldFirst, "OldFriend", oldKey, 500L)
        repoInit.saveRider(idResp, "Reza", pairKey, 1_000L)
        repoResp.saveRider(idInit, "Amin", pairKey, 1_000L)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val initTransport = FakeTransport()
        val respTransport = FakeTransport()
        val initCtrl = IntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoInit,
            transport = initTransport,
            nowMonoMs = { System.nanoTime() / 1_000_000L },
        )
        val respCtrl = IntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoResp,
            transport = respTransport,
            nowMonoMs = { System.nanoTime() / 1_000_000L },
        )
        initTransport.onSendBytes = { _, bytes -> respCtrl.onBytesReceived("ep-a", bytes) }
        respTransport.onSendBytes = { _, bytes -> initCtrl.onBytesReceived("ep-b", bytes) }

        try {
            initCtrl.startStandby()
            respCtrl.startStandby()
            assertTrue(initCtrl.state.value.standbyActive)

            // Unknown stranger in standby (not acceptingNewPairs) is hidden; paired Reza appears as Paired.
            val strangerInfo = PairingCrypto.encodeStandbyEndpointInfo("Stranger", emptyList(), acceptingNewPairs = false)
            initCtrl.onEndpointFound("ep-stranger", strangerInfo)
            assertTrue(initCtrl.state.value.visibleRiders.isEmpty())

            val respAdv = respTransport.lastAdvInfo!!
            initCtrl.onEndpointFound("ep-b", respAdv)
            val nearby = initCtrl.state.value.visibleRiders
            assertEquals(1, nearby.size)
            assertTrue(nearby.first().isPaired)
            assertEquals("Reza", nearby.first().displayName)

            // Tapping blue Connect initiates direct session with Reza (no password prompt).
            initCtrl.connectToPairedRider(nearby.first())
            initCtrl.onServiceForegroundReady()
            assertTrue(initTransport.requestedEndpoints.contains("ep-b"))

            val authBind = byteArrayOf(11, 22, 33, 44)
            initCtrl.onConnectionInitiated("ep-b", authBind, false, respAdv)
            respCtrl.onConnectionInitiated("ep-a", authBind, true, initTransport.lastRequestInfo!!)
            respCtrl.onServiceForegroundReady()
            respCtrl.onConnectionResult("ep-a", true)
            initCtrl.onConnectionResult("ep-b", true)

            val deadline = System.currentTimeMillis() + 2_500L
            while (System.currentTimeMillis() < deadline &&
                (initCtrl.state.value.mode != IntercomMode.CONNECTED ||
                    respCtrl.state.value.mode != IntercomMode.CONNECTED)
            ) {
                Thread.sleep(50L)
            }
            assertEquals(IntercomMode.CONNECTED, initCtrl.state.value.mode)
            assertEquals(IntercomMode.CONNECTED, respCtrl.state.value.mode)

            // Ending session on one side notifies the peer cleanly via SessionEnd.
            initCtrl.endSession()
            assertEquals(IntercomMode.IDLE, initCtrl.state.value.mode)
            assertEquals(IntercomMode.IDLE, respCtrl.state.value.mode)

            // Backgrounding pauses standby transport and foregrounding resumes it automatically.
            respCtrl.onActivityVisibilityChanged(false)
            assertFalse(respCtrl.state.value.standbyActive)
            respCtrl.onActivityVisibilityChanged(true)
            assertTrue(respCtrl.state.value.standbyActive)
        } finally {
            initCtrl.stopStandby()
            respCtrl.stopStandby()
            initCtrl.endSession()
            respCtrl.endSession()
            scope.cancel()
        }
    }

    @Test
    fun txStreamFailureDoesNotDropConnectedLinkWhileDeadEndpointSendDoes() {
        val idInit = "00000000000000000000000000000001"
        val idResp = "00000000000000000000000000000002"
        val repoInit = FakePairRepo(idInit, "Alice")
        val repoResp = FakePairRepo(idResp, "Bob")
        val pairKey = PairingCrypto.randomBytes(32)
        repoInit.saveRider(idResp, "Bob", pairKey, 1_000L)
        repoResp.saveRider(idInit, "Alice", pairKey, 1_000L)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val initTransport = FakeTransport()
        val respTransport = FakeTransport()
        val initCtrl = IntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoInit,
            transport = initTransport,
            nowMonoMs = { System.nanoTime() / 1_000_000L },
        )
        val respCtrl = IntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoResp,
            transport = respTransport,
            nowMonoMs = { System.nanoTime() / 1_000_000L },
        )
        initTransport.onSendBytes = { _, bytes -> respCtrl.onBytesReceived("ep-a", bytes) }
        respTransport.onSendBytes = { _, bytes -> initCtrl.onBytesReceived("ep-b", bytes) }

        try {
            initCtrl.startSession()
            respCtrl.startSession()
            initCtrl.onServiceForegroundReady()
            respCtrl.onServiceForegroundReady()

            val searchDeadline = System.currentTimeMillis() + 1_500L
            while (System.currentTimeMillis() < searchDeadline && respTransport.lastAdvInfo == null) {
                Thread.sleep(20L)
            }
            val respAdv = respTransport.lastAdvInfo!!
            initCtrl.onEndpointFound("ep-b", respAdv)
            val authBind = byteArrayOf(7, 8, 9, 10)
            initCtrl.onConnectionInitiated("ep-b", authBind, false, respAdv)
            respCtrl.onConnectionInitiated("ep-a", authBind, true, initTransport.lastRequestInfo!!)
            respCtrl.onConnectionResult("ep-a", true)
            initCtrl.onConnectionResult("ep-b", true)

            val deadline = System.currentTimeMillis() + 2_500L
            while (System.currentTimeMillis() < deadline &&
                (initCtrl.state.value.mode != IntercomMode.CONNECTED ||
                    respCtrl.state.value.mode != IntercomMode.CONNECTED)
            ) {
                Thread.sleep(50L)
            }
            assertEquals(IntercomMode.CONNECTED, initCtrl.state.value.mode)

            // Transient TX stream failure must NOT drop the CONNECTED link
            initCtrl.onTxStreamFailed("ep-b")
            Thread.sleep(50L)
            assertEquals(IntercomMode.CONNECTED, initCtrl.state.value.mode)

            // Dead-endpoint send failure transitions cleanly to SEARCHING
            initCtrl.onSendFailed("ep-b")
            assertEquals(IntercomMode.SEARCHING, initCtrl.state.value.mode)
        } finally {
            initCtrl.endSession()
            respCtrl.endSession()
            scope.cancel()
        }
    }

    @Test
    fun nonInitiatorKeepsAdvertisingOnManualConnectAndDropsZombieHighRttLink() {
        val idInit = "00000000000000000000000000000001"
        val idResp = "ffffffffffffffffffffffffffffffff"
        val repoInit = FakePairRepo(idInit, "Amin")
        val repoResp = FakePairRepo(idResp, "Daddy")
        val pairKey = PairingCrypto.randomBytes(32)
        repoInit.saveRider(idResp, "Daddy", pairKey, 1_000L)
        repoResp.saveRider(idInit, "Amin", pairKey, 1_000L)

        var monoMs = 10_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val initTransport = FakeTransport()
        val respTransport = FakeTransport()
        val initCtrl = IntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoInit,
            transport = initTransport,
            nowMonoMs = { monoMs },
        )
        val respCtrl = IntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { grantedPreconditions() },
            startForegroundService = {},
            pairStore = repoResp,
            transport = respTransport,
            nowMonoMs = { monoMs },
        )
        initTransport.onSendBytes = { _, bytes -> respCtrl.onBytesReceived("ep-a", bytes) }
        respTransport.onSendBytes = { _, bytes -> initCtrl.onBytesReceived("ep-b", bytes) }

        try {
            // Non-initiator taps Connect while initiator also taps Connect simultaneously.
            respCtrl.startStandby()
            initCtrl.startStandby()
            val initAdv = initTransport.lastAdvInfo!!
            val respAdv = respTransport.lastAdvInfo!!
            respCtrl.onEndpointFound("ep-a", initAdv)
            initCtrl.onEndpointFound("ep-b", respAdv)

            val respVisible = respCtrl.state.value.visibleRiders.first()
            respCtrl.connectToPairedRider(respVisible)
            assertTrue("Non-initiator must keep Reconnect advertising active", respTransport.advertising)

            initCtrl.connectToPairedRider(initCtrl.state.value.visibleRiders.first())
            val authBind = byteArrayOf(5, 6, 7, 8)
            initCtrl.onConnectionInitiated("ep-b", authBind, false, respAdv)
            respCtrl.onConnectionInitiated("ep-a", authBind, true, initTransport.lastRequestInfo!!)
            respCtrl.onServiceForegroundReady()
            initCtrl.onServiceForegroundReady()
            respCtrl.onConnectionResult("ep-a", true)
            initCtrl.onConnectionResult("ep-b", true)

            val deadline = System.currentTimeMillis() + 2_500L
            while (System.currentTimeMillis() < deadline &&
                (initCtrl.state.value.mode != IntercomMode.CONNECTED ||
                    respCtrl.state.value.mode != IntercomMode.CONNECTED)
            ) {
                Thread.sleep(50L)
            }
            assertEquals(IntercomMode.CONNECTED, initCtrl.state.value.mode)
            assertEquals(IntercomMode.CONNECTED, respCtrl.state.value.mode)

            // 3 consecutive Pongs > 5000ms must drop the zombie bufferbloated link to SEARCHING
            monoMs = 50_000L
            initCtrl.onBytesReceived("ep-b", ControlProtocol.encode(ControlMessage.Pong(1, 44_000L)))
            assertEquals(IntercomMode.CONNECTED, initCtrl.state.value.mode)
            initCtrl.onBytesReceived("ep-b", ControlProtocol.encode(ControlMessage.Pong(2, 43_000L)))
            assertEquals(IntercomMode.CONNECTED, initCtrl.state.value.mode)
            initCtrl.onBytesReceived("ep-b", ControlProtocol.encode(ControlMessage.Pong(3, 42_000L)))
            assertEquals(IntercomMode.SEARCHING, initCtrl.state.value.mode)
        } finally {
            initCtrl.endSession()
            respCtrl.endSession()
            scope.cancel()
        }
    }

    @Test
    fun audioOutputSelectionPersistsAndBluetoothRequiresEarbudsWhileSpeakerDoesNot() {
        val repo = FakePairRepo("00000000000000000000000000000001", "Amin")
        repo.saveRider("00000000000000000000000000000002", "Daddy", PairingCrypto.randomBytes(32), 1_000L)
        val persisted = mutableListOf<IntercomAudioOutput>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val noEarbuds = IntercomPreconditions(
            permissions = listOf(IntercomPermissionItem("android.permission.RECORD_AUDIO", "Mic", "", true)),
            locationEnabled = true,
            bluetoothEnabled = true,
            playServicesOk = true,
            earbudsConnected = false,
        )
        val ctrl = IntercomController(
            log = IntercomLog(DiagBuffer()),
            scope = scope,
            preconditionsProvider = { noEarbuds },
            startForegroundService = {},
            pairStore = repo,
            transport = FakeTransport(),
            initialAudioOutput = IntercomAudioOutput.AUTO,
            onPersistAudioOutput = { persisted.add(it) },
        )
        try {
            ctrl.setAudioOutput(IntercomAudioOutput.BLUETOOTH)
            assertEquals(IntercomAudioOutput.BLUETOOTH, ctrl.state.value.audioOutput)
            assertEquals(listOf(IntercomAudioOutput.BLUETOOTH), persisted)

            ctrl.startSession()
            assertEquals(IntercomMode.ERROR, ctrl.state.value.mode)
            assertEquals(IntercomErrorReason.EARBUDS_NOT_CONNECTED, ctrl.state.value.error)

            // Switching to PHONE_SPEAKER clears the earbuds error and allows starting on speaker
            ctrl.setAudioOutput(IntercomAudioOutput.PHONE_SPEAKER)
            assertEquals(IntercomAudioOutput.PHONE_SPEAKER, ctrl.state.value.audioOutput)
            assertEquals(null, ctrl.state.value.error)

            ctrl.startSession()
            assertEquals(IntercomMode.SEARCHING, ctrl.state.value.mode)
        } finally {
            ctrl.endSession()
            scope.cancel()
        }
    }

    private fun grantedPreconditions() = IntercomPreconditions(
        permissions = listOf(IntercomPermissionItem("android.permission.RECORD_AUDIO", "Mic", "", true)),
        locationEnabled = true,
        bluetoothEnabled = true,
        playServicesOk = true,
        earbudsConnected = true,
    )

    private class FakePairRepo(
        private val idHex: String,
        private var name: String,
    ) : IntercomPairRepository {
        private val list = mutableListOf<StoredPairedRider>()
        override fun deviceIdHex(): String = idHex
        override fun deviceIdBytes(): ByteArray = PairingCrypto.hexToBytes(idHex)
        override fun displayName(): String = name
        override fun setDisplayName(name: String) { this.name = name }
        override fun listRiders(): List<PairedRider> = list.map { it.toPublic() }
        override fun allStoredRiders(): List<StoredPairedRider> = list.map { it.copy(pairKey = it.pairKey.copyOf()) }
        override fun getRider(peerIdHex: String): StoredPairedRider? =
            list.firstOrNull { it.peerIdHex.equals(peerIdHex, true) }?.let { it.copy(pairKey = it.pairKey.copyOf()) }
        override fun saveRider(peerIdHex: String, peerName: String, pairKey: ByteArray, pairedAtMs: Long) {
            list.removeAll { it.peerIdHex.equals(peerIdHex, true) }
            list.add(StoredPairedRider(peerIdHex.lowercase(), peerName, pairKey.copyOf(), pairedAtMs))
        }
        override fun updatePeerName(peerIdHex: String, peerName: String) = Unit
        override fun forgetRider(peerIdHex: String) { list.removeAll { it.peerIdHex.equals(peerIdHex, true) } }
    }

    private class FakeTransport : IntercomTransport {
        @Volatile var advertising = false
        @Volatile var discovering = false
        @Volatile var lastAdvInfo: ByteArray? = null
        @Volatile var lastRequestInfo: ByteArray? = null
        val acceptedEndpoints = mutableListOf<String>()
        val rejectedEndpoints = mutableListOf<String>()
        val requestedEndpoints = mutableListOf<String>()
        var onSendBytes: ((String, ByteArray) -> Unit)? = null

        override fun setListener(listener: TransportListener?) = Unit
        override fun startAdvertising(endpointInfo: ByteArray, onResult: (Boolean) -> Unit) {
            advertising = true
            lastAdvInfo = endpointInfo
            onResult(true)
        }
        override fun stopAdvertising() { advertising = false }
        override fun startDiscovery(onResult: (Boolean) -> Unit) {
            discovering = true
            onResult(true)
        }
        override fun stopDiscovery() { discovering = false }
        override fun requestConnection(localEndpointInfo: ByteArray, remoteEndpointId: String, onResult: (Boolean) -> Unit) {
            lastRequestInfo = localEndpointInfo
            requestedEndpoints.add(remoteEndpointId)
            onResult(true)
        }
        override fun acceptConnection(endpointId: String) { acceptedEndpoints.add(endpointId) }
        override fun rejectConnection(endpointId: String) { rejectedEndpoints.add(endpointId) }
        override fun disconnectFromEndpoint(endpointId: String) = Unit
        override fun stopAllEndpoints() {
            advertising = false
            discovering = false
        }
        override fun sendBytes(endpointId: String, bytes: ByteArray) { onSendBytes?.invoke(endpointId, bytes) }
        override fun sendStream(endpointId: String, stream: InputStream) { runCatching { stream.close() } }
    }
}
