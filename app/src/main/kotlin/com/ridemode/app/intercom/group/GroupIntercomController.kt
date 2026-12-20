package com.ridemode.app.intercom.group

import android.os.SystemClock
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.intercom.audio.IntercomTone
import com.ridemode.app.intercom.core.IntercomErrorReason
import com.ridemode.app.intercom.core.IntercomSystemBridge
import com.ridemode.app.intercom.core.LinkQuality
import com.ridemode.app.intercom.diag.IntercomLog
import com.ridemode.app.intercom.permissions.IntercomPreconditions
import com.ridemode.app.intercom.security.PairingCrypto
import com.ridemode.app.settings.IntercomAudioOutput
import java.io.InputStream
import java.nio.ByteBuffer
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
 * Coordinates offline multi-rider Group Intercom (2 to 8 riders) over Nearby `Strategy.P2P_STAR`.
 *
 * - **HOST**: Advertises group metadata (never the PIN), authenticates multiple simultaneous riders,
 *   caches each rider's derived reconnect key for seamless out-of-range return, mixes N-1 echo-free
 *   audio, and broadcasts live roster updates.
 * - **MEMBER**: Discovers active groups, joins once with PIN, and auto-reconnects endlessly
 *   (with `1s -> 2s -> 3s -> 5s` backoff and zero PIN re-entry) until manually leaving or host ends.
 */
