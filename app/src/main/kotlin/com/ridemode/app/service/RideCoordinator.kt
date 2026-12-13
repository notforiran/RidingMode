package com.ridemode.app.service

import com.ridemode.app.audio.BluetoothAudioMonitor
import com.ridemode.app.core.GrammarBuilder
import com.ridemode.app.core.TextFormatters
import com.ridemode.app.core.VoiceCommand
import com.ridemode.app.core.WindowCommand
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem
import com.ridemode.app.media.MediaControl
import com.ridemode.app.media.MediaOpResult
import com.ridemode.app.notifications.NotificationHoldQueue
import com.ridemode.app.permissions.PermissionStatus
import com.ridemode.app.phone.CallControl
import com.ridemode.app.phone.CallOpResult
import com.ridemode.app.phone.CallSignal
import com.ridemode.app.phone.CallVoiceCapabilityTester
import com.ridemode.app.phone.ContactEntry
import com.ridemode.app.phone.ContactIndex
import com.ridemode.app.phone.ContactMatcher
import com.ridemode.app.phone.MatchDecision
import com.ridemode.app.phone.PhoneStateMonitor
import com.ridemode.app.settings.CallVoiceCapability
import com.ridemode.app.settings.DefaultSimMode
import com.ridemode.app.settings.InputSource
import com.ridemode.app.settings.RideSettings
import com.ridemode.app.speech.SpeechEngine
import com.ridemode.app.speech.WakeGate
import com.ridemode.app.speech.WakeGateEvent
import com.ridemode.app.state.FaultReason
import com.ridemode.app.state.RideController
import com.ridemode.app.state.RideEvent
import com.ridemode.app.state.RideState
import com.ridemode.app.state.StopReason
import com.ridemode.app.state.WindowKind
import com.ridemode.app.state.isRunning
import com.ridemode.app.tts.Speaker
import com.ridemode.app.tts.SpeechPriority
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates all runtime subsystems while the foreground service is active.
 */
