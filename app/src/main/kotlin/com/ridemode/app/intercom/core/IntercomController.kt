package com.ridemode.app.intercom.core

import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.intercom.audio.LoopbackTester
import com.ridemode.app.intercom.diag.IntercomLog
import com.ridemode.app.intercom.net.ControlMessage
import com.ridemode.app.intercom.net.ControlProtocol
import com.ridemode.app.intercom.net.IntercomTransport
import com.ridemode.app.intercom.net.RejectReason
import com.ridemode.app.intercom.net.TransportListener
import com.ridemode.app.intercom.permissions.IntercomPreconditions
import com.ridemode.app.intercom.security.EndpointAdvertisingPayload
import com.ridemode.app.intercom.security.PairStore
import com.ridemode.app.intercom.security.PairingCrypto
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Central state machine & coordinator for the Rider Intercom module.
 * Owns visibility/discovery pairing handshakes, PairStore persistence, live link control,
 * and delegates audio capture/playout and Nearby transport without leaking secrets.
 */
class IntercomController(
    private val log: IntercomLog,
    private val scope: CoroutineScope,
    private val preconditionsProvider: () -> IntercomPreconditions,
    private val startForegroundService: () -> Unit,
    private val loopbackTester: LoopbackTester? = null,
    private val pairStore: PairStore? = null,
    private val transport: IntercomTransport? = null,
) : TransportListener {

    private val _state = MutableStateFlow(
        IntercomState(
            displayName = pairStore?.displayName() ?: "Rider-0000",
            pairedRiders = pairStore?.listRiders() ?: emptyList(),
        ),
    )
    val state: StateFlow<IntercomState> = _state.asStateFlow()

    private var visibleTimerJob: Job? = null
    private var joinerTimeoutJob: Job? = null

    private var pendingHostPassword: CharArray? = null
    private val peerLockouts = ConcurrentHashMap<String, LockoutRecord>()
    private val hostAttempts = ConcurrentHashMap<String, HostPairAttempt>()
    private var joinerAttempt: JoinerPairAttempt? = null

    init {
        transport?.setListener(this)
    }

    fun setDisplayName(name: String) {
        val clean = name.take(16)
        _state.update { it.copy(displayName = clean) }
        pairStore?.setDisplayName(clean)
    }

    fun clearAuthFeedback() {
        _state.update { it.copy(authFeedback = null) }
    }

    fun startVisible(password: String) {
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = false)
        if (err != null) {
            reportError(err)
            return
        }
        if (password.length !in 4..12) {
            _state.update { it.copy(authFeedback = "Password must be 4-12 characters") }
            return
        }
        cancelAllPairingState()
        transport?.stopAllEndpoints()

        pendingHostPassword = password.toCharArray()
        peerLockouts.clear()

        _state.update {
            it.copy(
                mode = IntercomMode.VISIBLE,
                visibleRemainingSec = 300,
                visibleFailedAttempts = 0,
                authFeedback = null,
                error = null,
            )
        }
        log.event(DiagCode.INTERCOM_VISIBLE_START)

        val advInfo = PairingCrypto.encodeVisibleEndpointInfo(_state.value.displayName)
        transport?.startAdvertising(advInfo) { ok ->
            if (!ok && _state.value.mode == IntercomMode.VISIBLE) {
                stopVisible()
                reportError(IntercomErrorReason.BLUETOOTH_OFF)
            }
        }

        visibleTimerJob = scope.launch {
            while (_state.value.mode == IntercomMode.VISIBLE && _state.value.visibleRemainingSec > 0) {
                delay(1_000L)
                var expired = false
                _state.update { s ->
                    if (s.mode != IntercomMode.VISIBLE) return@update s
                    val next = (s.visibleRemainingSec - 1).coerceAtLeast(0)
                    if (next == 0) {
                        expired = true
                        s.copy(mode = IntercomMode.IDLE, visibleRemainingSec = 0)
                    } else {
                        s.copy(visibleRemainingSec = next)
                    }
                }
                if (expired) {
                    cleanupVisibility(logStop = true)
                    break
                }
            }
        }
    }

    fun stopVisible() {
        val wasVisible = _state.value.mode == IntercomMode.VISIBLE
        if (wasVisible) {
            _state.update { it.copy(mode = IntercomMode.IDLE, visibleRemainingSec = 0) }
        }
        cleanupVisibility(logStop = wasVisible)
    }

    fun startFinding() {
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = false)
        if (err != null) {
            reportError(err)
            return
        }
        cancelAllPairingState()
        transport?.stopAllEndpoints()

        _state.update {
            it.copy(
                mode = IntercomMode.FINDING,
                visibleRiders = emptyList(),
                authFeedback = null,
                error = null,
            )
        }
        log.event(DiagCode.INTERCOM_FIND_START)
        transport?.startDiscovery { ok ->
            if (!ok && _state.value.mode == IntercomMode.FINDING) {
                _state.update { it.copy(mode = IntercomMode.IDLE) }
                reportError(IntercomErrorReason.BLUETOOTH_OFF)
            }
        }
    }

    fun stopFinding() {
        clearJoinerAttempt()
        transport?.stopDiscovery()
        transport?.stopAllEndpoints()
        if (_state.value.mode == IntercomMode.FINDING || _state.value.mode == IntercomMode.AUTHENTICATING) {
            _state.update { it.copy(mode = IntercomMode.IDLE, visibleRiders = emptyList(), authFeedback = null) }
            log.event(DiagCode.INTERCOM_FIND_STOP)
        }
    }

    fun pairWithRider(endpointId: String, password: String) {
        if (password.length !in 4..12) {
            _state.update { it.copy(authFeedback = "Wrong password") }
            return
        }
        val now = System.currentTimeMillis()
        val rider = _state.value.visibleRiders.firstOrNull { it.endpointId == endpointId }
        if (rider != null && rider.blockedUntilMs > now) {
            val waitSec = ((rider.blockedUntilMs - now + 999L) / 1000L).toInt()
            _state.update { it.copy(authFeedback = "Too many wrong attempts — wait ${waitSec}s") }
            return
        }
        clearJoinerAttempt()
        val attempt = JoinerPairAttempt(
            endpointId = endpointId,
            passwordChars = password.toCharArray(),
            joinerNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES),
        )
        joinerAttempt = attempt
        _state.update { it.copy(mode = IntercomMode.AUTHENTICATING, authFeedback = "Connecting...") }

        val localInfo = PairingCrypto.encodeVisibleEndpointInfo(_state.value.displayName)
        transport?.requestConnection(localInfo, endpointId) { initiatedOk ->
            if (!initiatedOk && joinerAttempt?.endpointId == endpointId) {
                clearJoinerAttempt()
                _state.update {
                    it.copy(
                        mode = IntercomMode.FINDING,
                        authFeedback = "Could not reach rider, try again",
                    )
                }
            }
        }
        joinerTimeoutJob?.cancel()
        joinerTimeoutJob = scope.launch {
            delay(12_000L)
            if (joinerAttempt?.endpointId == endpointId && _state.value.mode == IntercomMode.AUTHENTICATING) {
                transport?.disconnectFromEndpoint(endpointId)
                clearJoinerAttempt()
                _state.update {
                    it.copy(
                        mode = IntercomMode.FINDING,
                        authFeedback = "Pairing timed out",
                    )
                }
            }
        }
    }

    fun forgetRider(peerIdHex: String) {
        pairStore?.forgetRider(peerIdHex)
        _state.update { s ->
            s.copy(pairedRiders = pairStore?.listRiders() ?: s.pairedRiders.filterNot { it.peerIdHex == peerIdHex })
        }
        log.event(DiagCode.INTERCOM_FORGET)
    }

    fun startSession() {
        val st = _state.value
        if (st.pairedRiders.isEmpty()) return
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = true)
        if (err != null) {
            reportError(err)
            return
        }
        cancelAllPairingState()
        transport?.stopAllEndpoints()

        val peer = st.pairedRiders.first()
        _state.update {
            it.copy(
                mode = IntercomMode.SEARCHING,
                activePeerName = peer.peerName,
                linkQuality = LinkQuality.UNKNOWN,
                isMuted = false,
                peerMuted = false,
                authFeedback = null,
                error = null,
            )
        }
        log.event(DiagCode.INTERCOM_SESSION_START)
        startForegroundService()
    }

    fun onServiceForegroundReady() {
        // Stages 4-5 attach live audio pipeline & auto-reconnect loop here.
    }

    fun toggleMute() {
        val next = !_state.value.isMuted
        _state.update { it.copy(isMuted = next) }
        log.event(if (next) DiagCode.INTERCOM_MUTE_ON else DiagCode.INTERCOM_MUTE_OFF)
    }

    fun endSession() {
        transport?.stopAllEndpoints()
        _state.update {
            it.copy(
                mode = IntercomMode.IDLE,
                activePeerName = null,
                linkQuality = LinkQuality.UNKNOWN,
                isMuted = false,
                peerMuted = false,
                pausedForCall = false,
                lastRttMs = null,
            )
        }
        log.event(DiagCode.INTERCOM_SESSION_STOP)
    }

    fun toggleLoopbackDebug() {
        val tester = loopbackTester ?: return
        if (_state.value.loopbackActive) {
            tester.stop()
            _state.update { it.copy(loopbackActive = false) }
            return
        }
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = true)
        if (err != null) {
            reportError(err)
            return
        }
        _state.update { it.copy(loopbackActive = true, error = null) }
        tester.start(
            onStopped = { _state.update { it.copy(loopbackActive = false) } },
            onRouteError = {
                _state.update { it.copy(loopbackActive = false) }
                reportError(IntercomErrorReason.AUDIO_ROUTE_FAILED)
            },
        )
    }

    fun clearError() {
        _state.update { it.copy(mode = IntercomMode.IDLE, error = null) }
    }

    // ---- TransportListener callbacks ----

    override fun onEndpointFound(endpointId: String, endpointInfo: ByteArray) {
        if (_state.value.mode != IntercomMode.FINDING && _state.value.mode != IntercomMode.AUTHENTICATING) return
        val parsed = PairingCrypto.decodeEndpointInfo(endpointInfo) as? EndpointAdvertisingPayload.Visible ?: return
        _state.update { st ->
            val existing = st.visibleRiders.firstOrNull { it.endpointId == endpointId }
            val updated = VisibleRider(
                endpointId = endpointId,
                displayName = parsed.displayName,
                blockedUntilMs = existing?.blockedUntilMs ?: 0L,
            )
            st.copy(visibleRiders = st.visibleRiders.filterNot { it.endpointId == endpointId } + updated)
        }
    }

    override fun onEndpointLost(endpointId: String) {
        if (_state.value.mode != IntercomMode.FINDING && _state.value.mode != IntercomMode.AUTHENTICATING) return
        _state.update { st ->
            st.copy(visibleRiders = st.visibleRiders.filterNot { it.endpointId == endpointId })
        }
    }

    override fun onConnectionInitiated(
        endpointId: String,
        authBind: ByteArray,
        isIncomingConnection: Boolean,
        endpointInfo: ByteArray,
    ) {
        when (_state.value.mode) {
            IntercomMode.VISIBLE -> {
                if (!isIncomingConnection || pendingHostPassword == null) {
                    transport?.rejectConnection(endpointId)
                    return
                }
                val attempt = HostPairAttempt(
                    endpointId = endpointId,
                    authBind = authBind.copyOf(),
                    hostNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES),
                    salt = PairingCrypto.randomBytes(PairingCrypto.SALT_BYTES),
                )
                hostAttempts[endpointId] = attempt
                transport?.acceptConnection(endpointId)
            }
            IntercomMode.AUTHENTICATING -> {
                val activeJoiner = joinerAttempt
                if (activeJoiner != null && activeJoiner.endpointId == endpointId) {
                    activeJoiner.authBind = authBind.copyOf()
                    transport?.acceptConnection(endpointId)
                } else {
                    transport?.rejectConnection(endpointId)
                }
            }
            else -> {
                transport?.rejectConnection(endpointId)
            }
        }
    }

    override fun onConnectionResult(endpointId: String, success: Boolean) {
        if (_state.value.mode == IntercomMode.VISIBLE) {
            val attempt = hostAttempts[endpointId] ?: return
            if (!success) {
                hostAttempts.remove(endpointId)
                return
            }
            val store = pairStore ?: return
            val challenge = ControlMessage.HelloChallenge(
                isReconnect = false,
                senderId = store.deviceIdBytes(),
                senderName = _state.value.displayName,
                nonce = attempt.hostNonce,
                salt = attempt.salt,
            )
            transport?.sendBytes(endpointId, ControlProtocol.encode(challenge))
            return
        }

        if (_state.value.mode == IntercomMode.AUTHENTICATING && joinerAttempt?.endpointId == endpointId) {
            if (!success) {
                clearJoinerAttempt()
                _state.update {
                    it.copy(
                        mode = IntercomMode.FINDING,
                        authFeedback = "Connection failed, try again",
                    )
                }
            } else {
                _state.update { it.copy(authFeedback = "Verifying password...") }
            }
        }
    }

    override fun onDisconnected(endpointId: String) {
        hostAttempts.remove(endpointId)
        val activeJoiner = joinerAttempt
        if (activeJoiner != null && activeJoiner.endpointId == endpointId &&
            _state.value.mode == IntercomMode.AUTHENTICATING
        ) {
            clearJoinerAttempt()
            _state.update {
                it.copy(
                    mode = IntercomMode.FINDING,
                    authFeedback = "Disconnected during pairing",
                )
            }
        }
    }

    override fun onBandwidthChanged(endpointId: String, quality: LinkQuality) {
        if (_state.value.isSessionActive) {
            _state.update { it.copy(linkQuality = quality) }
            log.event(DiagCode.INTERCOM_BW_CHANGED)
        }
    }

    override fun onBytesReceived(endpointId: String, bytes: ByteArray) {
        val msg = ControlProtocol.decode(bytes) ?: return
        when (msg) {
            is ControlMessage.HelloChallenge -> handleHelloChallenge(endpointId, msg)
            is ControlMessage.ProofJ -> handleProofJ(endpointId, msg)
            is ControlMessage.ProofH -> handleProofH(endpointId, msg)
            is ControlMessage.Reject -> handleReject(endpointId, msg)
            is ControlMessage.Heartbeat,
            is ControlMessage.Ping,
            is ControlMessage.Pong,
            is ControlMessage.MuteState -> Unit // Wired in Stage 4
        }
    }

    override fun onStreamReceived(endpointId: String, stream: InputStream) {
        runCatching { stream.close() }
    }

    // ---- Handshake handlers ----

    private fun handleHelloChallenge(endpointId: String, msg: ControlMessage.HelloChallenge) {
        if (msg.isReconnect) return
        val attempt = joinerAttempt ?: return
        val store = pairStore ?: return
        if (attempt.endpointId != endpointId || _state.value.mode != IntercomMode.AUTHENTICATING) return
        val pwChars = attempt.passwordChars ?: return
        if (msg.salt.size != PairingCrypto.SALT_BYTES) {
            failJoiner(endpointId, "Invalid handshake challenge")
            return
        }

        val k0 = try {
            PairingCrypto.derivePasswordKey(pwChars, msg.salt)
        } finally {
            attempt.wipePassword()
        }
        attempt.wipeK0()
        attempt.k0 = k0
        attempt.hostId = msg.senderId.copyOf()
        attempt.hostName = msg.senderName.trim().ifEmpty { "Rider" }.take(16)
        attempt.hostNonce = msg.nonce.copyOf()

        val proofJ = PairingCrypto.computePairProofJ(
            k0 = k0,
            joinerId = store.deviceIdBytes(),
            hostId = msg.senderId,
            joinerNonce = attempt.joinerNonce,
            hostNonce = msg.nonce,
            authBind = attempt.authBind,
        )
        val out = ControlMessage.ProofJ(
            isReconnect = false,
            senderId = store.deviceIdBytes(),
            senderName = _state.value.displayName,
            nonce = attempt.joinerNonce,
            mac = proofJ,
        )
        transport?.sendBytes(endpointId, ControlProtocol.encode(out))
    }

    private fun handleProofJ(endpointId: String, msg: ControlMessage.ProofJ) {
        if (msg.isReconnect) return
        if (_state.value.mode != IntercomMode.VISIBLE) return
        val attempt = hostAttempts[endpointId] ?: return
        val pwChars = pendingHostPassword ?: return
        val store = pairStore ?: return
        val peerIdHex = PairingCrypto.bytesToHex(msg.senderId)
        val now = System.currentTimeMillis()

        val existingLock = peerLockouts[peerIdHex]
        if (existingLock != null && existingLock.lockedUntilMs > now) {
            sendRejectAndDisconnect(endpointId, RejectReason.LOCKOUT_WAIT)
            return
        }

        val k0 = PairingCrypto.derivePasswordKey(pwChars, attempt.salt)
        try {
            val expected = PairingCrypto.computePairProofJ(
                k0 = k0,
                joinerId = msg.senderId,
                hostId = store.deviceIdBytes(),
                joinerNonce = msg.nonce,
                hostNonce = attempt.hostNonce,
                authBind = attempt.authBind,
            )
            if (!PairingCrypto.constantTimeEquals(expected, msg.mac)) {
                handleHostAuthFailure(endpointId, peerIdHex, now)
                return
            }

            val proofH = PairingCrypto.computePairProofH(
                k0 = k0,
                hostId = store.deviceIdBytes(),
                joinerId = msg.senderId,
                hostNonce = attempt.hostNonce,
                joinerNonce = msg.nonce,
                authBind = attempt.authBind,
            )
            val pairKey = PairingCrypto.derivePermanentPairKey(
                k0 = k0,
                joinerId = msg.senderId,
                hostId = store.deviceIdBytes(),
                joinerNonce = msg.nonce,
                hostNonce = attempt.hostNonce,
                authBind = attempt.authBind,
            )
            try {
                val peerName = msg.senderName.trim().ifEmpty { "Rider" }.take(16)
                store.saveRider(peerIdHex, peerName, pairKey, now)
                transport?.sendBytes(endpointId, ControlProtocol.encode(ControlMessage.ProofH(false, proofH)))
                log.event(DiagCode.INTERCOM_PAIR_OK)
                visibleTimerJob?.cancel()
                visibleTimerJob = null
                wipeHostPassword()
                hostAttempts.clear()
                _state.update {
                    it.copy(
                        mode = IntercomMode.IDLE,
                        visibleRemainingSec = 0,
                        visibleFailedAttempts = 0,
                        pairedRiders = store.listRiders(),
                        authFeedback = "Paired with $peerName",
                    )
                }
                scope.launch {
                    delay(250L)
                    transport?.stopAllEndpoints()
                }
            } finally {
                PairingCrypto.wipe(pairKey)
            }
        } finally {
            PairingCrypto.wipe(k0)
        }
    }

    private fun handleHostAuthFailure(endpointId: String, peerIdHex: String, now: Long) {
        log.event(DiagCode.INTERCOM_PAIR_REJECTED, Outcome.REJECTED)
        val prev = peerLockouts[peerIdHex]
        val nextStreak = if (prev != null && prev.lockedUntilMs <= now && prev.streak >= 3) 1 else (prev?.streak ?: 0) + 1
        val lockUntil = if (nextStreak >= 3) now + 30_000L else 0L
        peerLockouts[peerIdHex] = LockoutRecord(nextStreak, lockUntil)

        var totalFails = 0
        _state.update { s ->
            totalFails = s.visibleFailedAttempts + 1
            s.copy(visibleFailedAttempts = totalFails)
        }

        val reason = when {
            totalFails >= 5 -> RejectReason.MAX_ATTEMPTS
            nextStreak >= 3 -> {
                log.event(DiagCode.INTERCOM_PAIR_LOCKOUT, Outcome.REJECTED)
                RejectReason.LOCKOUT_WAIT
            }
            else -> RejectReason.WRONG_PASSWORD
        }
        sendRejectAndDisconnect(endpointId, reason)

        if (totalFails >= 5) {
            _state.update { it.copy(mode = IntercomMode.IDLE, visibleRemainingSec = 0) }
            scope.launch {
                delay(200L)
                cleanupVisibility(logStop = true)
            }
        }
    }

    private fun sendRejectAndDisconnect(endpointId: String, reason: RejectReason) {
        transport?.sendBytes(endpointId, ControlProtocol.encode(ControlMessage.Reject(reason)))
        scope.launch {
            delay(150L)
            transport?.disconnectFromEndpoint(endpointId)
        }
    }

    private fun handleProofH(endpointId: String, msg: ControlMessage.ProofH) {
        if (msg.isReconnect) return
        val attempt = joinerAttempt ?: return
        val store = pairStore ?: return
        if (attempt.endpointId != endpointId || _state.value.mode != IntercomMode.AUTHENTICATING) return
        val k0 = attempt.k0
        val hostId = attempt.hostId
        val hostNonce = attempt.hostNonce
        if (k0 == null || hostId == null || hostNonce == null) {
            failJoiner(endpointId, "Unexpected handshake state")
            return
        }

        val expectedH = PairingCrypto.computePairProofH(
            k0 = k0,
            hostId = hostId,
            joinerId = store.deviceIdBytes(),
            hostNonce = hostNonce,
            joinerNonce = attempt.joinerNonce,
            authBind = attempt.authBind,
        )
        if (!PairingCrypto.constantTimeEquals(expectedH, msg.mac)) {
            log.event(DiagCode.INTERCOM_PAIR_REJECTED, Outcome.REJECTED)
            failJoiner(endpointId, "Host verification failed")
            return
        }

        val pairKey = PairingCrypto.derivePermanentPairKey(
            k0 = k0,
            joinerId = store.deviceIdBytes(),
            hostId = hostId,
            joinerNonce = attempt.joinerNonce,
            hostNonce = hostNonce,
            authBind = attempt.authBind,
        )
        val peerName = attempt.hostName ?: "Rider"
        try {
            store.saveRider(PairingCrypto.bytesToHex(hostId), peerName, pairKey, System.currentTimeMillis())
        } finally {
            PairingCrypto.wipe(pairKey)
            clearJoinerAttempt()
        }
        log.event(DiagCode.INTERCOM_PAIR_OK)
        transport?.stopDiscovery()
        _state.update {
            it.copy(
                mode = IntercomMode.IDLE,
                visibleRiders = emptyList(),
                pairedRiders = store.listRiders(),
                authFeedback = "Paired with $peerName",
            )
        }
        scope.launch {
            delay(200L)
            transport?.stopAllEndpoints()
        }
    }

    private fun handleReject(endpointId: String, msg: ControlMessage.Reject) {
        if (joinerAttempt?.endpointId != endpointId) return
        clearJoinerAttempt()
        log.event(DiagCode.INTERCOM_PAIR_REJECTED, Outcome.REJECTED)
        val now = System.currentTimeMillis()
        val feedback = when (msg.reason) {
            RejectReason.WRONG_PASSWORD -> "Wrong password"
            RejectReason.LOCKOUT_WAIT -> {
                _state.update { st ->
                    st.copy(
                        visibleRiders = st.visibleRiders.map {
                            if (it.endpointId == endpointId) it.copy(blockedUntilMs = now + 30_000L) else it
                        },
                    )
                }
                "Too many wrong attempts — wait 30s"
            }
            RejectReason.MAX_ATTEMPTS -> "Host stopped visibility after 5 wrong attempts"
            RejectReason.UNKNOWN_PEER -> "Rider does not recognize pairing"
            RejectReason.BAD_PROOF -> "Pairing verification failed"
            RejectReason.BUSY -> "Rider is busy"
        }
        _state.update { it.copy(mode = IntercomMode.FINDING, authFeedback = feedback) }
        transport?.disconnectFromEndpoint(endpointId)
    }

    private fun failJoiner(endpointId: String, feedback: String) {
        clearJoinerAttempt()
        transport?.disconnectFromEndpoint(endpointId)
        _state.update { it.copy(mode = IntercomMode.FINDING, authFeedback = feedback) }
    }

    private fun cleanupVisibility(logStop: Boolean) {
        visibleTimerJob?.cancel()
        visibleTimerJob = null
        wipeHostPassword()
        hostAttempts.clear()
        peerLockouts.clear()
        transport?.stopAdvertising()
        transport?.stopAllEndpoints()
        if (logStop) {
            log.event(DiagCode.INTERCOM_VISIBLE_STOP)
        }
    }

    private fun cancelAllPairingState() {
        visibleTimerJob?.cancel()
        visibleTimerJob = null
        wipeHostPassword()
        hostAttempts.clear()
        clearJoinerAttempt()
    }

    private fun wipeHostPassword() {
        PairingCrypto.wipeChars(pendingHostPassword)
        pendingHostPassword = null
    }

    private fun clearJoinerAttempt() {
        joinerTimeoutJob?.cancel()
        joinerTimeoutJob = null
        joinerAttempt?.wipeAll()
        joinerAttempt = null
    }

    private fun reportError(reason: IntercomErrorReason) {
        _state.update { it.copy(mode = IntercomMode.ERROR, error = reason) }
        log.event(DiagCode.INTERCOM_ERROR, Outcome.REJECTED)
    }

    private data class LockoutRecord(val streak: Int, val lockedUntilMs: Long)

    private data class HostPairAttempt(
        val endpointId: String,
        val authBind: ByteArray,
        val hostNonce: ByteArray,
        val salt: ByteArray,
    )

    private class JoinerPairAttempt(
        val endpointId: String,
        var passwordChars: CharArray?,
        val joinerNonce: ByteArray,
    ) {
        var authBind: ByteArray = ByteArray(0)
        var k0: ByteArray? = null
        var hostId: ByteArray? = null
        var hostName: String? = null
        var hostNonce: ByteArray? = null

        fun wipePassword() {
            PairingCrypto.wipeChars(passwordChars)
            passwordChars = null
        }

        fun wipeK0() {
            PairingCrypto.wipe(k0)
            k0 = null
        }

        fun wipeAll() {
            wipePassword()
            wipeK0()
        }
    }
}