class GroupIntercomController(
    private val log: IntercomLog,
    private val scope: CoroutineScope,
    private val preconditionsProvider: () -> IntercomPreconditions,
    private val startForegroundService: () -> Unit,
    private val transport: GroupTransport? = null,
    private val audioPipeline: GroupAudioPipeline? = null,
    private val systemBridge: IntercomSystemBridge = object : IntercomSystemBridge {},
    private val localDeviceIdHexProvider: () -> String = { PairingCrypto.generateDeviceIdHex() },
    private val displayNameProvider: () -> String = { "Rider" },
    private val nowMonoMs: () -> Long = { SystemClock.elapsedRealtime() },
    initialAudioOutput: IntercomAudioOutput = IntercomAudioOutput.AUTO,
    private val onPersistAudioOutput: (IntercomAudioOutput) -> Unit = {},
    private val onBeforeStartGroupSession: () -> Unit = {},
    private val connectNegotiationTimeoutMs: Long = CONNECT_NEGOTIATION_TIMEOUT_MS,
    private val authHandshakeTimeoutMs: Long = AUTH_HANDSHAKE_TIMEOUT_MS,
    private val onTonePlayed: (IntercomTone) -> Unit = {},
) : GroupTransportListener {

    private val _state = MutableStateFlow(
        GroupState(
            displayName = displayNameProvider(),
            audioOutput = initialAudioOutput,
            activeOutputLabel = audioPipeline?.resolveOutputLabel(initialAudioOutput) ?: "Auto",
        ),
    )
    val state: StateFlow<GroupState> = _state.asStateFlow()

    private val localIdHex: String by lazy { localDeviceIdHexProvider().lowercase() }
    private val localIdBytes: ByteArray by lazy { PairingCrypto.hexToBytes(localIdHex) }

    // Host state
    private var hostPinChars: CharArray? = null
    @Volatile private var hostRoomId: Int = 0
    @Volatile private var hostAdvRefreshPending: Boolean = false
    private val hostPendingAuth = ConcurrentHashMap<String, HostPendingPeer>()
    private val hostConnectedPeers = ConcurrentHashMap<String, HostConnectedPeer>()
    private val hostReconnectKeys = ConcurrentHashMap<String, ByteArray>() // memberIdHex -> 32-byte key
    private val hostLockouts = ConcurrentHashMap<String, Pair<Int, Long>>() // memberIdHex -> (streak, untilMs)

    // Member state
    private var memberPinChars: CharArray? = null
    private var memberReconnectKey: ByteArray? = null
    private var memberHostIdHex: String? = null
    private var memberTargetGroupName: String? = null
    @Volatile private var memberTargetRoomId: Int = 0
    private var memberHostEndpointId: String? = null
    private var memberPendingAuth: MemberPendingAuth? = null
    private var memberFailureStreak: Int = 0
    private var memberLastHbMonoMs: Long = 0L

    // Tone cooldowns to avoid buzzing on rapid flaps
    @Volatile private var lastConnectToneMonoMs: Long = -10_000L
    @Volatile private var lastDisconnectToneMonoMs: Long = -10_000L

    // Jobs
    private var scanJob: Job? = null
    private var hostAdvJob: Job? = null
    private var memberReconnectJob: Job? = null
    private var memberWatchdogJob: Job? = null
    private var heartbeatJob: Job? = null
    private var setupJob: Job? = null
    private val txRecoveryJobs = ConcurrentHashMap<String, Job>()
    private var pendingMemberRxStream: InputStream? = null

    @Volatile private var scanRequested = false
    @Volatile private var isRunning = false
    @Volatile private var assistantWasActive = false
    @Volatile private var pendingAssistantRestore = false
    @Volatile private var sessionEpoch = 0

    init {
        audioPipeline?.setOutputMode(initialAudioOutput)
        transport?.setListener(this)
    }

    fun syncDisplayName(name: String) {
        val clean = name.take(16)
        _state.update { it.copy(displayName = clean) }
        if (isRunning && _state.value.role == GroupRole.HOST) {
            broadcastRoster()
        }
    }

    fun setAudioOutput(output: IntercomAudioOutput, persist: Boolean = true) {
        if (persist) onPersistAudioOutput(output)
        audioPipeline?.setOutputMode(output)
        val preview = audioPipeline?.resolveOutputLabel(output) ?: output.name
        _state.update { it.copy(audioOutput = output, activeOutputLabel = preview) }
        if (isRunning && !_state.value.pausedForCall) {
            scope.launch(Dispatchers.IO) {
                val ok = audioPipeline?.switchOutputModeLive(output) { } ?: true
                if (ok && isRunning) {
                    val resolved = audioPipeline?.resolveOutputLabel(output) ?: preview
                    _state.update { it.copy(activeOutputLabel = resolved, error = null) }
                }
            }
        }
    }

    fun clearFeedback() {
        _state.update { it.copy(authFeedback = null, error = null) }
    }

    fun startScanning() {
        scanRequested = true
        if (isRunning) return
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = false)
        if (err != null) {
            _state.update { it.copy(scanningActive = false) }
            return
        }
        scanJob?.cancel()
        _state.update { it.copy(mode = GroupMode.SCANNING, scanningActive = true, discoveredGroups = emptyList()) }
        scanJob = scope.launch {
            while (scanRequested && !isRunning) {
                val ok = startDiscoveryAwait()
                delay(if (ok) DISCOVERY_REFRESH_MS else RADIO_RETRY_MS)
            }
        }
    }

    fun stopScanning() {
        scanRequested = false
        scanJob?.cancel()
        scanJob = null
        _state.update {
            it.copy(
                scanningActive = false,
                mode = if (!isRunning && it.mode == GroupMode.SCANNING) GroupMode.IDLE else it.mode,
            )
        }
        if (!isRunning) transport?.stopDiscovery()
    }

    fun refreshGroups() {
        if (isRunning) return
        scanJob?.cancel()
        transport?.stopDiscovery()
        _state.update { it.copy(discoveredGroups = emptyList(), authFeedback = null, error = null) }
        scanRequested = true
        startScanning()
    }

    // ---- HOST: Create Group ----

    fun createGroup(groupName: String, pin: String) {
        val cleanGroup = groupName.trim().ifEmpty { "Ride Group" }.take(16)
        if (pin.length !in 4..12) {
            _state.update { it.copy(authFeedback = "PIN must be 4-12 characters") }
            return
        }
        val requireEarbuds = (_state.value.audioOutput == IntercomAudioOutput.BLUETOOTH)
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = requireEarbuds)
        if (err != null) {
            _state.update { it.copy(mode = GroupMode.ERROR, error = err) }
            log.event(DiagCode.INTERCOM_GROUP_ERROR, Outcome.REJECTED)
            return
        }

        onBeforeStartGroupSession()
        stopScanning()
        transport?.stopAllEndpoints()

        pendingAssistantRestore = false
        assistantWasActive = systemBridge.isAssistantActive()
        if (assistantWasActive) systemBridge.stopAssistant()

        clearHostMaps()
        hostPinChars = pin.toCharArray()
        val rawRoomId = ByteBuffer.wrap(PairingCrypto.randomBytes(4)).int
        hostRoomId = if (rawRoomId == 0) 1 else rawRoomId
        hostAdvRefreshPending = false
        lastConnectToneMonoMs = -10_000L
        lastDisconnectToneMonoMs = -10_000L
        isRunning = true
        sessionEpoch++

        val hostName = displayNameProvider().ifBlank { "Host" }.take(16)
        val hostMember = GroupMemberInfo(
            memberIdHex = localIdHex,
            displayName = hostName,
            isHost = true,
            isMuted = false,
        )
        _state.update {
            it.copy(
                mode = GroupMode.HOSTING,
                role = GroupRole.HOST,
                groupName = cleanGroup,
                displayName = hostName,
                members = listOf(hostMember),
                discoveredGroups = emptyList(),
                isMuted = false,
                pausedForCall = false,
                sessionStartedAtMonoMs = nowMonoMs(),
                authFeedback = null,
                error = null,
            )
        }
        log.event(DiagCode.INTERCOM_GROUP_START, Outcome.OK, 1L)
        startForegroundService()
    }

    // ---- MEMBER: Join Group ----

    fun joinGroup(group: DiscoveredGroup, pin: String) {
        if (pin.length !in 4..12) {
            _state.update { it.copy(authFeedback = "PIN must be 4-12 characters") }
            return
        }
        val requireEarbuds = (_state.value.audioOutput == IntercomAudioOutput.BLUETOOTH)
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = requireEarbuds)
        if (err != null) {
            _state.update { it.copy(mode = GroupMode.ERROR, error = err) }
            log.event(DiagCode.INTERCOM_GROUP_ERROR, Outcome.REJECTED)
            return
        }

        onBeforeStartGroupSession()
        stopScanning()

        pendingAssistantRestore = false
        assistantWasActive = systemBridge.isAssistantActive()
        if (assistantWasActive) systemBridge.stopAssistant()

        wipeMemberSecrets()
        memberPinChars = pin.toCharArray()
        memberTargetGroupName = group.groupName
        memberTargetRoomId = group.roomId
        memberHostEndpointId = group.endpointId
        memberFailureStreak = 0
        lastConnectToneMonoMs = -10_000L
        lastDisconnectToneMonoMs = -10_000L
        memberPendingAuth = MemberPendingAuth(
            endpointId = group.endpointId,
            memberNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES),
            isReconnect = false,
        )
        isRunning = true
        sessionEpoch++

        _state.update {
            it.copy(
                mode = GroupMode.JOINING,
                role = GroupRole.MEMBER,
                groupName = group.groupName,
                displayName = displayNameProvider().ifBlank { "Rider" }.take(16),
                members = emptyList(),
                discoveredGroups = emptyList(),
                isMuted = false,
                pausedForCall = false,
                sessionStartedAtMonoMs = nowMonoMs(),
                authFeedback = "Connecting to ${group.groupName}...",
                error = null,
            )
        }
        log.event(DiagCode.INTERCOM_GROUP_START, Outcome.OK, 2L)
        startForegroundService()
        startMemberWatchdog(group.endpointId, isAuthPhase = false)

        val localAdv = GroupProtocol.encodeAdvertising(
            groupName = group.groupName,
            hostName = _state.value.displayName,
            memberCount = 1,
            maxMembers = GroupState.MAX_GROUP_MEMBERS,
            roomId = group.roomId,
        )
        transport?.requestConnection(localAdv, group.endpointId) { ok ->
            if (!ok && isRunning && memberPendingAuth?.endpointId == group.endpointId) {
                log.event(DiagCode.INTERCOM_CONN_REQ_FAIL, Outcome.ERROR)
                failInitialJoin("Could not reach group host")
            }
        }
    }

    fun onServiceForegroundReady() {
        if (!isRunning) return
        val role = _state.value.role
        setupJob?.cancel()
        setupJob = scope.launch(Dispatchers.IO) {
            var waitMs = 0
            while (isRunning && systemBridge.isAssistantActive() && waitMs < 1_500) {
                delay(100L)
                waitMs += 100
            }
            if (!isRunning) return@launch

            systemBridge.startCallObserver { callState -> onPhoneCallStateChanged(callState) }
            audioPipeline?.routeManager?.startWatchingHeadset(
                onLost = { onHeadsetLost() },
                onReturned = { onHeadsetReturned() },
            )
            val ready = audioPipeline?.ensurePlayoutReady(role) ?: true
            if (!isRunning) {
                audioPipeline?.stopAll()
                return@launch
            }
            if (!ready) {
                leaveOrEndGroup(restoreAssistant = false)
                _state.update { it.copy(mode = GroupMode.ERROR, error = IntercomErrorReason.AUDIO_ROUTE_FAILED) }
                return@launch
            }
            audioPipeline?.resolveOutputLabel()?.let { lbl ->
                _state.update { it.copy(activeOutputLabel = lbl) }
            }

            if (role == GroupRole.HOST) {
                startHostAdvertisingLoop()
                startHostHeartbeatLoop()
                audioPipeline?.startHostMixer(
                    onSpeakingUpdate = { map -> onHostSpeakingChanged(map) },
                    onCaptureError = { },
                )
            } else if (role == GroupRole.MEMBER) {
                startMemberHeartbeatLoop()
            }
        }
    }

    fun toggleMute() {
        val next = !_state.value.isMuted
        _state.update { st ->
            st.copy(
                isMuted = next,
                members = st.members.map { m ->
                    if (m.memberIdHex == localIdHex) m.copy(isMuted = next) else m
                },
            )
        }
        audioPipeline?.setMuted(next)
        if (_state.value.role == GroupRole.HOST) {
            broadcastRoster()
        } else if (_state.value.role == GroupRole.MEMBER) {
            memberHostEndpointId?.let { ep ->
                transport?.sendBytes(ep, GroupProtocol.encode(GroupMessage.MuteState(next)))
            }
        }
        log.event(if (next) DiagCode.INTERCOM_MUTE_ON else DiagCode.INTERCOM_MUTE_OFF)
    }

    fun leaveOrEndGroup(restoreAssistant: Boolean = true) {
        val wasRunning = isRunning
        val wasHost = _state.value.role == GroupRole.HOST
        val peersToNotify = if (wasRunning && wasHost) hostConnectedPeers.keys.toList() else emptyList()
        val hostEpToNotify = if (wasRunning && !wasHost) memberHostEndpointId else null

        isRunning = false
        sessionEpoch++
        scanJob?.cancel(); scanJob = null
        hostAdvJob?.cancel(); hostAdvJob = null
        memberReconnectJob?.cancel(); memberReconnectJob = null
        memberWatchdogJob?.cancel(); memberWatchdogJob = null
        heartbeatJob?.cancel(); heartbeatJob = null
        setupJob?.cancel(); setupJob = null
        txRecoveryJobs.values.forEach { it.cancel() }
        txRecoveryJobs.clear()

        systemBridge.stopCallObserver()
        audioPipeline?.routeManager?.stopWatchingHeadset()

        if (wasHost) {
            val endBytes = GroupProtocol.encode(GroupMessage.GroupEnd)
            peersToNotify.forEach { ep -> transport?.sendBytes(ep, endBytes) }
        } else if (hostEpToNotify != null) {
            transport?.disconnectFromEndpoint(hostEpToNotify)
        }

        clearPendingMemberRx()
        clearHostMaps()
        wipeMemberSecrets()
        memberHostEndpointId = null
        memberHostIdHex = null
        memberTargetGroupName = null
        memberTargetRoomId = 0
        memberPendingAuth = null
        hostRoomId = 0
        hostAdvRefreshPending = false

        audioPipeline?.stopAll()
        if (peersToNotify.isNotEmpty()) {
            scope.launch {
                delay(100L)
                if (!isRunning) transport?.stopAllEndpoints()
            }
        } else {
            transport?.stopAllEndpoints()
        }

        _state.update {
            it.copy(
                mode = GroupMode.IDLE,
                role = GroupRole.NONE,
                groupName = "",
                members = emptyList(),
                isMuted = false,
                pausedForCall = false,
                sessionStartedAtMonoMs = null,
                linkQuality = LinkQuality.UNKNOWN,
                activeOutputLabel = audioPipeline?.resolveOutputLabel(it.audioOutput) ?: it.activeOutputLabel,
            )
        }
        if (wasRunning) {
            log.event(DiagCode.INTERCOM_GROUP_STOP, Outcome.OK, if (wasHost) 1L else 2L)
        }
        if (restoreAssistant && assistantWasActive) {
            assistantWasActive = false
            if (systemBridge.isActivityVisible()) systemBridge.restoreAssistant()
            else pendingAssistantRestore = true
        }
    }

    fun onActivityVisibilityChanged(visible: Boolean) {
        if (visible && pendingAssistantRestore && !isRunning) {
            pendingAssistantRestore = false
            systemBridge.restoreAssistant()
        }
        if (!isRunning) {
            if (!visible && _state.value.scanningActive) {
                scanJob?.cancel()
                scanJob = null
                _state.update { it.copy(scanningActive = false, discoveredGroups = emptyList()) }
                transport?.stopDiscovery()
            } else if (visible && scanRequested) {
                startScanning()
            }
        }
    }

    fun onPhoneCallStateChanged(callState: Int) {
        if (!isRunning) return
        when (callState) {
            1, 2 -> if (!_state.value.pausedForCall) {
                _state.update { it.copy(pausedForCall = true) }
                audioPipeline?.pauseForCall()
            }
            0 -> if (_state.value.pausedForCall) {
                _state.update { it.copy(pausedForCall = false) }
                scope.launch(Dispatchers.IO) {
                    delay(400L)
                    if (isRunning && !_state.value.pausedForCall) {
                        audioPipeline?.resumeAfterCall { }
                    }
                }
            }
        }
    }

    // ---- GroupTransportListener ----

    override fun onGroupFound(endpointId: String, endpointInfo: ByteArray) {
        val info = GroupProtocol.decodeAdvertising(endpointInfo) ?: return
        if (!isRunning) {
            _state.update { st ->
                val updated = DiscoveredGroup(
                    endpointId = endpointId,
                    groupName = info.groupName,
                    hostName = info.hostName,
                    memberCount = info.memberCount,
                    maxMembers = info.maxMembers,
                    roomId = info.roomId,
                )
                st.copy(discoveredGroups = st.discoveredGroups.filterNot { it.endpointId == endpointId } + updated)
            }
            return
        }
        // Member auto-reconnect strictly matches the exact roomId (falls back to name only if roomId == 0).
        val roomMatches = if (memberTargetRoomId != 0) info.roomId == memberTargetRoomId else info.groupName == memberTargetGroupName
        if (_state.value.role == GroupRole.MEMBER &&
            _state.value.mode == GroupMode.RECONNECTING &&
            memberPendingAuth == null &&
            memberReconnectKey != null &&
            roomMatches
        ) {
            memberPendingAuth = MemberPendingAuth(
                endpointId = endpointId,
                memberNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES),
                isReconnect = true,
            )
            memberHostEndpointId = endpointId
            transport?.stopDiscovery()
            startMemberWatchdog(endpointId, isAuthPhase = false)
            val adv = GroupProtocol.encodeAdvertising(
                groupName = info.groupName,
                hostName = _state.value.displayName,
                memberCount = 1,
                maxMembers = GroupState.MAX_GROUP_MEMBERS,
                roomId = info.roomId,
            )
            transport?.requestConnection(adv, endpointId) { ok ->
                if (!ok && isRunning && memberPendingAuth?.endpointId == endpointId) {
                    handleMemberLinkDown()
                }
            }
        }
    }

    override fun onGroupLost(endpointId: String) {
        if (!isRunning) {
            _state.update { st ->
                st.copy(discoveredGroups = st.discoveredGroups.filterNot { it.endpointId == endpointId })
            }
        }
    }

    override fun onConnectionInitiated(
        endpointId: String,
        authBind: ByteArray,
        isIncomingConnection: Boolean,
        endpointInfo: ByteArray,
    ) {
        if (!isRunning) {
            transport?.rejectConnection(endpointId)
            return
        }
        when (_state.value.role) {
            GroupRole.HOST -> {
                if (!isIncomingConnection) {
                    transport?.rejectConnection(endpointId)
                    return
                }
                if (hostConnectedPeers.size + 1 >= GroupState.MAX_GROUP_MEMBERS) {
                    transport?.rejectConnection(endpointId)
                    return
                }
                hostPendingAuth[endpointId] = HostPendingPeer(
                    endpointId = endpointId,
                    authBind = authBind.copyOf(),
                    hostNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES),
                    salt = PairingCrypto.randomBytes(PairingCrypto.SALT_BYTES),
                )
                transport?.acceptConnection(endpointId)
            }
            GroupRole.MEMBER -> {
                val pending = memberPendingAuth
                if (!isIncomingConnection && pending != null && pending.endpointId == endpointId) {
                    pending.authBind = authBind.copyOf()
                    transport?.acceptConnection(endpointId)
                } else {
                    transport?.rejectConnection(endpointId)
                }
            }
            GroupRole.NONE -> transport?.rejectConnection(endpointId)
        }
    }

    override fun onConnectionResult(endpointId: String, success: Boolean, statusCode: Int) {
        if (!isRunning) return
        when (_state.value.role) {
            GroupRole.HOST -> {
                val pending = hostPendingAuth[endpointId] ?: return
                if (!success) {
                    hostPendingAuth.remove(endpointId)
                    flushDeferredHostAdvertisingIfReady()
                    return
                }
                val challenge = GroupMessage.HostChallenge(
                    groupName = _state.value.groupName,
                    hostId = localIdBytes,
                    hostName = _state.value.displayName,
                    hostNonce = pending.hostNonce,
                    salt = pending.salt,
                )
                transport?.sendBytes(endpointId, GroupProtocol.encode(challenge))
            }
            GroupRole.MEMBER -> {
                val pending = memberPendingAuth ?: return
                if (pending.endpointId != endpointId) return
                if (!success) {
                    if (pending.isReconnect) {
                        handleMemberLinkDown()
                    } else {
                        failInitialJoin("Connection failed (code $statusCode)")
                    }
                    return
                }
                startMemberWatchdog(endpointId, isAuthPhase = true)
            }
            GroupRole.NONE -> Unit
        }
    }

    override fun onDisconnected(endpointId: String) {
        if (!isRunning) return
        if (_state.value.role == GroupRole.HOST) {
            hostPendingAuth.remove(endpointId)
            txRecoveryJobs.remove(endpointId)?.cancel()
            val removed = hostConnectedPeers.remove(endpointId)
            if (removed != null) {
                val removedGen = removed.audioGen
                scope.launch(Dispatchers.IO) {
                    audioPipeline?.removeHostPeer(endpointId, expectedGeneration = removedGen.takeIf { it != 0L })
                }
                playToneWithCooldown(IntercomTone.DISCONNECT)
                broadcastPeerEvent(joined = false, memberIdHex = removed.memberIdHex, excludeEndpointId = endpointId)
                log.event(DiagCode.INTERCOM_GROUP_PEER_LEFT, Outcome.OK, hostConnectedPeers.size.toLong())
                broadcastRoster()
                refreshHostAdvertisingNow()
            } else {
                flushDeferredHostAdvertisingIfReady()
            }
        } else if (_state.value.role == GroupRole.MEMBER && memberHostEndpointId == endpointId) {
            txRecoveryJobs.remove(endpointId)?.cancel()
            if (_state.value.mode == GroupMode.CONNECTED || _state.value.mode == GroupMode.RECONNECTING) {
                playToneWithCooldown(IntercomTone.DISCONNECT)
                handleMemberLinkDown()
            } else {
                failInitialJoin("Host disconnected")
            }
        }
    }

    override fun onTxStreamFailed(endpointId: String) {
        if (!isRunning || _state.value.pausedForCall) return
        val epoch = sessionEpoch
        txRecoveryJobs.remove(endpointId)?.cancel()
        txRecoveryJobs[endpointId] = scope.launch(Dispatchers.IO) {
            delay(400L)
            if (!isRunning || sessionEpoch != epoch || _state.value.pausedForCall) return@launch
            if (_state.value.role == GroupRole.HOST && hostConnectedPeers.containsKey(endpointId)) {
                audioPipeline?.attachHostPeerTx(endpointId) { stream ->
                    transport?.sendStream(endpointId, stream)
                }
            } else if (_state.value.role == GroupRole.MEMBER &&
                _state.value.mode == GroupMode.CONNECTED &&
                memberHostEndpointId == endpointId
            ) {
                audioPipeline?.startMemberTx(
                    sendStream = { stream -> transport?.sendStream(endpointId, stream) },
                    onError = { onTxStreamFailed(endpointId) },
                )
            }
        }
    }

    override fun onAdvertisingResult(ok: Boolean, statusCode: Int) {
        if (!isRunning || _state.value.role != GroupRole.HOST) return
        if (!ok) {
            log.event(DiagCode.INTERCOM_ADV_FAIL, Outcome.ERROR, statusCode.toLong().coerceAtLeast(0L))
        }
    }

    override fun onDiscoveryResult(ok: Boolean, statusCode: Int) {
        if (!isRunning || _state.value.role != GroupRole.MEMBER) return
        if (!ok) {
            log.event(DiagCode.INTERCOM_DISC_FAIL, Outcome.ERROR, statusCode.toLong().coerceAtLeast(0L))
        }
    }

    override fun onBandwidthChanged(endpointId: String, quality: LinkQuality) {
        if (_state.value.role == GroupRole.MEMBER && endpointId == memberHostEndpointId) {
            _state.update { it.copy(linkQuality = quality) }
        }
    }

    override fun onBytesReceived(endpointId: String, bytes: ByteArray) {
        val msg = GroupProtocol.decode(bytes) ?: return
        when (msg) {
            is GroupMessage.HostChallenge -> handleHostChallenge(endpointId, msg)
            is GroupMessage.MemberJoin -> handleMemberJoin(endpointId, msg)
            is GroupMessage.JoinAccepted -> handleJoinAccepted(endpointId, msg)
            is GroupMessage.Reject -> handleReject(endpointId, msg)
            is GroupMessage.RosterUpdate -> handleRosterUpdate(msg)
            is GroupMessage.Heartbeat -> handleHeartbeat(endpointId, msg)
            is GroupMessage.MuteState -> handleRemoteMute(endpointId, msg)
            is GroupMessage.PeerEvent -> {
                if (_state.value.role == GroupRole.MEMBER && endpointId == memberHostEndpointId) {
                    memberLastHbMonoMs = nowMonoMs()
                    val tone = if (msg.joined) IntercomTone.CONNECT else IntercomTone.DISCONNECT
                    playToneWithCooldown(tone)
                }
            }
            GroupMessage.GroupEnd -> {
                if (_state.value.role == GroupRole.MEMBER && endpointId == memberHostEndpointId) {
                    _state.update { it.copy(authFeedback = "Host ended the group") }
                    leaveOrEndGroup(restoreAssistant = true)
                }
            }
        }
    }

    override fun onStreamReceived(endpointId: String, stream: InputStream) {
        if (!isRunning) {
            runCatching { stream.close() }
            return
        }
        if (_state.value.role == GroupRole.HOST) {
            if (hostConnectedPeers.containsKey(endpointId)) {
                audioPipeline?.attachHostPeerRx(endpointId, stream)
            } else {
                runCatching { stream.close() }
            }
        } else if (_state.value.role == GroupRole.MEMBER && endpointId == memberHostEndpointId) {
            if (_state.value.mode == GroupMode.CONNECTED) {
                audioPipeline?.startMemberRx(stream)
            } else {
                pendingMemberRxStream?.let { runCatching { it.close() } }
                pendingMemberRxStream = stream
            }
        } else {
            runCatching { stream.close() }
        }
    }

    // ---- Handshake Handlers ----

    private fun handleMemberJoin(endpointId: String, msg: GroupMessage.MemberJoin) {
        if (!isRunning || _state.value.role != GroupRole.HOST) return
        val pending = hostPendingAuth.remove(endpointId) ?: return
        val memberIdHex = PairingCrypto.bytesToHex(msg.memberId)
        val now = System.currentTimeMillis()

        val lock = hostLockouts[memberIdHex]
        if (lock != null && lock.second > now) {
            sendRejectAndDisconnect(endpointId, GroupRejectReason.LOCKOUT_WAIT)
            return
        }
        if (hostConnectedPeers.size + 1 >= GroupState.MAX_GROUP_MEMBERS) {
            sendRejectAndDisconnect(endpointId, GroupRejectReason.GROUP_FULL)
            return
        }

        val memberName = msg.memberName.trim().ifEmpty { "Rider" }.take(16)
        if (msg.isReconnect) {
            val savedKey = hostReconnectKeys[memberIdHex]
            if (savedKey == null) {
                sendRejectAndDisconnect(endpointId, GroupRejectReason.BAD_RECONNECT)
                return
            }
            val expected = GroupProtocol.computeMemberJoinMac(
                key = savedKey,
                memberId = msg.memberId,
                hostId = localIdBytes,
                memberNonce = msg.memberNonce,
                hostNonce = pending.hostNonce,
                authBind = pending.authBind,
                isReconnect = true,
            )
            if (!PairingCrypto.constantTimeEquals(expected, msg.mac)) {
                sendRejectAndDisconnect(endpointId, GroupRejectReason.BAD_RECONNECT)
                return
            }
            val hostProof = GroupProtocol.computeHostAcceptMac(
                key = savedKey,
                hostId = localIdBytes,
                memberId = msg.memberId,
                hostNonce = pending.hostNonce,
                memberNonce = msg.memberNonce,
                authBind = pending.authBind,
                isReconnect = true,
            )
            admitPeerToHost(endpointId, memberIdHex, memberName, hostProof)
            return
        }

        val pin = hostPinChars ?: run {
            sendRejectAndDisconnect(endpointId, GroupRejectReason.PROTOCOL_ERROR)
            return
        }
        val k0 = PairingCrypto.derivePasswordKey(pin, pending.salt)
        try {
            val expected = GroupProtocol.computeMemberJoinMac(
                key = k0,
                memberId = msg.memberId,
                hostId = localIdBytes,
                memberNonce = msg.memberNonce,
                hostNonce = pending.hostNonce,
                authBind = pending.authBind,
                isReconnect = false,
            )
            if (!PairingCrypto.constantTimeEquals(expected, msg.mac)) {
                val streak = (hostLockouts[memberIdHex]?.first ?: 0) + 1
                val until = if (streak >= 3) now + 30_000L else 0L
                hostLockouts[memberIdHex] = streak to until
                sendRejectAndDisconnect(
                    endpointId,
                    if (streak >= 3) GroupRejectReason.LOCKOUT_WAIT else GroupRejectReason.WRONG_PIN,
                )
                return
            }
            hostLockouts.remove(memberIdHex)
            val grpKey = GroupProtocol.deriveGroupReconnectKey(
                k0 = k0,
                memberId = msg.memberId,
                hostId = localIdBytes,
                memberNonce = msg.memberNonce,
                hostNonce = pending.hostNonce,
                authBind = pending.authBind,
            )
            hostReconnectKeys[memberIdHex]?.let { PairingCrypto.wipe(it) }
            hostReconnectKeys[memberIdHex] = grpKey
            val hostProof = GroupProtocol.computeHostAcceptMac(
                key = k0,
                hostId = localIdBytes,
                memberId = msg.memberId,
                hostNonce = pending.hostNonce,
                memberNonce = msg.memberNonce,
                authBind = pending.authBind,
                isReconnect = false,
            )
            admitPeerToHost(endpointId, memberIdHex, memberName, hostProof)
        } finally {
            PairingCrypto.wipe(k0)
        }
    }

    private fun admitPeerToHost(
        endpointId: String,
        memberIdHex: String,
        memberName: String,
        hostProof: ByteArray,
    ) {
        // Evict any stale endpoint for the same rider ID before admitting the reconnected socket.
        hostConnectedPeers.entries.firstOrNull { it.value.memberIdHex == memberIdHex && it.key != endpointId }?.let { stale ->
            val stalePeer = hostConnectedPeers.remove(stale.key)
            txRecoveryJobs.remove(stale.key)?.cancel()
            val staleGen = stalePeer?.audioGen ?: 0L
            scope.launch(Dispatchers.IO) {
                audioPipeline?.removeHostPeer(stale.key, expectedGeneration = staleGen.takeIf { it != 0L })
            }
            transport?.disconnectFromEndpoint(stale.key)
        }
        val peerRecord = HostConnectedPeer(
            endpointId = endpointId,
            memberIdHex = memberIdHex,
            displayName = memberName,
            isMuted = false,
            isSpeaking = false,
            lastHbMonoMs = nowMonoMs(),
        )
        hostConnectedPeers[endpointId] = peerRecord
        val accept = GroupMessage.JoinAccepted(
            groupName = _state.value.groupName,
            hostId = localIdBytes,
            hostName = _state.value.displayName,
            hostProof = hostProof,
        )
        transport?.sendBytes(endpointId, GroupProtocol.encode(accept))
        playToneWithCooldown(IntercomTone.CONNECT)
        // Notify all OTHER connected riders so everyone hears the join chime immediately.
        broadcastPeerEvent(joined = true, memberIdHex = memberIdHex, excludeEndpointId = endpointId)
        val newGen = audioPipeline?.attachHostPeerTx(endpointId, replaceExisting = true) { stream ->
            transport?.sendStream(endpointId, stream)
        } ?: 0L
        peerRecord.audioGen = newGen
        log.event(DiagCode.INTERCOM_GROUP_PEER_JOIN, Outcome.OK, hostConnectedPeers.size.toLong())
        broadcastRoster()
        refreshHostAdvertisingNow()
    }

    private fun handleHostChallenge(endpointId: String, msg: GroupMessage.HostChallenge) {
        val pending = memberPendingAuth ?: return
        if (!isRunning || _state.value.role != GroupRole.MEMBER || pending.endpointId != endpointId) return
        pending.hostId = msg.hostId.copyOf()
        pending.hostName = msg.hostName
        pending.hostNonce = msg.hostNonce.copyOf()

        val key: ByteArray
        val mustWipeKey: Boolean
        if (pending.isReconnect && memberReconnectKey != null) {
            key = memberReconnectKey!!
            mustWipeKey = false
        } else {
            val pin = memberPinChars ?: return
            key = PairingCrypto.derivePasswordKey(pin, msg.salt)
            pending.derivedK0 = key
            mustWipeKey = false
        }
        val mac = GroupProtocol.computeMemberJoinMac(
            key = key,
            memberId = localIdBytes,
            hostId = msg.hostId,
            memberNonce = pending.memberNonce,
            hostNonce = msg.hostNonce,
            authBind = pending.authBind,
            isReconnect = pending.isReconnect,
        )
        if (mustWipeKey) PairingCrypto.wipe(key)
        val join = GroupMessage.MemberJoin(
            isReconnect = pending.isReconnect,
            memberId = localIdBytes,
            memberName = _state.value.displayName,
            memberNonce = pending.memberNonce,
            mac = mac,
        )
        transport?.sendBytes(endpointId, GroupProtocol.encode(join))
    }

    private fun handleJoinAccepted(endpointId: String, msg: GroupMessage.JoinAccepted) {
        val pending = memberPendingAuth ?: return
        if (!isRunning || _state.value.role != GroupRole.MEMBER || pending.endpointId != endpointId) return
        val hostId = pending.hostId ?: return
        val hostNonce = pending.hostNonce ?: return
        val verifyKey = if (pending.isReconnect) memberReconnectKey else pending.derivedK0
        if (verifyKey == null) return

        val expected = GroupProtocol.computeHostAcceptMac(
            key = verifyKey,
            hostId = hostId,
            memberId = localIdBytes,
            hostNonce = hostNonce,
            memberNonce = pending.memberNonce,
            authBind = pending.authBind,
            isReconnect = pending.isReconnect,
        )
        if (!PairingCrypto.constantTimeEquals(expected, msg.hostProof)) {
            if (pending.isReconnect) handleMemberLinkDown()
            else failInitialJoin("Host verification failed")
            return
        }

        if (!pending.isReconnect && pending.derivedK0 != null) {
            val newKey = GroupProtocol.deriveGroupReconnectKey(
                k0 = pending.derivedK0!!,
                memberId = localIdBytes,
                hostId = hostId,
                memberNonce = pending.memberNonce,
                hostNonce = hostNonce,
                authBind = pending.authBind,
            )
            PairingCrypto.wipe(pending.derivedK0)
            pending.derivedK0 = null
            PairingCrypto.wipeChars(memberPinChars)
            memberPinChars = null
            PairingCrypto.wipe(memberReconnectKey)
            memberReconnectKey = newKey
        }

        // Cancel any stale IO stream cleanup from a previous disconnect before opening new streams.
        sessionEpoch++
        txRecoveryJobs.remove(endpointId)?.cancel()
        memberWatchdogJob?.cancel(); memberWatchdogJob = null
        memberReconnectJob?.cancel(); memberReconnectJob = null
        memberPendingAuth = null
        memberHostEndpointId = endpointId
        memberHostIdHex = PairingCrypto.bytesToHex(hostId)
        memberFailureStreak = 0
        memberLastHbMonoMs = nowMonoMs()
        transport?.stopDiscovery()

        _state.update {
            it.copy(
                mode = GroupMode.CONNECTED,
                groupName = msg.groupName.ifBlank { it.groupName },
                authFeedback = null,
            )
        }
        playToneWithCooldown(IntercomTone.CONNECT)
        pendingMemberRxStream?.let { buffered ->
            pendingMemberRxStream = null
            audioPipeline?.startMemberRx(buffered)
        }
        audioPipeline?.startMemberTx(
            sendStream = { s -> transport?.sendStream(endpointId, s) },
            onError = { onTxStreamFailed(endpointId) },
        )
        log.event(DiagCode.INTERCOM_LINK_UP, Outcome.OK, 2L)
    }

    private fun handleReject(endpointId: String, msg: GroupMessage.Reject) {
        if (_state.value.role != GroupRole.MEMBER) return
        val pending = memberPendingAuth
        if (pending == null || pending.endpointId != endpointId) return
        val text = when (msg.reason) {
            GroupRejectReason.WRONG_PIN -> "Wrong group PIN"
            GroupRejectReason.GROUP_FULL -> "Group is full (max ${GroupState.MAX_GROUP_MEMBERS})"
            GroupRejectReason.LOCKOUT_WAIT -> "Too many wrong attempts — wait 30s"
            GroupRejectReason.BAD_RECONNECT -> "Session expired — rejoin with PIN"
            GroupRejectReason.PROTOCOL_ERROR -> "Could not join group"
        }
        if (pending.isReconnect && msg.reason != GroupRejectReason.BAD_RECONNECT) {
            handleMemberLinkDown()
        } else {
            failInitialJoin(text)
        }
    }

    private fun handleRosterUpdate(msg: GroupMessage.RosterUpdate) {
        if (_state.value.role != GroupRole.MEMBER) return
        memberLastHbMonoMs = nowMonoMs()
        _state.update { st ->
            st.copy(
                members = msg.members.map {
                    GroupMemberInfo(it.memberIdHex, it.displayName, it.isHost, it.isMuted, it.isSpeaking)
                },
            )
        }
    }

    private fun handleHeartbeat(endpointId: String, msg: GroupMessage.Heartbeat) {
        if (_state.value.role == GroupRole.HOST) {
            hostConnectedPeers[endpointId]?.let { peer ->
                peer.lastHbMonoMs = nowMonoMs()
                if (peer.isMuted != msg.muted) {
                    peer.isMuted = msg.muted
                    broadcastRoster()
                }
            }
        } else if (_state.value.role == GroupRole.MEMBER && endpointId == memberHostEndpointId) {
            memberLastHbMonoMs = nowMonoMs()
        }
    }

    private fun handleRemoteMute(endpointId: String, msg: GroupMessage.MuteState) {
        if (_state.value.role == GroupRole.HOST) {
            hostConnectedPeers[endpointId]?.let { peer ->
                peer.isMuted = msg.muted
                broadcastRoster()
            }
        }
    }

    // ---- Background Loops ----

    private fun startHostAdvertisingLoop() {
        hostAdvJob?.cancel()
        hostAdvJob = scope.launch {
            while (isRunning && _state.value.role == GroupRole.HOST) {
                if (hostPendingAuth.isNotEmpty() || hostConnectedPeers.size + 1 >= GroupState.MAX_GROUP_MEMBERS) {
                    // Never restart advertising while a rider is mid-handshake (Android 10-12 Nearby drops joins).
                    if (hostPendingAuth.isNotEmpty()) hostAdvRefreshPending = true
                    delay(5_000L)
                    continue
                }
                val ok = startAdvertisingAwait(buildHostAdvertisingInfo())
                delay(if (ok) ADVERTISING_REFRESH_MS else RADIO_RETRY_MS)
            }
        }
    }

    private fun refreshHostAdvertisingNow() {
        if (!isRunning || _state.value.role != GroupRole.HOST) return
        if (hostConnectedPeers.size + 1 >= GroupState.MAX_GROUP_MEMBERS) {
            hostAdvRefreshPending = false
            transport?.stopAdvertising()
            return
        }
        if (hostPendingAuth.isNotEmpty()) {
            // Defer advertising refresh until in-flight join handshakes finish!
            hostAdvRefreshPending = true
            return
        }
        hostAdvRefreshPending = false
        transport?.startAdvertising(buildHostAdvertisingInfo())
    }

    private fun flushDeferredHostAdvertisingIfReady() {
        if (hostAdvRefreshPending && hostPendingAuth.isEmpty()) {
            refreshHostAdvertisingNow()
        }
    }

    private fun buildHostAdvertisingInfo(): ByteArray = GroupProtocol.encodeAdvertising(
        groupName = _state.value.groupName,
        hostName = _state.value.displayName,
        memberCount = hostConnectedPeers.size + 1,
        maxMembers = GroupState.MAX_GROUP_MEMBERS,
        roomId = hostRoomId,
    )

    private fun startHostHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            var seq = 0
            while (isRunning && _state.value.role == GroupRole.HOST) {
                val hb = GroupProtocol.encode(GroupMessage.Heartbeat(seq++, _state.value.isMuted))
                val now = nowMonoMs()
                val dead = ArrayList<Pair<String, String>>() // (endpointId, memberIdHex)
                for ((ep, peer) in hostConnectedPeers) {
                    transport?.sendBytes(ep, hb)
                    if (now - peer.lastHbMonoMs > HB_TIMEOUT_MS) dead.add(ep to peer.memberIdHex)
                }
                if (dead.isNotEmpty()) {
                    dead.forEach { (ep, memberIdHex) ->
                        val removedPeer = hostConnectedPeers.remove(ep)
                        txRecoveryJobs.remove(ep)?.cancel()
                        val removedGen = removedPeer?.audioGen ?: 0L
                        scope.launch(Dispatchers.IO) {
                            audioPipeline?.removeHostPeer(ep, expectedGeneration = removedGen.takeIf { it != 0L })
                        }
                        transport?.disconnectFromEndpoint(ep)
                        playToneWithCooldown(IntercomTone.DISCONNECT)
                        broadcastPeerEvent(joined = false, memberIdHex = memberIdHex, excludeEndpointId = ep)
                        log.event(DiagCode.INTERCOM_GROUP_PEER_LEFT, Outcome.REJECTED, hostConnectedPeers.size.toLong())
                    }
                    broadcastRoster()
                    refreshHostAdvertisingNow()
                }
                delay(HB_INTERVAL_MS)
            }
        }
    }

    private fun startMemberHeartbeatLoop() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            var seq = 0
            while (isRunning && _state.value.role == GroupRole.MEMBER) {
                val ep = memberHostEndpointId
                if (ep != null && _state.value.mode == GroupMode.CONNECTED) {
                    transport?.sendBytes(ep, GroupProtocol.encode(GroupMessage.Heartbeat(seq++, _state.value.isMuted)))
                    if (memberLastHbMonoMs > 0L && nowMonoMs() - memberLastHbMonoMs > HB_TIMEOUT_MS) {
                        log.event(DiagCode.INTERCOM_DROP_REASON, Outcome.REJECTED, 1L)
                        playToneWithCooldown(IntercomTone.DISCONNECT)
                        handleMemberLinkDown()
                    }
                }
                delay(HB_INTERVAL_MS)
            }
        }
    }

    private fun broadcastPeerEvent(joined: Boolean, memberIdHex: String, excludeEndpointId: String) {
        if (_state.value.role != GroupRole.HOST) return
        val bytes = GroupProtocol.encode(
            GroupMessage.PeerEvent(
                joined = joined,
                memberId = PairingCrypto.hexToBytes(memberIdHex),
            ),
        )
        for (ep in hostConnectedPeers.keys) {
            if (ep != excludeEndpointId) {
                transport?.sendBytes(ep, bytes)
            }
        }
    }

    private fun playToneWithCooldown(tone: IntercomTone) {
        if (!isRunning || _state.value.pausedForCall) return
        val now = nowMonoMs()
        when (tone) {
            IntercomTone.CONNECT -> {
                if (now - lastConnectToneMonoMs < TONE_COOLDOWN_MS) return
                lastConnectToneMonoMs = now
            }
            IntercomTone.DISCONNECT -> {
                if (now - lastDisconnectToneMonoMs < TONE_COOLDOWN_MS) return
                lastDisconnectToneMonoMs = now
            }
            IntercomTone.RECONNECT_PULSE -> Unit
        }
        audioPipeline?.enqueueLocalTone(tone)
        onTonePlayed(tone)
    }

    private fun handleMemberLinkDown() {
        if (!isRunning || _state.value.role != GroupRole.MEMBER) return
        val epoch = ++sessionEpoch
        memberWatchdogJob?.cancel(); memberWatchdogJob = null
        memberHostEndpointId?.let { txRecoveryJobs.remove(it)?.cancel() }
        memberPendingAuth = null
        memberHostEndpointId = null
        memberLastHbMonoMs = 0L
        clearPendingMemberRx()
        scope.launch(Dispatchers.IO) {
            if (isRunning && sessionEpoch == epoch) {
                audioPipeline?.stopMemberStreamsKeepPlayout()
            }
        }
        transport?.stopAllEndpoints()
        _state.update { it.copy(mode = GroupMode.RECONNECTING, linkQuality = LinkQuality.UNKNOWN) }

        memberReconnectJob?.cancel()
        memberReconnectJob = scope.launch {
            val backoff = when (memberFailureStreak) {
                0 -> 1_000L
                1 -> 2_000L
                2 -> 3_000L
                else -> 5_000L
            }
            memberFailureStreak++
            delay(backoff)
            while (isRunning && _state.value.role == GroupRole.MEMBER &&
                _state.value.mode == GroupMode.RECONNECTING && memberPendingAuth == null
            ) {
                val ok = startDiscoveryAwait()
                delay(if (ok) DISCOVERY_REFRESH_MS else RADIO_RETRY_MS)
            }
        }
    }

    private fun failInitialJoin(reason: String) {
        _state.update { it.copy(authFeedback = reason) }
        leaveOrEndGroup(restoreAssistant = true)
    }

    private fun startMemberWatchdog(endpointId: String, isAuthPhase: Boolean) {
        memberWatchdogJob?.cancel()
        val wait = if (isAuthPhase) authHandshakeTimeoutMs else connectNegotiationTimeoutMs
        memberWatchdogJob = scope.launch {
            delay(wait)
            val pending = memberPendingAuth ?: return@launch
            if (isRunning && pending.endpointId == endpointId) {
                log.event(DiagCode.INTERCOM_AUTH_TIMEOUT, Outcome.REJECTED, wait)
                if (pending.isReconnect) handleMemberLinkDown()
                else failInitialJoin("Timed out connecting to group")
            }
        }
    }

    private fun onHostSpeakingChanged(speakingMap: Map<String, Boolean>) {
        if (!isRunning || _state.value.role != GroupRole.HOST) return
        var changed = false
        for ((ep, peer) in hostConnectedPeers) {
            val sp = speakingMap[ep] == true
            if (peer.isSpeaking != sp) {
                peer.isSpeaking = sp
                changed = true
            }
        }
        val hostSp = speakingMap[GroupAudioPipeline.HOST_SOURCE_ID] == true
        val prevHostSp = _state.value.members.firstOrNull { it.isHost }?.isSpeaking == true
        if (changed || hostSp != prevHostSp) {
            broadcastRoster(hostSpeaking = hostSp)
        }
    }

    private fun broadcastRoster(hostSpeaking: Boolean = false) {
        if (_state.value.role != GroupRole.HOST) return
        val hostEntry = RosterEntry(
            memberIdHex = localIdHex,
            displayName = _state.value.displayName,
            isHost = true,
            isMuted = _state.value.isMuted,
            isSpeaking = hostSpeaking,
        )
        val entries = listOf(hostEntry) + hostConnectedPeers.values.map {
            RosterEntry(it.memberIdHex, it.displayName, false, it.isMuted, it.isSpeaking)
        }.sortedBy { it.displayName.lowercase() }

        _state.update { st ->
            st.copy(
                members = entries.map {
                    GroupMemberInfo(it.memberIdHex, it.displayName, it.isHost, it.isMuted, it.isSpeaking)
                },
            )
        }
        val bytes = GroupProtocol.encode(GroupMessage.RosterUpdate(entries))
        hostConnectedPeers.keys.forEach { ep -> transport?.sendBytes(ep, bytes) }
    }

    private fun sendRejectAndDisconnect(endpointId: String, reason: GroupRejectReason) {
        transport?.sendBytes(endpointId, GroupProtocol.encode(GroupMessage.Reject(reason)))
        flushDeferredHostAdvertisingIfReady()
        scope.launch {
            delay(150L)
            transport?.disconnectFromEndpoint(endpointId)
        }
    }

    private suspend fun startAdvertisingAwait(info: ByteArray): Boolean {
        val tr = transport ?: return false
        val d = CompletableDeferred<Boolean>()
        tr.startAdvertising(info) { ok -> d.complete(ok) }
        return withTimeoutOrNull(RADIO_CALLBACK_TIMEOUT_MS) { d.await() } ?: false
    }

    private suspend fun startDiscoveryAwait(): Boolean {
        val tr = transport ?: return false
        val d = CompletableDeferred<Boolean>()
        tr.startDiscovery { ok -> d.complete(ok) }
        return withTimeoutOrNull(RADIO_CALLBACK_TIMEOUT_MS) { d.await() } ?: false
    }

    private fun onHeadsetLost() {
        if (!isRunning || _state.value.pausedForCall) return
        if (_state.value.audioOutput == IntercomAudioOutput.AUTO) {
            scope.launch(Dispatchers.IO) {
                if (audioPipeline?.switchOutputModeLive(IntercomAudioOutput.AUTO) { } == true) {
                    _state.update { it.copy(activeOutputLabel = audioPipeline.resolveOutputLabel(IntercomAudioOutput.AUTO)) }
                }
            }
        } else if (_state.value.audioOutput == IntercomAudioOutput.BLUETOOTH) {
            audioPipeline?.pauseForCall()
            _state.update { it.copy(error = IntercomErrorReason.EARBUDS_NOT_CONNECTED) }
        }
    }

    private fun onHeadsetReturned() {
        if (!isRunning || _state.value.pausedForCall) return
        if (_state.value.error == IntercomErrorReason.EARBUDS_NOT_CONNECTED) {
            scope.launch(Dispatchers.IO) {
                if (audioPipeline?.resumeAfterCall { } == true) {
                    _state.update { it.copy(error = null, activeOutputLabel = audioPipeline.resolveOutputLabel()) }
                }
            }
        }
    }

    private fun clearPendingMemberRx() {
        pendingMemberRxStream?.let { runCatching { it.close() } }
        pendingMemberRxStream = null
    }

    private fun clearHostMaps() {
        PairingCrypto.wipeChars(hostPinChars)
        hostPinChars = null
        hostPendingAuth.clear()
        hostConnectedPeers.clear()
        hostReconnectKeys.values.forEach { PairingCrypto.wipe(it) }
        hostReconnectKeys.clear()
        hostLockouts.clear()
    }

    private fun wipeMemberSecrets() {
        PairingCrypto.wipeChars(memberPinChars)
        memberPinChars = null
        PairingCrypto.wipe(memberReconnectKey)
        memberReconnectKey = null
        PairingCrypto.wipe(memberPendingAuth?.derivedK0)
    }

    companion object {
        const val CONNECT_NEGOTIATION_TIMEOUT_MS = 18_000L
        const val AUTH_HANDSHAKE_TIMEOUT_MS = 8_000L
        const val DISCOVERY_REFRESH_MS = 45_000L
        const val ADVERTISING_REFRESH_MS = 120_000L
        const val RADIO_RETRY_MS = 1_500L
        const val RADIO_CALLBACK_TIMEOUT_MS = 3_000L
        const val HB_INTERVAL_MS = 1_000L
        const val HB_TIMEOUT_MS = 10_000L
        const val TONE_COOLDOWN_MS = 1_500L
    }

    private data class HostPendingPeer(
        val endpointId: String,
        val authBind: ByteArray,
        val hostNonce: ByteArray,
        val salt: ByteArray,
    )

    private data class HostConnectedPeer(
        val endpointId: String,
        val memberIdHex: String,
        val displayName: String,
        @Volatile var isMuted: Boolean,
        @Volatile var isSpeaking: Boolean,
        @Volatile var lastHbMonoMs: Long,
        @Volatile var audioGen: Long = 0L,
    )

    private class MemberPendingAuth(
        val endpointId: String,
        val memberNonce: ByteArray,
        val isReconnect: Boolean,
    ) {
        var authBind: ByteArray = ByteArray(0)
        var hostId: ByteArray? = null
        var hostName: String? = null
        var hostNonce: ByteArray? = null
        var derivedK0: ByteArray? = null
    }
}