class RideCoordinator(
    private val controller: RideController,
    private val speechEngine: SpeechEngine,
    private val wakeGate: WakeGate,
    private val speaker: Speaker,
    private val btMonitor: BluetoothAudioMonitor,
    private val phoneMonitor: PhoneStateMonitor,
    private val callControl: CallControl,
    private val contactIndex: ContactIndex,
    private val capabilityTester: CallVoiceCapabilityTester,
    private val mediaControl: MediaControl,
    private val settingsFlow: StateFlow<RideSettings>,
    private val permissionProvider: () -> PermissionStatus,
    private val onPlayEngineStartRev: () -> Unit = {},
    private val onPlayReadyBeep: () -> Unit = {},
    private val diag: DiagSink,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private sealed interface PendingOp {
        data object IncomingCall : PendingOp
        data class Ambiguity(val first: ContactEntry, val second: ContactEntry) : PendingOp
        data class Confirm(val candidate: ContactEntry) : PendingOp
        data class SimChoice(val entry: ContactEntry) : PendingOp
    }

    private val notifHoldQueue = NotificationHoldQueue()
    private var pendingOp: PendingOp? = null
    private var windowTimeoutJob: Job? = null
    private var incomingDelayJob: Job? = null
    private var callResumeJob: Job? = null
    private var btRouteSettleJob: Job? = null
    private var settingsObserveJob: Job? = null
    private var lastAppliedEarbudMic: Boolean? = null
    private var incomingAnnounced = false
    private var callAudioSessionActive = false
    private var wasMusicPlayingBeforeCall = false
    private var preCallMusicPackage: String? = null
    private var contactsCache: List<ContactEntry> = emptyList()
    private var activeListening = false
    @Volatile private var shuttingDown = false

    private fun shouldUseEarbudMic(): Boolean =
        settingsFlow.value.inputSource.shouldUseEarbudMic(
            earbudsConnected = btMonitor.isBluetoothHeadsetConnected(),
            musicPlaying = btMonitor.isMusicPlaying(),
            windowOrWakeActive = wakeGate.isBtScoRequestedForSpeech(),
        )

    private fun refreshMicRouting(forceRestartListening: Boolean) {
        if (shuttingDown) return
        val wantEarbud = shouldUseEarbudMic()
        val usingEarbud = btMonitor.applyInputRouting(wantEarbud)
        val changed = lastAppliedEarbudMic != usingEarbud
        lastAppliedEarbudMic = usingEarbud

        if (wantEarbud && !usingEarbud) {
            // A2DP may appear ~200-400ms before HFP/SCO registers; retry once cleanly.
            btRouteSettleJob?.cancel()
            btRouteSettleJob = scope.launch {
                delay(400L)
                if (!shuttingDown && controller.state.value is RideState.Listening) {
                    val retryWant = shouldUseEarbudMic()
                    val retryUsing = btMonitor.applyInputRouting(retryWant)
                    if (retryUsing != lastAppliedEarbudMic) {
                        lastAppliedEarbudMic = retryUsing
                        delay(200L)
                        if (!shuttingDown && controller.state.value is RideState.Listening) {
                            wakeGate.startListening()
                        }
                    }
                }
            }
            return
        }

        if ((forceRestartListening || changed) && controller.state.value is RideState.Listening) {
            btRouteSettleJob?.cancel()
            btRouteSettleJob = scope.launch {
                if (usingEarbud) delay(250L)
                if (!shuttingDown && controller.state.value is RideState.Listening) {
                    wakeGate.startListening()
                }
            }
        }
    }

    @Volatile private var skipNextShutdownGoodbye = false

    fun requestSilentShutdown() {
        skipNextShutdownGoodbye = true
    }

    fun startSession() {
        shuttingDown = false
        skipNextShutdownGoodbye = false
        pendingOp = null
        callAudioSessionActive = false
        wasMusicPlayingBeforeCall = false
        preCallMusicPackage = null
        wakeGate.setWindowMode(null)
        btMonitor.start {
            if (!shuttingDown && controller.state.value !is RideState.InCall) {
                refreshMicRouting(forceRestartListening = false)
            }
        }

        // Always allow speaking & listening via phone mic + phone speaker even if no headset is connected.
        speaker.initialize()
        speaker.setEarbudsConnected(true)
        speaker.setMutedForCall(false)

        val initialUseEarbud = shouldUseEarbudMic()
        lastAppliedEarbudMic = btMonitor.applyInputRouting(initialUseEarbud)

        settingsObserveJob?.cancel()
        settingsObserveJob = scope.launch {
            settingsFlow.map { it.inputSource }.distinctUntilChanged().drop(1).collect {
                if (!shuttingDown && controller.state.value !is RideState.InCall) {
                    refreshMicRouting(forceRestartListening = true)
                }
            }
        }

        // Start the motorcycle rev IMMEDIATELY at ENGINE START while loading contacts & Vosk in parallel!
        wakeGate.setTtsSpeaking(true)
        onPlayEngineStartRev()
        scope.launch {
            delay(1_100L)
            if (controller.state.value.isRunning && !shuttingDown) {
                speakWithCooldown("Hello Amin", SpeechPriority.COMMAND_REPLY)
            }
        }

        // Build closed grammar off main thread
        scope.launch(Dispatchers.IO) {
            val settings = settingsFlow.value
            contactsCache = contactIndex.loadContacts()
            val latinNames = contactsCache
                .filter { TextFormatters.isMostlyLatin(it.displayName) }
                .map { it.displayName }
            val aliasNames = settings.contactAliases.keys.toList()
            val allTargets = latinNames + aliasNames
            val allowEndCall = settings.callVoiceCapability == CallVoiceCapability.SUPPORTED
            wakeGate.setIncludeEndCall(allowEndCall)
            wakeGate.setKnownContactTokens(allTargets.map { GrammarBuilder.normalizeTokens(it) }.filter { it.isNotEmpty() }.toSet())
            speechEngine.setGrammar(
                GrammarBuilder.listeningPhrases(allTargets, includeEndCall = allowEndCall),
            )
            if (shuttingDown || controller.state.value !is RideState.Starting) return@launch
            lastAppliedEarbudMic = shouldUseEarbudMic()
            wakeGate.startListening()
            activeListening = true
            controller.dispatch(RideEvent.Started(earbudsPresent = true))
        }

        phoneMonitor.start { signal -> handleCallSignal(signal) }
    }

    fun shutdown() {
        if (shuttingDown) return
        shuttingDown = true
        windowTimeoutJob?.cancel()
        windowTimeoutJob = null
        incomingDelayJob?.cancel()
        incomingDelayJob = null
        callResumeJob?.cancel()
        callResumeJob = null
        btRouteSettleJob?.cancel()
        btRouteSettleJob = null
        settingsObserveJob?.cancel()
        settingsObserveJob = null
        lastAppliedEarbudMic = null
        incomingAnnounced = false
        callAudioSessionActive = false
        wasMusicPlayingBeforeCall = false
        preCallMusicPackage = null
        pendingOp = null
        wakeGate.setWindowMode(null)
        activeListening = false
        notifHoldQueue.clear()
        mediaControl.pauseForShutdown(permissionProvider().notificationListenerEnabled)
        wakeGate.stopListening()
        phoneMonitor.stop()

        if (controller.state.value is RideState.Fault || skipNextShutdownGoodbye) {
            skipNextShutdownGoodbye = false
            btMonitor.stop()
            speaker.stopAll()
            controller.dispatch(RideEvent.ShutdownComplete)
            return
        }

        // Say "Goodbye Amin", then release audio & complete shutdown.
        scope.launch {
            val spoken = CompletableDeferred<Unit>()
            speaker.speak("Goodbye Amin", SpeechPriority.COMMAND_REPLY) {
                spoken.complete(Unit)
            }
            withTimeoutOrNull(1_800L) { spoken.await() }
            btMonitor.stop()
            speaker.stopAll()
            controller.dispatch(RideEvent.ShutdownComplete)
        }
    }

    fun onWakeGateEvent(event: WakeGateEvent) {
        when (event) {
            is WakeGateEvent.CommandRecognized -> handleVoiceCommand(event.command)
            is WakeGateEvent.WindowAnswered -> handleWindowAnswer(event.command, event.kind)
            is WakeGateEvent.MicSampleAmplitude -> capabilityTester.onMicPeak(event.peak)
            is WakeGateEvent.FatalError -> {
                val reason = if (event.reason == FaultReason.MIC_UNAVAILABLE && !permissionProvider().recordAudio) {
                    FaultReason.PERMISSION_REVOKED
                } else {
                    event.reason
                }
                controller.dispatch(RideEvent.ErrorRaised(reason))
            }
        }
    }

    fun onNotificationPosted(spokenText: String) {
        val st = controller.state.value
        if (st is RideState.Listening && !speaker.isSpeaking.value) {
            diag.record(DiagEvent(now(), Subsystem.NOTIFICATIONS, DiagCode.NOTIF_SPOKEN))
            speakWithCooldown(spokenText, SpeechPriority.NOTIFICATION)
        } else if (st is RideState.InCall || st is RideState.ResponseWindow) {
            val dropped = notifHoldQueue.enqueue(spokenText, now())
            diag.record(DiagEvent(now(), Subsystem.NOTIFICATIONS, DiagCode.NOTIF_QUEUED))
            if (dropped > 0) {
                diag.record(DiagEvent(now(), Subsystem.NOTIFICATIONS, DiagCode.NOTIF_DROPPED, Outcome.REJECTED))
            }
        }
    }

    fun runCallVoiceCapabilityTest(onResult: (CallVoiceCapability) -> Unit) {
        val currentPhrases = GrammarBuilder.listeningPhrases(emptyList(), includeEndCall = true)
        speechEngine.setGrammar(currentPhrases)
        wakeGate.setIncludeEndCall(true)
        wakeGate.startListening()
        capabilityTester.runTest(
            enableTestTap = { enabled -> wakeGate.setSamplePeakTap(enabled) },
            onFinished = { result ->
                val allowEnd = result == CallVoiceCapability.SUPPORTED
                wakeGate.setIncludeEndCall(allowEnd)
                if (controller.state.value is RideState.InCall && !allowEnd) {
                    wakeGate.stopListening()
                }
                onResult(result)
            },
        )
    }

    private fun handleVoiceCommand(cmd: VoiceCommand) {
        if (cmd is VoiceCommand.EndCall && capabilityTester.status.value == com.ridemode.app.phone.CapabilityTestStatus.RUNNING_WAIT_PHRASE) {
            capabilityTester.onEndCallPhraseHeard()
            return
        }

        when (cmd) {
            VoiceCommand.StopRide -> {
                controller.dispatch(RideEvent.StopRequested(StopReason.VOICE))
            }
            VoiceCommand.Cancel -> {
                cancelPendingWindow(closeState = true)
            }
            is VoiceCommand.Call -> handleCallCommand(cmd.query)
            VoiceCommand.EndCall -> {
                if (settingsFlow.value.callVoiceCapability == CallVoiceCapability.SUPPORTED) {
                    callControl.endActiveCall()
                }
            }
            VoiceCommand.Play -> scope.launch {
                btMonitor.onExplicitPlayCommand()
                val hasNotif = permissionProvider().notificationListenerEnabled
                when (val res = mediaControl.playOrResume(settingsFlow.value.defaultPlayerPackage, hasNotif)) {
                    is MediaOpResult.PlayerLaunched -> {
                        val msg = if (res.playbackStarted) {
                            "Starting ${res.appLabel}"
                        } else {
                            "Starting ${res.appLabel}. Playback did not start"
                        }
                        speakWithCooldown(msg, SpeechPriority.COMMAND_REPLY)
                    }
                    MediaOpResult.NoMedia, MediaOpResult.NoListenerPermission ->
                        speakWithCooldown("No active media", SpeechPriority.COMMAND_REPLY)
                    MediaOpResult.Ok -> Unit
                }
                btMonitor.refreshPlaybackState()
            }
            VoiceCommand.Pause -> {
                val res = mediaControl.pause(permissionProvider().notificationListenerEnabled)
                if (res == MediaOpResult.Ok) {
                    btMonitor.onExplicitPauseCommand()
                } else {
                    speakWithCooldown("No active media", SpeechPriority.COMMAND_REPLY)
                }
            }
            VoiceCommand.Next -> {
                val res = mediaControl.next(permissionProvider().notificationListenerEnabled)
                if (res != MediaOpResult.Ok) speakWithCooldown("No active media", SpeechPriority.COMMAND_REPLY)
            }
            VoiceCommand.Previous -> {
                val res = mediaControl.previous(permissionProvider().notificationListenerEnabled)
                if (res != MediaOpResult.Ok) speakWithCooldown("No active media", SpeechPriority.COMMAND_REPLY)
            }
            VoiceCommand.VolumeUp -> mediaControl.volumeUp()
            VoiceCommand.VolumeDown -> mediaControl.volumeDown()
            VoiceCommand.Mute -> mediaControl.mute()
            VoiceCommand.Unmute -> mediaControl.unmute()
        }
    }

    private fun handleCallCommand(query: String) {
        val perms = permissionProvider()
        if (!perms.readContacts || !perms.callPhone) {
            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.PERM_MISSING, Outcome.REJECTED))
            speakWithCooldown("Call permission missing", SpeechPriority.COMMAND_REPLY)
            return
        }
        val settings = settingsFlow.value
        when (val decision = ContactMatcher.match(query, contactsCache, settings.contactAliases)) {
            is MatchDecision.Confident -> startCallOrAskSim(decision.entry)
            is MatchDecision.Ambiguous -> {
                diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_AMBIGUOUS))
                openWindow(
                    WindowKind.AMBIGUITY,
                    PendingOp.Ambiguity(decision.first, decision.second),
                    "Did you mean ${decision.first.displayName} or ${decision.second.displayName}? Say first or second.",
                )
            }
            is MatchDecision.LowConfidence -> {
                diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_CONFIRM_ASKED))
                openWindow(
                    WindowKind.CONFIRM,
                    PendingOp.Confirm(decision.candidate),
                    "Did you mean ${decision.candidate.displayName}? Yes or no.",
                )
            }
            MatchDecision.None -> {
                diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_NO_MATCH, Outcome.REJECTED))
                speakWithCooldown("Contact not found", SpeechPriority.COMMAND_REPLY)
            }
        }
    }

    private fun startCallOrAskSim(entry: ContactEntry) {
        val settings = settingsFlow.value
        val sims = callControl.availableSimSlots()
        when {
            settings.defaultSimMode == DefaultSimMode.SIM_1 -> placeCallAndAnnounce(entry, 0)
            settings.defaultSimMode == DefaultSimMode.SIM_2 -> placeCallAndAnnounce(entry, 1)
            sims.size >= 2 -> {
                diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_SIM_ASKED))
                openWindow(
                    WindowKind.SIM_CHOICE,
                    PendingOp.SimChoice(entry),
                    "Which SIM? One or two?",
                )
            }
            else -> placeCallAndAnnounce(entry, null)
        }
    }

    private fun placeCallAndAnnounce(entry: ContactEntry, simIndex: Int?) {
        speakWithCooldown("Calling ${entry.displayName}", SpeechPriority.COMMAND_REPLY) {
            val res = callControl.placeCall(entry.phoneNumber, simIndex)
            if (res != CallOpResult.Success) {
                speakWithCooldown("Could not place call", SpeechPriority.COMMAND_REPLY)
            }
        }
    }

    private fun handleWindowAnswer(cmd: WindowCommand, kind: WindowKind) {
        val op = pendingOp ?: return
        cancelPendingWindow(closeState = true)
        when (kind) {
            WindowKind.INCOMING_CALL -> if (op is PendingOp.IncomingCall) {
                when (cmd) {
                    WindowCommand.Answer -> {
                        val res = callControl.acceptIncomingCall()
                        if (res != CallOpResult.Success) {
                            speakWithCooldown("Could not answer call", SpeechPriority.COMMAND_REPLY)
                        }
                        // On success: stay silent per §4.2!
                    }
                    WindowCommand.Reject -> {
                        val res = callControl.rejectIncomingCall()
                        if (res == CallOpResult.Success) {
                            speakWithCooldown("Call rejected", SpeechPriority.COMMAND_REPLY)
                        } else {
                            speakWithCooldown("Could not reject call", SpeechPriority.COMMAND_REPLY)
                        }
                    }
                    else -> Unit
                }
            }
            WindowKind.AMBIGUITY -> if (op is PendingOp.Ambiguity) {
                when (cmd) {
                    WindowCommand.First -> startCallOrAskSim(op.first)
                    WindowCommand.Second -> startCallOrAskSim(op.second)
                    else -> Unit
                }
            }
            WindowKind.SIM_CHOICE -> if (op is PendingOp.SimChoice) {
                when (cmd) {
                    WindowCommand.One -> placeCallAndAnnounce(op.entry, 0)
                    WindowCommand.Two -> placeCallAndAnnounce(op.entry, 1)
                    else -> Unit
                }
            }
            WindowKind.CONFIRM -> if (op is PendingOp.Confirm) {
                if (cmd == WindowCommand.Yes) startCallOrAskSim(op.candidate)
            }
        }
    }

    private fun handleCallSignal(signal: CallSignal) {
        when (signal) {
            is CallSignal.Ringing -> {
                if (!callAudioSessionActive) {
                    btMonitor.refreshPlaybackStateSync()
                    preCallMusicPackage = btMonitor.activePlayingPackage()
                    wasMusicPlayingBeforeCall = preCallMusicPackage != null || btMonitor.isMusicPlaying()
                    callAudioSessionActive = true
                }
                val num = signal.incomingNumber?.takeIf { it.isNotBlank() }
                if (num != null) {
                    incomingDelayJob?.cancel()
                    incomingDelayJob = null
                    if (incomingAnnounced) return
                    incomingAnnounced = true
                    diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_INCOMING))
                    val nameOrAlias = contactIndex.lookupLatinNameByNumber(num, settingsFlow.value.contactAliases)
                    val announcement = if (nameOrAlias != null) {
                        "Incoming call from $nameOrAlias"
                    } else {
                        "Incoming call from number ${TextFormatters.formatDigitsForSpeech(num)}"
                    }
                    openWindow(
                        WindowKind.INCOMING_CALL,
                        PendingOp.IncomingCall,
                        announcement,
                        priority = SpeechPriority.INCOMING_CALL,
                    )
                } else if (!incomingAnnounced && incomingDelayJob == null) {
                    // Android often fires a first RINGING broadcast with null number ~35ms before the
                    // second broadcast containing EXTRA_INCOMING_NUMBER. Wait briefly before falling back.
                    incomingDelayJob = scope.launch {
                        delay(350L)
                        if (!incomingAnnounced) {
                            incomingAnnounced = true
                            diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_INCOMING))
                            openWindow(
                                WindowKind.INCOMING_CALL,
                                PendingOp.IncomingCall,
                                "Incoming call, number unavailable",
                                priority = SpeechPriority.INCOMING_CALL,
                            )
                        }
                    }
                }
            }
            CallSignal.Offhook -> {
                if (!callAudioSessionActive) {
                    btMonitor.refreshPlaybackStateSync()
                    preCallMusicPackage = btMonitor.activePlayingPackage()
                    wasMusicPlayingBeforeCall = preCallMusicPackage != null || btMonitor.isMusicPlaying()
                    callAudioSessionActive = true
                }
                incomingDelayJob?.cancel()
                incomingDelayJob = null
                callResumeJob?.cancel()
                callResumeJob = null
                btRouteSettleJob?.cancel()
                btRouteSettleJob = null
                incomingAnnounced = false
                cancelPendingWindow(closeState = false)
                speaker.setMutedForCall(true)
                controller.dispatch(RideEvent.CallActive)
                if (settingsFlow.value.callVoiceCapability != CallVoiceCapability.SUPPORTED) {
                    wakeGate.stopListening()
                }
            }
            CallSignal.Idle -> {
                incomingDelayJob?.cancel()
                incomingDelayJob = null
                callResumeJob?.cancel()
                btRouteSettleJob?.cancel()
                incomingAnnounced = false
                val shouldResumeMusic = wasMusicPlayingBeforeCall
                val resumeMusicPackage = preCallMusicPackage ?: settingsFlow.value.defaultPlayerPackage
                wasMusicPlayingBeforeCall = false
                preCallMusicPackage = null
                callAudioSessionActive = false
                // Close any unanswered INCOMING_CALL window so missed calls return cleanly to Listening.
                cancelPendingWindow(closeState = true)
                speaker.setMutedForCall(false)
                controller.dispatch(RideEvent.CallEnded)
                if (controller.state.value is RideState.Listening && !shuttingDown) {
                    callResumeJob = scope.launch {
                        // Give Telecom / Bluetooth ~1.1s to release call audio before resuming music & mic.
                        delay(1_100L)
                        if (controller.state.value is RideState.Listening && !shuttingDown) {
                            btMonitor.refreshPlaybackStateSync()
                            if (shouldResumeMusic && !btMonitor.isMusicPlaying()) {
                                btMonitor.onExplicitPlayCommand()
                                mediaControl.playOrResume(
                                    resumeMusicPackage,
                                    permissionProvider().notificationListenerEnabled,
                                )
                                delay(350L)
                                btMonitor.refreshPlaybackStateSync()
                            }
                            val usingEarbud = btMonitor.applyInputRouting(shouldUseEarbudMic())
                            lastAppliedEarbudMic = usingEarbud
                            if (usingEarbud) delay(250L)
                            if (controller.state.value is RideState.Listening && !shuttingDown) {
                                speechEngine.reset()
                                restoreListeningGrammar()
                                wakeGate.startListening()
                                drainHeldNotifications()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun openWindow(
        kind: WindowKind,
        op: PendingOp,
        prompt: String,
        priority: SpeechPriority = SpeechPriority.COMMAND_REPLY,
    ) {
        windowTimeoutJob?.cancel()
        pendingOp = op
        controller.dispatch(RideEvent.WindowRequested(kind))
        speechEngine.setGrammar(GrammarBuilder.windowPhrases(kind))
        wakeGate.setWindowMode(kind)
        if (kind == WindowKind.INCOMING_CALL && shouldUseEarbudMic()) {
            // If Telecom switched audio mode to MODE_RINGTONE, keep Bluetooth mic SCO active for "Accept".
            btMonitor.ensureEarbudMicRoutingActive()
            scope.launch {
                delay(250L)
                if (pendingOp === op && !shuttingDown && shouldUseEarbudMic()) {
                    btMonitor.ensureEarbudMicRoutingActive()
                }
            }
        }
        // Speak prompt, then play a short ready pip and start the 10-second response timer.
        wakeGate.setTtsSpeaking(true)
        speaker.speak(prompt, priority) {
            if (pendingOp === op) {
                onPlayReadyBeep()
                wakeGate.setTtsSpeaking(false, cooldownMs = 200L)
                windowTimeoutJob?.cancel()
                windowTimeoutJob = scope.launch {
                    delay(10_000L)
                    if (pendingOp === op) {
                        cancelPendingWindow(closeState = true)
                    }
                }
            } else {
                wakeGate.setTtsSpeaking(false, cooldownMs = 250L)
            }
        }
    }

    private fun cancelPendingWindow(closeState: Boolean) {
        windowTimeoutJob?.cancel()
        windowTimeoutJob = null
        pendingOp = null
        wakeGate.setWindowMode(null)
        restoreListeningGrammar()
        if (closeState) {
            controller.dispatch(RideEvent.WindowClosed)
        }
    }

    private fun restoreListeningGrammar() {
        val settings = settingsFlow.value
        val latinNames = contactsCache
            .filter { TextFormatters.isMostlyLatin(it.displayName) }
            .map { it.displayName }
        val aliasNames = settings.contactAliases.keys.toList()
        val allowEndCall = settings.callVoiceCapability == CallVoiceCapability.SUPPORTED
        speechEngine.setGrammar(
            GrammarBuilder.listeningPhrases(latinNames + aliasNames, includeEndCall = allowEndCall),
        )
    }

    private fun speakWithCooldown(
        text: String,
        priority: SpeechPriority,
        onDone: (() -> Unit)? = null,
    ) {
        wakeGate.setTtsSpeaking(true)
        speaker.speak(text, priority) {
            wakeGate.setTtsSpeaking(false, cooldownMs = 300L)
            onDone?.invoke()
        }
    }

    private fun drainHeldNotifications() {
        val held = notifHoldQueue.drainReady(now())
        for (text in held) {
            speakWithCooldown(text, SpeechPriority.NOTIFICATION)
        }
    }
}
