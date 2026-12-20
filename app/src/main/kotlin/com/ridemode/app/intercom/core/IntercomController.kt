package com.ridemode.app.intercom.core

import android.os.SystemClock
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.intercom.audio.IntercomTone
import com.ridemode.app.intercom.audio.LoopbackTester
import com.ridemode.app.intercom.audio.StreamAudioPipeline
import com.ridemode.app.intercom.diag.IntercomLog
import com.ridemode.app.settings.IntercomAudioOutput
import com.ridemode.app.intercom.net.ControlMessage
import com.ridemode.app.intercom.net.ControlProtocol
import com.ridemode.app.intercom.net.IntercomTransport
import com.ridemode.app.intercom.net.RejectReason
import com.ridemode.app.intercom.net.TransportListener
import com.ridemode.app.intercom.permissions.IntercomPreconditions
import com.ridemode.app.intercom.security.EndpointAdvertisingPayload
import com.ridemode.app.intercom.security.IntercomPairRepository
import com.ridemode.app.intercom.security.PairingCrypto
import com.ridemode.app.intercom.security.StoredPairedRider
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Isolation bridge between the Intercom module and Ride Mode v1.0 / system phone services (§10).
 */
interface IntercomSystemBridge {
    fun isAssistantActive(): Boolean = false
    fun stopAssistant() {}
    fun restoreAssistant() {}
    fun isActivityVisible(): Boolean = true
    fun isMusicPlaying(): Boolean = false
    fun resumeMusicIfNeeded() {}
    fun startCallObserver(onCallStateChanged: (Int) -> Unit) {}
    fun stopCallObserver() {}
}

/**
 * Central state machine & coordinator for the Rider Intercom module.
 * Owns live Nearby standby presence/discovery, one-time password pairing into encrypted [PairStore],
 * on-demand paired connect, resilient link supervision, audio route gating, and reconnects.
 */
class IntercomController(
    private val log: IntercomLog,
    private val scope: CoroutineScope,
    private val preconditionsProvider: () -> IntercomPreconditions,
    private val startForegroundService: () -> Unit,
    private val loopbackTester: LoopbackTester? = null,
    private val pairStore: IntercomPairRepository? = null,
    private val transport: IntercomTransport? = null,
    private val audioPipeline: StreamAudioPipeline? = null,
    private val systemBridge: IntercomSystemBridge = object : IntercomSystemBridge {},
    private val nowMonoMs: () -> Long = { SystemClock.elapsedRealtime() },
    initialAudioOutput: IntercomAudioOutput = IntercomAudioOutput.AUTO,
    private val onPersistAudioOutput: (IntercomAudioOutput) -> Unit = {},
    private val onBeforeStartDuoSession: () -> Unit = {},
    private val connectNegotiationTimeoutMs: Long = CONNECT_NEGOTIATION_TIMEOUT_MS,
    private val authHandshakeTimeoutMs: Long = AUTH_HANDSHAKE_TIMEOUT_MS,
) : TransportListener {

    private val _state = MutableStateFlow(
        IntercomState(
            displayName = pairStore?.displayName() ?: "Rider-0000",
            pairedRiders = pairStore?.listRiders() ?: emptyList(),
            audioOutput = initialAudioOutput,
            activeOutputLabel = audioPipeline?.resolveOutputLabel(initialAudioOutput) ?: "Auto",
        ),
    )
    val state: StateFlow<IntercomState> = _state.asStateFlow()

    private val linkStateMachine = LinkStateMachine()
    private val toneArbiter = ToneArbiter()

    private var standbyBucketJob: Job? = null
    private var visibleTimerJob: Job? = null
    private var joinerTimeoutJob: Job? = null
    private var sessionSetupJob: Job? = null
    private var reconnectJob: Job? = null
    private var reconnectAuthTimeoutJob: Job? = null
    private var supervisionJob: Job? = null
    private var heartbeatJob: Job? = null
    private var toneArbiterJob: Job? = null
    private var delayedStopJob: Job? = null
    private var txRecoveryJob: Job? = null
    private var headsetSwitchJob: Job? = null

    private var pendingHostPassword: CharArray? = null
    private val peerLockouts = ConcurrentHashMap<String, LockoutRecord>()
    private val hostAttempts = ConcurrentHashMap<String, HostPairAttempt>()
    private val pendingRxStreams = ConcurrentHashMap<String, InputStream>()
    private val supersededEndpointIds = ConcurrentHashMap.newKeySet<String>()
    private var joinerAttempt: JoinerPairAttempt? = null

    @Volatile private var standbyRequestedByUi: Boolean = false
    @Volatile private var sessionTargetPeer: StoredPairedRider? = null
    @Volatile private var activeEndpointId: String? = null
    @Volatile private var activeReconnectAttempt: ReconnectAttempt? = null
    @Volatile private var reconnectFailureStreak: Int = 0
    @Volatile private var searchingSinceMonoMs: Long = 0L
    @Volatile private var lastLoggedAdvState: Boolean? = null
    @Volatile private var lastLoggedDiscState: Boolean? = null
    @Volatile private var lastSampledPingLogMonoMs: Long = 0L
    @Volatile private var lastLoggedRoleCode: Long = 0L
    @Volatile private var reconnectAttemptCounter: Long = 0L
    @Volatile private var sessionEpoch: Int = 0
    @Volatile private var consecutiveHighRttCount: Int = 0
    @Volatile private var lastCongestionFlushMonoMs: Long = 0L
    @Volatile private var isSessionRunning: Boolean = false
    @Volatile private var assistantWasActive: Boolean = false
    @Volatile private var musicWasPlayingBeforeSession: Boolean = false
    @Volatile private var pendingAssistantRestore: Boolean = false

    init {
        audioPipeline?.setOutputMode(initialAudioOutput)
        transport?.setListener(this)
    }

    fun setAudioOutput(output: IntercomAudioOutput, persist: Boolean = true) {
        if (persist) {
            onPersistAudioOutput(output)
        }
        audioPipeline?.setOutputMode(output)
        val previewLabel = audioPipeline?.resolveOutputLabel(output) ?: when (output) {
            IntercomAudioOutput.AUTO -> "Auto"
            IntercomAudioOutput.BLUETOOTH -> "Bluetooth earbuds"
            IntercomAudioOutput.PHONE_SPEAKER -> "Phone speaker"
        }
        _state.update { s ->
            val clearErr = if (!isSessionRunning && output != IntercomAudioOutput.BLUETOOTH &&
                (s.error == IntercomErrorReason.EARBUDS_NOT_CONNECTED || s.error == IntercomErrorReason.AUDIO_ROUTE_FAILED)
            ) null else s.error
            s.copy(
                audioOutput = output,
                activeOutputLabel = previewLabel,
                error = clearErr,
            )
        }
        if (isSessionRunning && !_state.value.pausedForCall) {
            headsetSwitchJob?.cancel()
            headsetSwitchJob = scope.launch(Dispatchers.IO) {
                val ok = audioPipeline?.switchOutputModeLive(output) {
                    onAudioStreamFailure()
                } ?: true
                if (!isSessionRunning) return@launch
                if (ok) {
                    val resolvedLabel = audioPipeline?.resolveOutputLabel(output) ?: previewLabel
                    _state.update { s ->
                        val clearErr = if (s.error == IntercomErrorReason.EARBUDS_NOT_CONNECTED ||
                            s.error == IntercomErrorReason.AUDIO_ROUTE_FAILED
                        ) null else s.error
                        s.copy(activeOutputLabel = resolvedLabel, error = clearErr)
                    }
                } else {
                    _state.update { it.copy(error = IntercomErrorReason.EARBUDS_NOT_CONNECTED) }
                }
            }
        }
    }

    fun setDisplayName(name: String) {
        val clean = name.take(16)
        _state.update { it.copy(displayName = clean) }
        pairStore?.setDisplayName(clean)
        if (!isSessionRunning && _state.value.mode == IntercomMode.IDLE && _state.value.standbyActive) {
            restartStandbyAdvertising()
        }
    }

    fun clearAuthFeedback() {
        _state.update { it.copy(authFeedback = null) }
    }

    /**
     * Starts passive standby advertising (for paired riders) + Nearby discovery so the
     * "Nearby riders" list reflects who is genuinely in range right now.
     */
    fun startStandby() {
        standbyRequestedByUi = true
        if (isSessionRunning) return
        val mode = _state.value.mode
        if (mode == IntercomMode.VISIBLE || mode == IntercomMode.AUTHENTICATING) return
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = false)
        if (err != null) {
            _state.update { it.copy(standbyActive = false) }
            return
        }
        delayedStopJob?.cancel()
        delayedStopJob = null
        launchStandbyTransport()
    }

    fun refreshStandby() {
        standbyRequestedByUi = true
        if (isSessionRunning || _state.value.mode == IntercomMode.VISIBLE) return
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = false)
        if (err != null) {
            reportError(err)
            return
        }
        standbyBucketJob?.cancel()
        transport?.stopDiscovery()
        transport?.stopAdvertising()
        _state.update { it.copy(mode = IntercomMode.IDLE, visibleRiders = emptyList(), standbyActive = false, error = null) }
        standbyBucketJob = scope.launch {
            delay(150L)
            if (standbyRequestedByUi && !isSessionRunning && _state.value.mode == IntercomMode.IDLE) {
                launchStandbyTransport()
            }
        }
    }

    fun stopStandby() {
        standbyRequestedByUi = false
        standbyBucketJob?.cancel()
        standbyBucketJob = null
        _state.update { it.copy(standbyActive = false, visibleRiders = emptyList()) }
        if (!isSessionRunning && _state.value.mode == IntercomMode.IDLE) {
            transport?.stopAdvertising()
            transport?.stopDiscovery()
        }
    }

    private fun launchStandbyTransport() {
        standbyBucketJob?.cancel()
        _state.update { it.copy(mode = IntercomMode.IDLE, standbyActive = true, error = null) }
        transport?.startAdvertising(buildStandbyEndpointInfo(acceptingNewPairs = false)) { ok ->
            if (!ok && standbyRequestedByUi && !isSessionRunning && _state.value.mode == IntercomMode.IDLE) {
                if (preconditionsProvider().firstBlockingError(requireEarbuds = false) != null) {
                    _state.update { it.copy(standbyActive = false) }
                }
            }
        }
        transport?.startDiscovery { ok ->
            if (!ok && standbyRequestedByUi && !isSessionRunning && _state.value.mode == IntercomMode.IDLE) {
                if (preconditionsProvider().firstBlockingError(requireEarbuds = false) != null) {
                    _state.update { it.copy(standbyActive = false) }
                }
            }
        }
        standbyBucketJob = scope.launch {
            var currentBucket = Math.floorDiv(System.currentTimeMillis(), PairingCrypto.RECONNECT_BUCKET_MS)
            while (standbyRequestedByUi && !isSessionRunning && _state.value.mode == IntercomMode.IDLE) {
                delay(60_000L)
                val nextBucket = Math.floorDiv(System.currentTimeMillis(), PairingCrypto.RECONNECT_BUCKET_MS)
                if (nextBucket != currentBucket && standbyRequestedByUi && !isSessionRunning &&
                    _state.value.mode == IntercomMode.IDLE
                ) {
                    currentBucket = nextBucket
                    restartStandbyAdvertising()
                }
            }
        }
    }

    private fun restartStandbyAdvertising() {
        transport?.stopAdvertising()
        scope.launch {
            delay(100L)
            if (standbyRequestedByUi && !isSessionRunning && _state.value.mode == IntercomMode.IDLE) {
                transport?.startAdvertising(buildStandbyEndpointInfo(acceptingNewPairs = false))
            }
        }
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
        standbyBucketJob?.cancel()
        standbyBucketJob = null
        cancelAllPairingState()
        transport?.stopAllEndpoints()

        pendingHostPassword = password.toCharArray()
        peerLockouts.clear()

        _state.update {
            it.copy(
                mode = IntercomMode.VISIBLE,
                standbyActive = false,
                visibleRiders = emptyList(),
                visibleRemainingSec = 300,
                visibleFailedAttempts = 0,
                authFeedback = null,
                error = null,
            )
        }
        log.event(DiagCode.INTERCOM_VISIBLE_START)

        val advInfo = buildStandbyEndpointInfo(acceptingNewPairs = true)
        visibleTimerJob = scope.launch {
            delay(120L)
            if (_state.value.mode != IntercomMode.VISIBLE) return@launch
            transport?.startAdvertising(advInfo) { ok ->
                if (!ok && _state.value.mode == IntercomMode.VISIBLE) {
                    val block = preconditionsProvider().firstBlockingError(requireEarbuds = false)
                    stopVisible()
                    reportError(block ?: IntercomErrorReason.BLUETOOTH_OFF)
                }
            }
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
                    maybeResumeStandbyAfterDelay()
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
        maybeResumeStandbyAfterDelay()
    }

    fun startFinding() {
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = false)
        if (err != null) {
            reportError(err)
            return
        }
        standbyBucketJob?.cancel()
        standbyBucketJob = null
        cancelAllPairingState()
        transport?.stopAllEndpoints()

        _state.update {
            it.copy(
                mode = IntercomMode.FINDING,
                standbyActive = false,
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
            maybeResumeStandbyAfterDelay()
        }
    }

    /**
     * Connects directly into a live Intercom voice session with an already-paired nearby rider
     * (tapped via the blue "Connect" button in "Nearby riders" — zero password needed).
     */
    fun connectToPairedRider(rider: VisibleRider) {
        val peerIdHex = rider.pairedPeerIdHex ?: return
        val storedPeer = pairStore?.getRider(peerIdHex) ?: run {
            _state.update { it.copy(authFeedback = "Pairing info not found — tap 'Make me visible' to pair") }
            return
        }
        val requireEarbuds = (_state.value.audioOutput == IntercomAudioOutput.BLUETOOTH)
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = requireEarbuds)
        if (err != null) {
            PairingCrypto.wipe(storedPeer.pairKey)
            reportError(err)
            return
        }

        delayedStopJob?.cancel()
        delayedStopJob = null
        standbyBucketJob?.cancel()
        standbyBucketJob = null
        headsetSwitchJob?.cancel()
        headsetSwitchJob = null
        cancelAllPairingState()
        clearPendingRxStreams()
        supersededEndpointIds.clear()
        transport?.stopDiscovery()

        val isStdInitiator = PairingCrypto.isInitiator(pairStore?.deviceIdHex().orEmpty(), storedPeer.peerIdHex)
        if (isStdInitiator) {
            transport?.stopAdvertising()
        } else {
            // Keep Reconnect advertising active so simultaneous Connect taps don't deadlock.
            transport?.startAdvertising(PairingCrypto.encodeReconnectEndpointInfo(storedPeer.pairKey))
        }

        onBeforeStartDuoSession()
        pendingAssistantRestore = false
        musicWasPlayingBeforeSession = systemBridge.isMusicPlaying()
        assistantWasActive = systemBridge.isAssistantActive()
        if (assistantWasActive) {
            systemBridge.stopAssistant()
        }

        isSessionRunning = true
        sessionEpoch++
        sessionTargetPeer = storedPeer
        reconnectFailureStreak = 0
        reconnectAttemptCounter = 0L
        searchingSinceMonoMs = nowMonoMs()
        lastLoggedAdvState = null
        lastLoggedDiscState = null
        lastLoggedRoleCode = 0L
        lastSampledPingLogMonoMs = 0L
        consecutiveHighRttCount = 0
        lastCongestionFlushMonoMs = 0L
        activeEndpointId = null
        linkStateMachine.reset()
        toneArbiter.reset()
        val attempt = ReconnectAttempt(
            endpointId = rider.endpointId,
            peer = storedPeer,
            localNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES),
            isInitiator = true,
            startedMonoMs = nowMonoMs(),
        )
        activeReconnectAttempt = attempt

        _state.update {
            it.copy(
                mode = IntercomMode.SEARCHING,
                standbyActive = false,
                visibleRiders = emptyList(),
                activePeerName = storedPeer.peerName,
                hasEverConnected = false,
                sessionStartedAtMonoMs = nowMonoMs(),
                linkQuality = LinkQuality.UNKNOWN,
                isMuted = false,
                peerMuted = false,
                pausedForCall = false,
                lastRttMs = null,
                authFeedback = null,
                error = null,
            )
        }
        log.event(DiagCode.INTERCOM_SESSION_START)
        startForegroundService()
        startReconnectAuthWatchdog(rider.endpointId, phase = WatchdogPhase.CONNECT_NEGOTIATION)

        val advInfo = buildStandbyEndpointInfo(acceptingNewPairs = false)
        transport?.requestConnection(advInfo, rider.endpointId) { ok ->
            if (!ok && isSessionRunning && activeReconnectAttempt?.endpointId == rider.endpointId) {
                log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, DROP_REASON_REQ_FAILED)
                handleSessionLinkDown(immediateRetry = true)
            }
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
        standbyBucketJob?.cancel()
        standbyBucketJob = null
        clearJoinerAttempt()
        val attempt = JoinerPairAttempt(
            endpointId = endpointId,
            passwordChars = password.toCharArray(),
            joinerNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES),
        )
        joinerAttempt = attempt
        _state.update { it.copy(mode = IntercomMode.AUTHENTICATING, standbyActive = false, authFeedback = "Connecting...") }

        val localInfo = buildStandbyEndpointInfo(acceptingNewPairs = false)
        transport?.requestConnection(localInfo, endpointId) { initiatedOk ->
            if (!initiatedOk && joinerAttempt?.endpointId == endpointId) {
                clearJoinerAttempt()
                _state.update {
                    it.copy(
                        mode = if (standbyRequestedByUi) IntercomMode.IDLE else IntercomMode.FINDING,
                        authFeedback = "Could not reach rider, try again",
                    )
                }
                if (standbyRequestedByUi) maybeResumeStandbyAfterDelay()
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
                        mode = if (standbyRequestedByUi) IntercomMode.IDLE else IntercomMode.FINDING,
                        authFeedback = "Pairing timed out",
                    )
                }
                if (standbyRequestedByUi) maybeResumeStandbyAfterDelay()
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
        val target = pairStore?.allStoredRiders()?.firstOrNull() ?: return
        if (st.pairedRiders.isEmpty()) {
            PairingCrypto.wipe(target.pairKey)
            return
        }
        val requireEarbuds = (_state.value.audioOutput == IntercomAudioOutput.BLUETOOTH)
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = requireEarbuds)
        if (err != null) {
            PairingCrypto.wipe(target.pairKey)
            reportError(err)
            return
        }
        delayedStopJob?.cancel()
        delayedStopJob = null
        standbyBucketJob?.cancel()
        standbyBucketJob = null
        cancelAllPairingState()
        clearPendingRxStreams()
        supersededEndpointIds.clear()
        transport?.stopDiscovery()
        transport?.stopAdvertising()
        transport?.stopAllEndpoints()

        onBeforeStartDuoSession()
        pendingAssistantRestore = false
        musicWasPlayingBeforeSession = systemBridge.isMusicPlaying()
        assistantWasActive = systemBridge.isAssistantActive()
        if (assistantWasActive) {
            systemBridge.stopAssistant()
        }

        isSessionRunning = true
        sessionEpoch++
        sessionTargetPeer = target
        reconnectFailureStreak = 0
        reconnectAttemptCounter = 0L
        searchingSinceMonoMs = nowMonoMs()
        lastLoggedAdvState = null
        lastLoggedDiscState = null
        lastLoggedRoleCode = 0L
        lastSampledPingLogMonoMs = 0L
        activeEndpointId = null
        activeReconnectAttempt = null
        linkStateMachine.reset()
        toneArbiter.reset()

        _state.update {
            it.copy(
                mode = IntercomMode.SEARCHING,
                standbyActive = false,
                visibleRiders = emptyList(),
                activePeerName = target.peerName,
                hasEverConnected = false,
                sessionStartedAtMonoMs = nowMonoMs(),
                linkQuality = LinkQuality.UNKNOWN,
                isMuted = false,
                peerMuted = false,
                pausedForCall = false,
                lastRttMs = null,
                authFeedback = null,
                error = null,
            )
        }
        log.event(DiagCode.INTERCOM_SESSION_START)
        startForegroundService()
    }

    fun onServiceForegroundReady() {
        if (!isSessionRunning) return
        sessionSetupJob?.cancel()
        sessionSetupJob = scope.launch(Dispatchers.IO) {
            var waitMs = 0
            while (isSessionRunning && systemBridge.isAssistantActive() && waitMs < 1_500) {
                delay(100L)
                waitMs += 100
            }
            if (!isSessionRunning) return@launch

            systemBridge.startCallObserver { callState ->
                onPhoneCallStateChanged(callState)
            }
            audioPipeline?.routeManager?.startWatchingHeadset(
                onLost = { onHeadsetDisconnectedDuringSession() },
                onReturned = { onHeadsetReconnectedDuringSession() },
            )
            startToneArbiterLoop()
            // Kick off reconnect search immediately instead of waiting for BT SCO acquisition.
            if (activeReconnectAttempt == null && activeEndpointId == null) {
                scheduleReconnectSearch(immediate = true)
            }

            val ready = audioPipeline?.ensurePlayoutReady() ?: true
            if (!isSessionRunning) {
                audioPipeline?.stopAll()
                return@launch
            }
            if (!ready) {
                endSession(restoreAssistant = false)
                reportError(IntercomErrorReason.AUDIO_ROUTE_FAILED)
                return@launch
            }
            audioPipeline?.resolveOutputLabel()?.let { resolved ->
                _state.update { it.copy(activeOutputLabel = resolved) }
            }
        }
    }

    fun onPhoneCallStateChanged(callState: Int) {
        if (!isSessionRunning) return
        when (callState) {
            1, 2 -> { // RINGING or OFFHOOK
                if (!_state.value.pausedForCall) {
                    _state.update { it.copy(pausedForCall = true) }
                    audioPipeline?.pauseForCall()
                    log.event(DiagCode.INTERCOM_CALL_PAUSED)
                }
            }
            0 -> { // IDLE
                if (_state.value.pausedForCall) {
                    _state.update { it.copy(pausedForCall = false) }
                    log.event(DiagCode.INTERCOM_CALL_RESUMED)
                    scope.launch(Dispatchers.IO) {
                        delay(400L)
                        if (isSessionRunning && !_state.value.pausedForCall) {
                            val ok = audioPipeline?.resumeAfterCall {
                                onAudioStreamFailure()
                            } ?: true
                            if (!ok && isSessionRunning) {
                                _state.update { it.copy(error = IntercomErrorReason.EARBUDS_NOT_CONNECTED) }
                            } else if (ok && linkStateMachine.handshakeOk) {
                                activeEndpointId?.let { ep -> scheduleTxStreamRecovery(ep) }
                            }
                        }
                    }
                }
            }
        }
    }

    fun onActivityVisibilityChanged(visible: Boolean) {
        if (visible && pendingAssistantRestore && !isSessionRunning) {
            pendingAssistantRestore = false
            systemBridge.restoreAssistant()
        }
        if (!isSessionRunning) {
            if (!visible && _state.value.standbyActive) {
                standbyBucketJob?.cancel()
                standbyBucketJob = null
                _state.update { it.copy(standbyActive = false, visibleRiders = emptyList()) }
                if (_state.value.mode == IntercomMode.IDLE) {
                    transport?.stopAdvertising()
                    transport?.stopDiscovery()
                }
            } else if (visible && standbyRequestedByUi && _state.value.mode == IntercomMode.IDLE) {
                startStandby()
            }
        }
    }

    fun endSessionWithoutAssistantRestore() {
        endSession(restoreAssistant = false)
    }

    private fun onHeadsetDisconnectedDuringSession() {
        if (!isSessionRunning || _state.value.pausedForCall) return
        val outMode = _state.value.audioOutput
        if (outMode == IntercomAudioOutput.PHONE_SPEAKER) return
        if (outMode == IntercomAudioOutput.AUTO) {
            headsetSwitchJob?.cancel()
            headsetSwitchJob = scope.launch(Dispatchers.IO) {
                delay(200L)
                if (!isSessionRunning || _state.value.pausedForCall) return@launch
                if (audioPipeline?.switchOutputModeLive(IntercomAudioOutput.AUTO) { onAudioStreamFailure() } == true) {
                    val resolved = audioPipeline.resolveOutputLabel(IntercomAudioOutput.AUTO)
                    _state.update { it.copy(activeOutputLabel = resolved, error = null) }
                }
            }
            return
        }
        audioPipeline?.pauseForCall()
        _state.update { it.copy(error = IntercomErrorReason.EARBUDS_NOT_CONNECTED) }
        log.event(DiagCode.INTERCOM_ROUTE_ERROR, Outcome.REJECTED)
    }

    private fun onHeadsetReconnectedDuringSession() {
        if (!isSessionRunning || _state.value.pausedForCall) return
        val outMode = _state.value.audioOutput
        if (outMode == IntercomAudioOutput.PHONE_SPEAKER) return
        val needsRecoverFromErr = (_state.value.error == IntercomErrorReason.EARBUDS_NOT_CONNECTED)
        val canUpgradeAutoToBt = (outMode == IntercomAudioOutput.AUTO &&
            audioPipeline?.routeManager?.currentPlayoutTarget()?.isBluetoothComm != true)
        if (!needsRecoverFromErr && !canUpgradeAutoToBt) return

        headsetSwitchJob?.cancel()
        headsetSwitchJob = scope.launch(Dispatchers.IO) {
            delay(350L)
            if (!isSessionRunning || _state.value.pausedForCall) return@launch
            val ok = if (needsRecoverFromErr) {
                audioPipeline?.resumeAfterCall { onAudioStreamFailure() } ?: true
            } else {
                audioPipeline?.switchOutputModeLive(IntercomAudioOutput.AUTO) { onAudioStreamFailure() } ?: true
            }
            if (ok && isSessionRunning) {
                val resolved = audioPipeline?.resolveOutputLabel(outMode) ?: _state.value.activeOutputLabel
                _state.update { it.copy(error = null, activeOutputLabel = resolved) }
                if (needsRecoverFromErr && linkStateMachine.handshakeOk) {
                    activeEndpointId?.let { ep -> scheduleTxStreamRecovery(ep) }
                }
            }
        }
    }

    private fun onAudioStreamFailure() {
        val ep = activeEndpointId ?: return
        if (isSessionRunning && activeEndpointId == ep && !_state.value.pausedForCall) {
            scheduleTxStreamRecovery(ep)
        }
    }

    private fun scheduleTxStreamRecovery(endpointId: String) {
        if (!isSessionRunning || activeEndpointId != endpointId || _state.value.pausedForCall) return
        txRecoveryJob?.cancel()
        txRecoveryJob = scope.launch(Dispatchers.IO) {
            delay(400L)
            if (!isSessionRunning || activeEndpointId != endpointId || _state.value.pausedForCall) return@launch
            audioPipeline?.reopenTxStream(
                sendStream = { input -> transport?.sendStream(endpointId, input) },
                onStreamError = { scheduleTxStreamRecovery(endpointId) },
            )
        }
    }

    fun toggleMute() {
        val next = !_state.value.isMuted
        _state.update { it.copy(isMuted = next) }
        audioPipeline?.setMuted(next)
        activeEndpointId?.let { ep ->
            if (linkStateMachine.handshakeOk) {
                transport?.sendBytes(ep, ControlProtocol.encode(ControlMessage.MuteState(next)))
            }
        }
        log.event(if (next) DiagCode.INTERCOM_MUTE_ON else DiagCode.INTERCOM_MUTE_OFF)
    }

    fun endSession(restoreAssistant: Boolean = true) {
        val wasRunning = isSessionRunning
        val epToNotify = if (wasRunning && linkStateMachine.handshakeOk) activeEndpointId else null

        isSessionRunning = false
        sessionEpoch++
        sessionSetupJob?.cancel()
        sessionSetupJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAuthTimeoutJob?.cancel()
        reconnectAuthTimeoutJob = null
        supervisionJob?.cancel()
        supervisionJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        toneArbiterJob?.cancel()
        toneArbiterJob = null
        txRecoveryJob?.cancel()
        txRecoveryJob = null
        headsetSwitchJob?.cancel()
        headsetSwitchJob = null
        supersededEndpointIds.clear()

        systemBridge.stopCallObserver()
        audioPipeline?.routeManager?.stopWatchingHeadset()

        toneArbiter.reset()
        linkStateMachine.reset()
        clearPendingRxStreams()
        activeEndpointId = null
        activeReconnectAttempt = null
        consecutiveHighRttCount = 0
        lastCongestionFlushMonoMs = 0L
        sessionTargetPeer?.let { PairingCrypto.wipe(it.pairKey) }
        sessionTargetPeer = null

        audioPipeline?.stopAll()
        if (epToNotify != null && transport != null) {
            transport.sendBytes(epToNotify, ControlProtocol.encode(ControlMessage.SessionEnd))
            delayedStopJob?.cancel()
            delayedStopJob = scope.launch {
                delay(90L)
                if (!isSessionRunning) {
                    transport.stopAllEndpoints()
                    maybeResumeStandbyAfterDelay()
                }
            }
        } else {
            transport?.stopAllEndpoints()
            maybeResumeStandbyAfterDelay()
        }

        _state.update {
            it.copy(
                mode = IntercomMode.IDLE,
                visibleRiders = emptyList(),
                activePeerName = null,
                hasEverConnected = false,
                sessionStartedAtMonoMs = null,
                linkQuality = LinkQuality.UNKNOWN,
                isMuted = false,
                peerMuted = false,
                pausedForCall = false,
                lastRttMs = null,
                error = null,
                activeOutputLabel = audioPipeline?.resolveOutputLabel(it.audioOutput) ?: it.activeOutputLabel,
            )
        }
        if (wasRunning) {
            log.event(DiagCode.INTERCOM_SESSION_STOP)
        }

        val shouldRestoreAssistant = restoreAssistant && assistantWasActive
        val shouldResumeMusic = musicWasPlayingBeforeSession
        assistantWasActive = false
        musicWasPlayingBeforeSession = false

        if (shouldRestoreAssistant) {
            if (systemBridge.isActivityVisible()) {
                systemBridge.restoreAssistant()
            } else {
                pendingAssistantRestore = true
            }
        }
        if (shouldResumeMusic) {
            scope.launch {
                delay(450L)
                systemBridge.resumeMusicIfNeeded()
            }
        }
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
        maybeResumeStandbyAfterDelay()
    }

    // ---- TransportListener callbacks ----

    override fun onEndpointFound(endpointId: String, endpointInfo: ByteArray) {
        val st = _state.value
        val match = matchEndpointInfo(endpointInfo)

        if (!isSessionRunning && (st.mode == IntercomMode.IDLE || st.mode == IntercomMode.FINDING || st.mode == IntercomMode.AUTHENTICATING)) {
            if (match == null) return
            val matchedPeer = match.pairedPeer
            if (matchedPeer != null) {
                val syncedName = match.displayName.takeIf { it.isNotBlank() && it != "Rider" } ?: matchedPeer.peerName
                if (syncedName != matchedPeer.peerName) {
                    pairStore?.updatePeerName(matchedPeer.peerIdHex, syncedName)
                }
                _state.update { cur ->
                    val existing = cur.visibleRiders.firstOrNull { it.endpointId == endpointId }
                    val updated = VisibleRider(
                        endpointId = endpointId,
                        displayName = syncedName,
                        pairedPeerIdHex = matchedPeer.peerIdHex,
                        acceptingNewPairs = match.acceptingNewPairs,
                        blockedUntilMs = existing?.blockedUntilMs ?: 0L,
                    )
                    cur.copy(
                        pairedRiders = pairStore?.listRiders() ?: cur.pairedRiders,
                        visibleRiders = sortNearbyRiders(cur.visibleRiders.filterNot { it.endpointId == endpointId } + updated),
                    )
                }
            } else {
                PairingCrypto.wipe(matchedPeer?.pairKey)
                if (!match.acceptingNewPairs) return
                _state.update { cur ->
                    val existing = cur.visibleRiders.firstOrNull { it.endpointId == endpointId }
                    val updated = VisibleRider(
                        endpointId = endpointId,
                        displayName = match.displayName,
                        pairedPeerIdHex = null,
                        acceptingNewPairs = true,
                        blockedUntilMs = existing?.blockedUntilMs ?: 0L,
                    )
                    cur.copy(visibleRiders = sortNearbyRiders(cur.visibleRiders.filterNot { it.endpointId == endpointId } + updated))
                }
            }
            return
        }

        if (isSessionRunning && st.mode == IntercomMode.SEARCHING && activeReconnectAttempt == null) {
            val matchedPeer = match?.pairedPeer ?: run {
                log.event(DiagCode.INTERCOM_PEER_REJECTED, Outcome.REJECTED, PEER_REJ_UNKNOWN)
                return
            }
            val targetPeer = sessionTargetPeer
            if (targetPeer != null && !targetPeer.peerIdHex.equals(matchedPeer.peerIdHex, ignoreCase = true)) {
                PairingCrypto.wipe(matchedPeer.pairKey)
                log.event(DiagCode.INTERCOM_PEER_REJECTED, Outcome.REJECTED, PEER_REJ_WRONG_TARGET)
                return
            }
            val isStdInitiator = PairingCrypto.isInitiator(pairStore?.deviceIdHex().orEmpty(), matchedPeer.peerIdHex)
            val allowInitialStandbyRetry = !st.hasEverConnected && match.isStandbyPayload
            val waitedMs = (nowMonoMs() - searchingSinceMonoMs).coerceAtLeast(0L)
            val allowFallbackDial = st.hasEverConnected && waitedMs >= RESPONDER_FALLBACK_DIAL_MS
            if (!isStdInitiator && !allowInitialStandbyRetry && !allowFallbackDial) {
                PairingCrypto.wipe(matchedPeer.pairKey)
                log.event(DiagCode.INTERCOM_PEER_REJECTED, Outcome.REJECTED, PEER_REJ_ROLE_SKIP)
                return
            }
            log.event(DiagCode.INTERCOM_PEER_FOUND, Outcome.OK, waitedMs)

            activeReconnectAttempt = ReconnectAttempt(
                endpointId = endpointId,
                peer = matchedPeer,
                localNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES),
                isInitiator = true,
                startedMonoMs = nowMonoMs(),
            )
            transport?.stopDiscovery()
            val myTokenInfo = PairingCrypto.encodeReconnectEndpointInfo(matchedPeer.pairKey)
            startReconnectAuthWatchdog(endpointId, phase = WatchdogPhase.CONNECT_NEGOTIATION)
            transport?.requestConnection(myTokenInfo, endpointId) { ok ->
                if (!ok && activeReconnectAttempt?.endpointId == endpointId) {
                    log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, DROP_REASON_REQ_FAILED)
                    handleSessionLinkDown()
                }
            }
        } else {
            PairingCrypto.wipe(match?.pairedPeer?.pairKey)
        }
    }

    override fun onEndpointLost(endpointId: String) {
        if (!isSessionRunning) {
            _state.update { st ->
                st.copy(visibleRiders = st.visibleRiders.filterNot { it.endpointId == endpointId })
            }
        }
    }

    override fun onConnectionInitiated(
        endpointId: String,
        authBind: ByteArray,
        isIncomingConnection: Boolean,
        endpointInfo: ByteArray,
    ) {
        val currentMode = _state.value.mode
        when {
            currentMode == IntercomMode.VISIBLE -> {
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
            currentMode == IntercomMode.AUTHENTICATING -> {
                val activeJoiner = joinerAttempt
                if (activeJoiner != null && activeJoiner.endpointId == endpointId) {
                    activeJoiner.authBind = authBind.copyOf()
                    transport?.acceptConnection(endpointId)
                } else {
                    transport?.rejectConnection(endpointId)
                }
            }
            isSessionRunning && currentMode == IntercomMode.SEARCHING -> {
                val existing = activeReconnectAttempt
                if (!isIncomingConnection && existing != null && existing.endpointId == endpointId) {
                    existing.authBind = authBind.copyOf()
                    linkStateMachine.onTransportConnected()
                    log.event(DiagCode.INTERCOM_CONN_INIT, Outcome.OK, 2L)
                    transport?.stopDiscovery()
                    transport?.stopAdvertising()
                    transport?.acceptConnection(endpointId)
                } else if (isIncomingConnection && activeEndpointId == null) {
                    val matched = matchEndpointInfo(endpointInfo)?.pairedPeer
                    if (matched == null) {
                        log.event(DiagCode.INTERCOM_PEER_REJECTED, Outcome.REJECTED, PEER_REJ_UNKNOWN)
                        transport?.rejectConnection(endpointId)
                        return
                    }
                    val target = sessionTargetPeer
                    if (target != null && !target.peerIdHex.equals(matched.peerIdHex, ignoreCase = true)) {
                        PairingCrypto.wipe(matched.pairKey)
                        log.event(DiagCode.INTERCOM_PEER_REJECTED, Outcome.REJECTED, PEER_REJ_WRONG_TARGET)
                        transport?.rejectConnection(endpointId)
                        return
                    }
                    // Simultaneous-tap glare tie-breaker: smaller deviceId keeps initiator role.
                    if (existing != null) {
                        val weHavePriority = PairingCrypto.isInitiator(pairStore?.deviceIdHex().orEmpty(), matched.peerIdHex)
                        if (weHavePriority) {
                            PairingCrypto.wipe(matched.pairKey)
                            transport?.rejectConnection(endpointId)
                            return
                        }
                        if (existing.endpointId != endpointId) {
                            supersededEndpointIds.add(existing.endpointId)
                            transport?.disconnectFromEndpoint(existing.endpointId)
                        }
                    }
                    val respAttempt = ReconnectAttempt(
                        endpointId = endpointId,
                        peer = matched,
                        localNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES),
                        isInitiator = false,
                        authBind = authBind.copyOf(),
                        startedMonoMs = nowMonoMs(),
                    )
                    activeReconnectAttempt = respAttempt
                    linkStateMachine.onTransportConnected()
                    log.event(DiagCode.INTERCOM_CONN_INIT, Outcome.OK, 1L)
                    startReconnectAuthWatchdog(endpointId, phase = WatchdogPhase.CONNECT_NEGOTIATION)
                    transport?.stopDiscovery()
                    transport?.stopAdvertising()
                    transport?.acceptConnection(endpointId)
                } else {
                    log.event(DiagCode.INTERCOM_PEER_REJECTED, Outcome.REJECTED, PEER_REJ_BUSY)
                    transport?.rejectConnection(endpointId)
                }
            }
            !isSessionRunning && currentMode == IntercomMode.IDLE && isIncomingConnection -> {
                if (!systemBridge.isActivityVisible()) {
                    // Android 14/15 forbids starting a microphone FGS from background/locked screen.
                    log.event(DiagCode.INTERCOM_PEER_REJECTED, Outcome.REJECTED, PEER_REJ_BG_BLOCKED)
                    transport?.rejectConnection(endpointId)
                    return
                }
                val matched = matchEndpointInfo(endpointInfo)?.pairedPeer
                if (matched == null) {
                    transport?.rejectConnection(endpointId)
                    return
                }
                val requireEarbuds = (_state.value.audioOutput == IntercomAudioOutput.BLUETOOTH)
                val err = preconditionsProvider().firstBlockingError(requireEarbuds = requireEarbuds)
                if (err != null) {
                    val peerLabel = matched.peerName
                    PairingCrypto.wipe(matched.pairKey)
                    log.event(DiagCode.INTERCOM_PEER_REJECTED, Outcome.REJECTED, PEER_REJ_PRECOND)
                    transport?.rejectConnection(endpointId)
                    _state.update {
                        it.copy(authFeedback = "$peerLabel tried to connect — ${err.message}")
                    }
                    return
                }
                onBeforeStartDuoSession()
                delayedStopJob?.cancel()
                delayedStopJob = null
                standbyBucketJob?.cancel()
                standbyBucketJob = null
                cancelAllPairingState()
                clearPendingRxStreams()

                pendingAssistantRestore = false
                musicWasPlayingBeforeSession = systemBridge.isMusicPlaying()
                assistantWasActive = systemBridge.isAssistantActive()
                if (assistantWasActive) {
                    systemBridge.stopAssistant()
                }

                isSessionRunning = true
                sessionEpoch++
                sessionTargetPeer = matched
                reconnectFailureStreak = 0
                reconnectAttemptCounter = 0L
                searchingSinceMonoMs = nowMonoMs()
                lastLoggedAdvState = null
                lastLoggedDiscState = null
                lastLoggedRoleCode = 0L
                lastSampledPingLogMonoMs = 0L
                activeEndpointId = null
                linkStateMachine.reset()
                toneArbiter.reset()
                activeReconnectAttempt = ReconnectAttempt(
                    endpointId = endpointId,
                    peer = matched,
                    localNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES),
                    isInitiator = false,
                    authBind = authBind.copyOf(),
                    startedMonoMs = nowMonoMs(),
                )
                linkStateMachine.onTransportConnected()

                _state.update {
                    it.copy(
                        mode = IntercomMode.SEARCHING,
                        standbyActive = false,
                        visibleRiders = emptyList(),
                        activePeerName = matched.peerName,
                        hasEverConnected = false,
                        sessionStartedAtMonoMs = nowMonoMs(),
                        linkQuality = LinkQuality.UNKNOWN,
                        isMuted = false,
                        peerMuted = false,
                        pausedForCall = false,
                        lastRttMs = null,
                        authFeedback = null,
                        error = null,
                    )
                }
                log.event(DiagCode.INTERCOM_SESSION_START)
                startForegroundService()
                startReconnectAuthWatchdog(endpointId, phase = WatchdogPhase.CONNECT_NEGOTIATION)
                transport?.stopDiscovery()
                transport?.stopAdvertising()
                transport?.acceptConnection(endpointId)
            }
            else -> {
                transport?.rejectConnection(endpointId)
            }
        }
    }

    override fun onConnectionResultWithCode(endpointId: String, success: Boolean, statusCode: Int) {
        if (isSessionRunning && activeReconnectAttempt?.endpointId == endpointId) {
            log.event(
                DiagCode.INTERCOM_CONN_RESULT,
                if (success) Outcome.OK else Outcome.REJECTED,
                statusCode.toLong().coerceAtLeast(0L),
            )
        }
        onConnectionResult(endpointId, success)
    }

    override fun onAdvertisingResult(ok: Boolean, statusCode: Int) {
        if (!isSessionRunning) return
        if (ok) {
            if (lastLoggedAdvState != true) {
                lastLoggedAdvState = true
                log.event(DiagCode.INTERCOM_ADV_START, Outcome.OK, statusCode.toLong().coerceAtLeast(0L))
            }
        } else {
            lastLoggedAdvState = false
            log.event(DiagCode.INTERCOM_ADV_FAIL, Outcome.ERROR, statusCode.toLong().coerceAtLeast(0L))
        }
    }

    override fun onDiscoveryResult(ok: Boolean, statusCode: Int) {
        if (!isSessionRunning) return
        if (ok) {
            if (lastLoggedDiscState != true) {
                lastLoggedDiscState = true
                log.event(DiagCode.INTERCOM_DISC_START, Outcome.OK, statusCode.toLong().coerceAtLeast(0L))
            }
        } else {
            lastLoggedDiscState = false
            log.event(DiagCode.INTERCOM_DISC_FAIL, Outcome.ERROR, statusCode.toLong().coerceAtLeast(0L))
        }
    }

    override fun onRequestConnectionResult(endpointId: String, ok: Boolean, statusCode: Int) {
        if (!ok && isSessionRunning && activeReconnectAttempt?.endpointId == endpointId) {
            log.event(DiagCode.INTERCOM_CONN_REQ_FAIL, Outcome.ERROR, statusCode.toLong().coerceAtLeast(0L))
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
                        mode = if (standbyRequestedByUi) IntercomMode.IDLE else IntercomMode.FINDING,
                        authFeedback = "Connection failed, try again",
                    )
                }
                if (standbyRequestedByUi) maybeResumeStandbyAfterDelay()
            } else {
                _state.update { it.copy(authFeedback = "Verifying password...") }
            }
            return
        }

        if (supersededEndpointIds.remove(endpointId)) return
        val rec = activeReconnectAttempt
        if (isSessionRunning && rec != null && rec.endpointId == endpointId) {
            if (!success) {
                log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, DROP_REASON_CONN_RESULT_FAIL)
                val immediate = !_state.value.hasEverConnected && reconnectFailureStreak == 0
                handleSessionLinkDown(immediateRetry = immediate)
                return
            }
            // Transport connected! Restart watchdog specifically for the cryptographic handshake phase.
            startReconnectAuthWatchdog(endpointId, phase = WatchdogPhase.AUTH_HANDSHAKE)
            // Mark activeEndpointId immediately so early RX streams can be buffered cleanly until handshakeOk.
            activeEndpointId = endpointId
            if (!rec.isInitiator) {
                val store = pairStore ?: return
                val challenge = ControlMessage.HelloChallenge(
                    isReconnect = true,
                    senderId = store.deviceIdBytes(),
                    senderName = _state.value.displayName,
                    nonce = rec.localNonce,
                    salt = ByteArray(0),
                )
                transport?.sendBytes(endpointId, ControlProtocol.encode(challenge))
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
                    mode = if (standbyRequestedByUi) IntercomMode.IDLE else IntercomMode.FINDING,
                    authFeedback = "Disconnected during pairing",
                )
            }
            if (standbyRequestedByUi) maybeResumeStandbyAfterDelay()
            return
        }

        if (supersededEndpointIds.remove(endpointId)) return
        if (isSessionRunning && (activeEndpointId == endpointId || activeReconnectAttempt?.endpointId == endpointId)) {
            log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, DROP_REASON_DISCONNECTED)
            if (linkStateMachine.onTransportDisconnected()) {
                onLinkLostTransition()
            }
            handleSessionLinkDown()
        }
    }

    override fun onBandwidthChanged(endpointId: String, quality: LinkQuality) {
        if (isSessionRunning && (endpointId == activeEndpointId || endpointId == activeReconnectAttempt?.endpointId)) {
            val prev = _state.value.linkQuality
            _state.update { it.copy(linkQuality = quality) }
            if (prev != quality) {
                log.event(DiagCode.INTERCOM_BW_CHANGED, Outcome.OK, quality.ordinal.toLong())
            }
        }
    }

    override fun onBytesReceived(endpointId: String, bytes: ByteArray) {
        val msg = ControlProtocol.decode(bytes) ?: return
        when (msg) {
            is ControlMessage.HelloChallenge -> {
                if (msg.isReconnect) handleReconnectChallenge(endpointId, msg)
                else handleHelloChallenge(endpointId, msg)
            }
            is ControlMessage.ProofJ -> {
                if (msg.isReconnect) handleReconnectProofJ(endpointId, msg)
                else handleProofJ(endpointId, msg)
            }
            is ControlMessage.ProofH -> {
                if (msg.isReconnect) handleReconnectProofH(endpointId, msg)
                else handleProofH(endpointId, msg)
            }
            is ControlMessage.Reject -> {
                if (isSessionRunning && activeReconnectAttempt?.endpointId == endpointId) {
                    log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, DROP_REASON_REMOTE_REJECT)
                    handleSessionLinkDown()
                } else {
                    handleReject(endpointId, msg)
                }
            }
            is ControlMessage.Heartbeat -> {
                if (isSessionRunning && endpointId == activeEndpointId) {
                    _state.update { it.copy(peerMuted = msg.muted) }
                    val becameUp = linkStateMachine.onHeartbeatReceived(nowMonoMs())
                    if (becameUp) {
                        onLinkUpTransition()
                    }
                }
            }
            is ControlMessage.Ping -> {
                if (isSessionRunning && endpointId == activeEndpointId) {
                    linkStateMachine.onControlTrafficReceived(nowMonoMs())
                    val pong = ControlMessage.Pong(msg.seq, msg.sentMonoMs)
                    transport?.sendBytes(endpointId, ControlProtocol.encode(pong))
                }
            }
            is ControlMessage.Pong -> {
                if (isSessionRunning && endpointId == activeEndpointId) {
                    linkStateMachine.onControlTrafficReceived(nowMonoMs())
                    val now = nowMonoMs()
                    val rtt = (now - msg.echoMonoMs).coerceAtLeast(0L)
                    _state.update { it.copy(lastRttMs = rtt) }
                    // Compact telemetry: log immediately on abnormal RTT (>=250ms), else sample once per 60s.
                    val isHighRtt = rtt >= ABNORMAL_RTT_LOG_MS
                    if (isHighRtt || now - lastSampledPingLogMonoMs >= PING_SAMPLE_INTERVAL_MS) {
                        lastSampledPingLogMonoMs = now
                        log.event(DiagCode.INTERCOM_PING_RTT, Outcome.OK, rtt)
                    }

                    if (rtt > SEVERE_RTT_THRESHOLD_MS) {
                        consecutiveHighRttCount++
                        if (consecutiveHighRttCount >= SEVERE_RTT_CONSECUTIVE_LIMIT) {
                            consecutiveHighRttCount = 0
                            log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, DROP_REASON_HIGH_RTT)
                            onLinkLostTransition()
                            handleSessionLinkDown()
                        }
                    } else {
                        consecutiveHighRttCount = 0
                        if (rtt > CONGESTION_FLUSH_RTT_MS &&
                            now - lastCongestionFlushMonoMs >= CONGESTION_FLUSH_COOLDOWN_MS &&
                            !_state.value.pausedForCall
                        ) {
                            lastCongestionFlushMonoMs = now
                            scheduleTxStreamRecovery(endpointId)
                        }
                    }
                }
            }
            is ControlMessage.MuteState -> {
                if (isSessionRunning && endpointId == activeEndpointId) {
                    linkStateMachine.onControlTrafficReceived(nowMonoMs())
                    _state.update { it.copy(peerMuted = msg.muted) }
                }
            }
            ControlMessage.SessionEnd -> {
                if (isSessionRunning && endpointId == activeEndpointId) {
                    val peerLabel = _state.value.activePeerName ?: "Rider"
                    _state.update { it.copy(authFeedback = "$peerLabel ended session") }
                    activeEndpointId = null // Avoid echoing SessionEnd back over closing link.
                    endSession(restoreAssistant = true)
                }
            }
        }
    }

    override fun onStreamReceived(endpointId: String, stream: InputStream) {
        if (!isSessionRunning || (endpointId != activeEndpointId && activeReconnectAttempt?.endpointId != endpointId)) {
            runCatching { stream.close() }
            return
        }
        if (endpointId != activeEndpointId || !linkStateMachine.handshakeOk) {
            // Nearby can deliver STREAM slightly before ProofH finishes verifying: hold cleanly instead of closing.
            pendingRxStreams.put(endpointId, stream)?.let { stale -> runCatching { stale.close() } }
            return
        }
        attachRxStream(endpointId, stream)
    }

    private fun attachRxStream(endpointId: String, stream: InputStream) {
        audioPipeline?.startRxStream(
            input = stream,
            onPeerMutedChanged = { muted -> _state.update { it.copy(peerMuted = muted) } },
            onStreamEnded = {
                // Transient stream EOF during Wi-Fi upgrade or remote TX restart must NOT tear down the link;
                // peer will reopen TX stream or Heartbeat timeout / onDisconnected will detect real link loss.
            },
        )
    }

    override fun onTxStreamFailed(endpointId: String) {
        if (isSessionRunning && activeEndpointId == endpointId && !_state.value.pausedForCall) {
            scheduleTxStreamRecovery(endpointId)
        }
    }

    override fun onSendFailed(endpointId: String) {
        if (isSessionRunning && (activeEndpointId == endpointId || activeReconnectAttempt?.endpointId == endpointId)) {
            log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, DROP_REASON_SEND_FAILED)
            if (linkStateMachine.onTransportDisconnected()) {
                onLinkLostTransition()
            }
            handleSessionLinkDown()
        }
    }

    // ---- Session Supervision & Audio Helpers ----

    private fun startToneArbiterLoop() {
        toneArbiterJob?.cancel()
        toneArbiterJob = scope.launch {
            while (isSessionRunning) {
                delay(500L)
                if (!isSessionRunning) break
                if (linkStateMachine.evaluateTimeout(nowMonoMs())) {
                    log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, DROP_REASON_HB_TIMEOUT)
                    onLinkLostTransition()
                    handleSessionLinkDown()
                } else if (linkStateMachine.isStalledBeforeUp(nowMonoMs())) {
                    log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, DROP_REASON_STALLED_PRE_UP)
                    handleSessionLinkDown()
                }
                deliverDueTone()
            }
        }
    }

    private fun deliverDueTone() {
        if (!isSessionRunning || _state.value.pausedForCall) return
        val tone = toneArbiter.evaluate(nowMonoMs()) ?: return
        audioPipeline?.enqueueLocalTone(tone)
        when (tone) {
            IntercomTone.CONNECT -> log.event(DiagCode.INTERCOM_TONE_CONNECT)
            IntercomTone.DISCONNECT -> log.event(DiagCode.INTERCOM_TONE_DISCONNECT)
            IntercomTone.RECONNECT_PULSE -> Unit
        }
    }

    private fun onLinkUpTransition() {
        reconnectFailureStreak = 0
        reconnectAttemptCounter = 0L
        lastLoggedAdvState = null
        lastLoggedDiscState = null
        consecutiveHighRttCount = 0
        log.event(DiagCode.INTERCOM_LINK_UP)
        _state.update {
            it.copy(
                mode = IntercomMode.CONNECTED,
                hasEverConnected = true,
                activePeerName = activeReconnectAttempt?.peer?.peerName ?: it.activePeerName,
            )
        }
        toneArbiter.onLinkState(true)
        deliverDueTone()
    }

    private fun onLinkLostTransition() {
        log.event(DiagCode.INTERCOM_LINK_DOWN, Outcome.REJECTED)
        toneArbiter.onLinkState(false)
        deliverDueTone()
    }

    private fun startSupervisionAndStreams(endpointId: String) {
        // Cancel any stale IO stream cleanup from a prior drop before opening new live streams.
        sessionEpoch++
        reconnectAuthTimeoutJob?.cancel()
        reconnectAuthTimeoutJob = null
        activeEndpointId = endpointId
        supervisionJob?.cancel()
        heartbeatJob?.cancel()

        // Start Heartbeat/Ping loop immediately on IO so link goes UP smoothly.
        heartbeatJob = scope.launch(Dispatchers.IO) {
            var hbSeq = 0
            var pingSeq = 0
            var lastPingAt = nowMonoMs()
            while (isSessionRunning && activeEndpointId == endpointId) {
                val muted = _state.value.isMuted
                transport?.sendBytes(endpointId, ControlProtocol.encode(ControlMessage.Heartbeat(hbSeq++, muted)))
                val now = nowMonoMs()
                if (now - lastPingAt >= LinkStateMachine.PING_INTERVAL_MS) {
                    lastPingAt = now
                    transport?.sendBytes(endpointId, ControlProtocol.encode(ControlMessage.Ping(pingSeq++, now)))
                }
                delay(LinkStateMachine.HEARTBEAT_INTERVAL_MS)
            }
        }

        // Ensure BT SCO route & playout engine are ready BEFORE opening CaptureEngine AudioRecord.
        supervisionJob = scope.launch(Dispatchers.IO) {
            val ready = audioPipeline?.ensurePlayoutReady() ?: true
            if (!isSessionRunning || activeEndpointId != endpointId) return@launch
            if (!ready) {
                endSession(restoreAssistant = false)
                reportError(IntercomErrorReason.AUDIO_ROUTE_FAILED)
                return@launch
            }

            pendingRxStreams.remove(endpointId)?.let { buffered ->
                attachRxStream(endpointId, buffered)
            }

            audioPipeline?.setMuted(_state.value.isMuted)
            audioPipeline?.startTxStream(
                sendStream = { input -> transport?.sendStream(endpointId, input) },
                onStreamError = { scheduleTxStreamRecovery(endpointId) },
            )
        }
    }

    private fun handleSessionLinkDown(immediateRetry: Boolean = false) {
        if (!isSessionRunning) return
        val epoch = ++sessionEpoch
        reconnectAuthTimeoutJob?.cancel()
        reconnectAuthTimeoutJob = null
        supervisionJob?.cancel()
        supervisionJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
        txRecoveryJob?.cancel()
        txRecoveryJob = null
        supersededEndpointIds.clear()
        clearPendingRxStreams()
        activeEndpointId = null
        activeReconnectAttempt = null
        consecutiveHighRttCount = 0
        lastCongestionFlushMonoMs = 0L
        searchingSinceMonoMs = nowMonoMs()
        lastLoggedAdvState = null
        lastLoggedDiscState = null
        linkStateMachine.reset()
        // Move blocking rxThread.join(500ms) off the Main thread so reconnect never stalls.
        scope.launch(Dispatchers.IO) {
            if (isSessionRunning && sessionEpoch == epoch) {
                audioPipeline?.stopStreamsKeepPlayout()
            }
        }
        transport?.stopAllEndpoints()

        val peerName = sessionTargetPeer?.peerName ?: pairStore?.listRiders()?.firstOrNull()?.peerName ?: _state.value.activePeerName
        _state.update {
            it.copy(
                mode = IntercomMode.SEARCHING,
                activePeerName = peerName,
                linkQuality = LinkQuality.UNKNOWN,
                peerMuted = false,
                lastRttMs = null,
            )
        }
        scheduleReconnectSearch(immediate = immediateRetry)
    }

    private fun startReconnectAuthWatchdog(
        endpointId: String,
        phase: WatchdogPhase = WatchdogPhase.CONNECT_NEGOTIATION,
    ) {
        reconnectAuthTimeoutJob?.cancel()
        val timeoutMs = when (phase) {
            WatchdogPhase.CONNECT_NEGOTIATION -> connectNegotiationTimeoutMs
            WatchdogPhase.AUTH_HANDSHAKE -> authHandshakeTimeoutMs
        }
        reconnectAuthTimeoutJob = scope.launch {
            delay(timeoutMs)
            val attempt = activeReconnectAttempt
            if (isSessionRunning && !linkStateMachine.handshakeOk && attempt?.endpointId == endpointId) {
                val elapsed = (nowMonoMs() - attempt.startedMonoMs).coerceAtLeast(0L)
                log.event(DiagCode.INTERCOM_AUTH_TIMEOUT, Outcome.REJECTED, elapsed)
                val immediate = !_state.value.hasEverConnected && reconnectFailureStreak == 0
                handleSessionLinkDown(immediateRetry = immediate)
            }
        }
    }

    private fun scheduleReconnectSearch(immediate: Boolean) {
        if (!isSessionRunning) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            if (!immediate) {
                val backoffMs = backoffMillisForAttempt(reconnectFailureStreak)
                reconnectFailureStreak++
                val attemptNo = ++reconnectAttemptCounter
                if (shouldLogReconnectAttempt(attemptNo)) {
                    log.event(DiagCode.INTERCOM_RECONNECT_ATTEMPT, Outcome.OK, attemptNo)
                }
                delay(backoffMs)
            } else {
                // Brief yield after stopAllEndpoints() if restarting.
                delay(150L)
            }
            if (!isSessionRunning || (activeEndpointId != null && linkStateMachine.handshakeOk)) return@launch

            val store = pairStore ?: return@launch
            val peer = sessionTargetPeer ?: store.allStoredRiders().firstOrNull() ?: return@launch
            val isInit = PairingCrypto.isInitiator(store.deviceIdHex(), peer.peerIdHex)
            val roleCode = if (isInit) ROLE_INITIATOR else ROLE_RESPONDER
            if (lastLoggedRoleCode != roleCode) {
                lastLoggedRoleCode = roleCode
                log.event(DiagCode.INTERCOM_RECONNECT_ROLE, Outcome.OK, roleCode)
            }

            if (isInit) {
                // Continuous discovery refreshed gently every 45s (avoids Android BLE 5-scan/30s throttle).
                // On failure, await async callback accurately and retry in 1.5s.
                while (isSessionRunning && _state.value.mode == IntercomMode.SEARCHING && activeReconnectAttempt == null) {
                    val discOk = startDiscoveryAwait()
                    val waitMs = if (discOk) DISCOVERY_REFRESH_MS else RADIO_RETRY_MS
                    delay(waitMs)
                }
            } else {
                // Responder: keep advertising refreshed every 60s (or bucket change / failure),
                // AND keep gentle discovery active so either side can recover if one radio stalls.
                var currentBucket = Math.floorDiv(System.currentTimeMillis(), PairingCrypto.RECONNECT_BUCKET_MS)
                var lastDiscAtMs = 0L
                while (isSessionRunning && _state.value.mode == IntercomMode.SEARCHING && activeReconnectAttempt == null) {
                    val advOk = startAdvertisingAwait(PairingCrypto.encodeReconnectEndpointInfo(peer.pairKey))
                    val nowMono = nowMonoMs()
            val needDiscRefresh = lastDiscAtMs == 0L || (nowMono - lastDiscAtMs) >= DISCOVERY_REFRESH_MS
            val discOk = if (needDiscRefresh) {
                lastDiscAtMs = nowMono
                val ok = startDiscoveryAwait()
                if (!ok) lastDiscAtMs = 0L
                ok
            } else {
                true
            }
                    val waitMs = if (!advOk || !discOk) RADIO_RETRY_MS else ADVERTISING_REFRESH_MS
                    delay(waitMs)
                    if (!isSessionRunning || activeReconnectAttempt != null || _state.value.mode != IntercomMode.SEARCHING) break
                    val nextBucket = Math.floorDiv(System.currentTimeMillis(), PairingCrypto.RECONNECT_BUCKET_MS)
                    if (nextBucket != currentBucket) {
                        currentBucket = nextBucket
                    }
                }
            }
        }
    }

    private suspend fun startAdvertisingAwait(info: ByteArray): Boolean {
        val tr = transport ?: return false
        val deferred = CompletableDeferred<Boolean>()
        tr.startAdvertising(info) { ok -> deferred.complete(ok) }
        return withTimeoutOrNull(RADIO_CALLBACK_TIMEOUT_MS) { deferred.await() } ?: false
    }

    private suspend fun startDiscoveryAwait(): Boolean {
        val tr = transport ?: return false
        val deferred = CompletableDeferred<Boolean>()
        tr.startDiscovery { ok -> deferred.complete(ok) }
        return withTimeoutOrNull(RADIO_CALLBACK_TIMEOUT_MS) { deferred.await() } ?: false
    }

    private fun maybeResumeStandbyAfterDelay() {
        if (!standbyRequestedByUi || isSessionRunning) return
        standbyBucketJob?.cancel()
        standbyBucketJob = scope.launch {
            delay(500L)
            if (standbyRequestedByUi && !isSessionRunning && _state.value.mode == IntercomMode.IDLE) {
                startStandby()
            }
        }
    }

    private fun buildStandbyEndpointInfo(acceptingNewPairs: Boolean): ByteArray {
        val riders = pairStore?.allStoredRiders().orEmpty()
        return try {
            val keys = riders.take(PairingCrypto.MAX_ADVERTISED_TOKENS).map { it.pairKey }
            PairingCrypto.encodeStandbyEndpointInfo(
                displayName = _state.value.displayName,
                pairKeys = keys,
                acceptingNewPairs = acceptingNewPairs,
            )
        } finally {
            for (r in riders) PairingCrypto.wipe(r.pairKey)
        }
    }

    private data class EndpointMatch(
        val displayName: String,
        val acceptingNewPairs: Boolean,
        val pairedPeer: StoredPairedRider?,
        val isStandbyPayload: Boolean = false,
    )

    private fun matchEndpointInfo(endpointInfo: ByteArray): EndpointMatch? {
        return when (val decoded = PairingCrypto.decodeEndpointInfo(endpointInfo)) {
            is EndpointAdvertisingPayload.Standby -> {
                val peer = findPeerByAnyToken(decoded.tokens)
                EndpointMatch(
                    displayName = decoded.displayName,
                    acceptingNewPairs = decoded.acceptingNewPairs,
                    pairedPeer = peer,
                    isStandbyPayload = true,
                )
            }
            is EndpointAdvertisingPayload.Visible -> EndpointMatch(
                displayName = decoded.displayName,
                acceptingNewPairs = true,
                pairedPeer = null,
            )
            is EndpointAdvertisingPayload.Reconnect -> {
                val peer = findPeerByToken(decoded.token)
                EndpointMatch(
                    displayName = peer?.peerName ?: "Rider",
                    acceptingNewPairs = false,
                    pairedPeer = peer,
                )
            }
            null -> null
        }
    }

    private fun findPeerByToken(token: ByteArray): StoredPairedRider? =
        findPeerByAnyToken(listOf(token))

    private fun findPeerByAnyToken(tokens: List<ByteArray>): StoredPairedRider? {
        if (tokens.isEmpty()) return null
        val store = pairStore ?: return null
        val now = System.currentTimeMillis()
        val all = store.allStoredRiders()
        var match: StoredPairedRider? = null
        for (rider in all) {
            if (match == null && tokens.any { tok -> PairingCrypto.matchesAdvToken(rider.pairKey, tok, now) }) {
                match = rider
            } else {
                PairingCrypto.wipe(rider.pairKey)
            }
        }
        return match
    }

    private fun sortNearbyRiders(riders: List<VisibleRider>): List<VisibleRider> =
        riders.sortedWith(compareByDescending<VisibleRider> { it.isPaired }.thenBy { it.displayName.lowercase() })

    private fun handleReconnectChallenge(endpointId: String, msg: ControlMessage.HelloChallenge) {
        val attempt = activeReconnectAttempt ?: return
        val store = pairStore ?: return
        if (attempt.endpointId != endpointId || !attempt.isInitiator || !isSessionRunning) return
        val peerIdHex = PairingCrypto.bytesToHex(msg.senderId)
        val storedPeer = store.getRider(peerIdHex)
        if (storedPeer == null) {
            transport?.sendBytes(endpointId, ControlProtocol.encode(ControlMessage.Reject(RejectReason.UNKNOWN_PEER)))
            handleSessionLinkDown()
            return
        }
        try {
            attempt.remoteNonce = msg.nonce.copyOf()
            attempt.remoteName = msg.senderName.trim().take(16)
            val proofInit = PairingCrypto.computeReconnectProofInit(
                pairKey = storedPeer.pairKey,
                initId = store.deviceIdBytes(),
                respId = msg.senderId,
                initNonce = attempt.localNonce,
                respNonce = msg.nonce,
                authBind = attempt.authBind,
            )
            val out = ControlMessage.ProofJ(
                isReconnect = true,
                senderId = store.deviceIdBytes(),
                senderName = _state.value.displayName,
                nonce = attempt.localNonce,
                mac = proofInit,
            )
            transport?.sendBytes(endpointId, ControlProtocol.encode(out))
        } finally {
            PairingCrypto.wipe(storedPeer.pairKey)
        }
    }

    private fun handleReconnectProofJ(endpointId: String, msg: ControlMessage.ProofJ) {
        val attempt = activeReconnectAttempt ?: return
        val store = pairStore ?: return
        if (attempt.endpointId != endpointId || attempt.isInitiator || !isSessionRunning) return
        val peerIdHex = PairingCrypto.bytesToHex(msg.senderId)
        val storedPeer = store.getRider(peerIdHex)
        if (storedPeer == null) {
            transport?.sendBytes(endpointId, ControlProtocol.encode(ControlMessage.Reject(RejectReason.UNKNOWN_PEER)))
            handleSessionLinkDown()
            return
        }
        try {
            val expectedInit = PairingCrypto.computeReconnectProofInit(
                pairKey = storedPeer.pairKey,
                initId = msg.senderId,
                respId = store.deviceIdBytes(),
                initNonce = msg.nonce,
                respNonce = attempt.localNonce,
                authBind = attempt.authBind,
            )
            if (!PairingCrypto.constantTimeEquals(expectedInit, msg.mac)) {
                log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, DROP_REASON_BAD_PROOF)
                transport?.sendBytes(endpointId, ControlProtocol.encode(ControlMessage.Reject(RejectReason.BAD_PROOF)))
                handleSessionLinkDown()
                return
            }
            val proofResp = PairingCrypto.computeReconnectProofResp(
                pairKey = storedPeer.pairKey,
                respId = store.deviceIdBytes(),
                initId = msg.senderId,
                respNonce = attempt.localNonce,
                initNonce = msg.nonce,
                authBind = attempt.authBind,
            )
            transport?.sendBytes(endpointId, ControlProtocol.encode(ControlMessage.ProofH(true, proofResp)))
            val cleanPeerName = msg.senderName.trim().take(16)
            if (cleanPeerName.isNotEmpty()) {
                store.updatePeerName(peerIdHex, cleanPeerName)
                _state.update { s ->
                    s.copy(pairedRiders = store.listRiders(), activePeerName = cleanPeerName)
                }
            }
            transport?.stopAdvertising()
            val hsElapsed = (nowMonoMs() - attempt.startedMonoMs).coerceAtLeast(0L)
            log.event(DiagCode.INTERCOM_HANDSHAKE_OK, Outcome.OK, hsElapsed)
            linkStateMachine.onHandshakeVerified(nowMonoMs())
            startSupervisionAndStreams(endpointId)
        } finally {
            PairingCrypto.wipe(storedPeer.pairKey)
        }
    }

    private fun handleReconnectProofH(endpointId: String, msg: ControlMessage.ProofH) {
        val attempt = activeReconnectAttempt ?: return
        val store = pairStore ?: return
        if (attempt.endpointId != endpointId || !attempt.isInitiator || !isSessionRunning) return
        val respNonce = attempt.remoteNonce ?: return
        val storedPeer = store.getRider(attempt.peer.peerIdHex) ?: return
        try {
            val expectedResp = PairingCrypto.computeReconnectProofResp(
                pairKey = storedPeer.pairKey,
                respId = PairingCrypto.hexToBytes(storedPeer.peerIdHex),
                initId = store.deviceIdBytes(),
                respNonce = respNonce,
                initNonce = attempt.localNonce,
                authBind = attempt.authBind,
            )
            if (!PairingCrypto.constantTimeEquals(expectedResp, msg.mac)) {
                log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, DROP_REASON_BAD_PROOF)
                handleSessionLinkDown()
                return
            }
            val cleanPeerName = attempt.remoteName?.trim()?.take(16).orEmpty()
            if (cleanPeerName.isNotEmpty()) {
                store.updatePeerName(attempt.peer.peerIdHex, cleanPeerName)
                _state.update { s ->
                    s.copy(pairedRiders = store.listRiders(), activePeerName = cleanPeerName)
                }
            }
            val hsElapsed = (nowMonoMs() - attempt.startedMonoMs).coerceAtLeast(0L)
            log.event(DiagCode.INTERCOM_HANDSHAKE_OK, Outcome.OK, hsElapsed)
            linkStateMachine.onHandshakeVerified(nowMonoMs())
            startSupervisionAndStreams(endpointId)
        } finally {
            PairingCrypto.wipe(storedPeer.pairKey)
        }
    }

    // ---- First-Pair Handshake Handlers ----

    private fun handleHelloChallenge(endpointId: String, msg: ControlMessage.HelloChallenge) {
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
                        authFeedback = "Synced with $peerName — tap Connect anytime",
                    )
                }
                scope.launch {
                    delay(250L)
                    transport?.stopAllEndpoints()
                    maybeResumeStandbyAfterDelay()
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
                maybeResumeStandbyAfterDelay()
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
                authFeedback = "Synced with $peerName — tap Connect anytime",
            )
        }
        scope.launch {
            delay(200L)
            transport?.stopAllEndpoints()
            maybeResumeStandbyAfterDelay()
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
        _state.update {
            it.copy(
                mode = if (standbyRequestedByUi) IntercomMode.IDLE else IntercomMode.FINDING,
                authFeedback = feedback,
            )
        }
        transport?.disconnectFromEndpoint(endpointId)
        if (standbyRequestedByUi) maybeResumeStandbyAfterDelay()
    }

    private fun failJoiner(endpointId: String, feedback: String) {
        clearJoinerAttempt()
        transport?.disconnectFromEndpoint(endpointId)
        _state.update {
            it.copy(
                mode = if (standbyRequestedByUi) IntercomMode.IDLE else IntercomMode.FINDING,
                authFeedback = feedback,
            )
        }
        if (standbyRequestedByUi) maybeResumeStandbyAfterDelay()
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

    private fun clearPendingRxStreams() {
        val it = pendingRxStreams.values.iterator()
        while (it.hasNext()) {
            runCatching { it.next().close() }
            it.remove()
        }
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
        _state.update { it.copy(mode = IntercomMode.ERROR, standbyActive = false, error = reason) }
        log.event(DiagCode.INTERCOM_ERROR, Outcome.REJECTED)
    }

    companion object {
        const val CONNECT_NEGOTIATION_TIMEOUT_MS = 18_000L
        const val AUTH_HANDSHAKE_TIMEOUT_MS = 8_000L
        const val DISCOVERY_REFRESH_MS = 45_000L
        const val ADVERTISING_REFRESH_MS = 60_000L
        const val RADIO_RETRY_MS = 1_500L
        const val RADIO_CALLBACK_TIMEOUT_MS = 3_000L
        const val RESPONDER_FALLBACK_DIAL_MS = 20_000L
        const val ABNORMAL_RTT_LOG_MS = 250L
        const val PING_SAMPLE_INTERVAL_MS = 60_000L

        const val ROLE_INITIATOR = 1L
        const val ROLE_RESPONDER = 2L

        const val PEER_REJ_UNKNOWN = 1L
        const val PEER_REJ_WRONG_TARGET = 2L
        const val PEER_REJ_ROLE_SKIP = 3L
        const val PEER_REJ_BUSY = 4L
        const val PEER_REJ_BG_BLOCKED = 5L
        const val PEER_REJ_PRECOND = 6L

        const val DROP_REASON_HB_TIMEOUT = 1L
        const val DROP_REASON_HIGH_RTT = 2L
        const val DROP_REASON_DISCONNECTED = 3L
        const val DROP_REASON_SEND_FAILED = 4L
        const val DROP_REASON_STALLED_PRE_UP = 5L
        const val DROP_REASON_BAD_PROOF = 6L
        const val DROP_REASON_REMOTE_REJECT = 7L
        const val DROP_REASON_REQ_FAILED = 8L
        const val DROP_REASON_CONN_RESULT_FAIL = 9L

        private const val SEVERE_RTT_THRESHOLD_MS = 5_000L
        private const val SEVERE_RTT_CONSECUTIVE_LIMIT = 3
        private const val CONGESTION_FLUSH_RTT_MS = 2_500L
        private const val CONGESTION_FLUSH_COOLDOWN_MS = 10_000L

        fun backoffMillisForAttempt(attemptIndex: Int): Long = when (attemptIndex) {
            0 -> 1_000L
            1 -> 2_000L
            2 -> 3_000L
            else -> 5_000L
        }

        /** Compact log cadence: attempts 1, 2, 3, 5, then every 6th attempt (~every 30s). */
        fun shouldLogReconnectAttempt(attemptNo: Long): Boolean =
            attemptNo <= 3L || attemptNo == 5L || (attemptNo > 5L && attemptNo % 6L == 0L)
    }

    private enum class WatchdogPhase {
        CONNECT_NEGOTIATION,
        AUTH_HANDSHAKE,
    }

    private data class LockoutRecord(val streak: Int, val lockedUntilMs: Long)

    private data class HostPairAttempt(
        val endpointId: String,
        val authBind: ByteArray,
        val hostNonce: ByteArray,
        val salt: ByteArray,
    )

    private data class ReconnectAttempt(
        val endpointId: String,
        val peer: StoredPairedRider,
        val localNonce: ByteArray,
        val isInitiator: Boolean,
        var authBind: ByteArray = ByteArray(0),
        var remoteNonce: ByteArray? = null,
        var remoteName: String? = null,
        val startedMonoMs: Long = 0L,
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
