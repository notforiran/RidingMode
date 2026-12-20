package com.ridemode.app

import android.app.Application
import android.content.ComponentName
import android.util.Log
import com.ridemode.app.audio.AudioFocusController
import com.ridemode.app.audio.BluetoothAudioMonitor
import com.ridemode.app.audio.EarconPlayer
import com.ridemode.app.diagnostics.DiagBuffer
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagFileStore
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem
import com.ridemode.app.diagnostics.TeeSink
import com.ridemode.app.intercom.audio.AudioRouteManager
import com.ridemode.app.intercom.audio.LoopbackTester
import com.ridemode.app.intercom.core.IntercomCallObserver
import com.ridemode.app.intercom.core.IntercomController
import com.ridemode.app.intercom.core.IntercomSystemBridge
import com.ridemode.app.intercom.diag.IntercomLog
import com.ridemode.app.intercom.permissions.IntercomPermissions
import com.ridemode.app.intercom.service.IntercomService
import com.ridemode.app.media.AndroidMediaControl
import com.ridemode.app.notifications.NotificationBridge
import com.ridemode.app.notifications.RideNotificationListenerService
import com.ridemode.app.permissions.PermissionChecker
import com.ridemode.app.phone.AndroidCallControl
import com.ridemode.app.phone.AndroidContactIndex
import com.ridemode.app.phone.CallVoiceCapabilityTester
import com.ridemode.app.phone.PhoneStateMonitor
import com.ridemode.app.service.RideCoordinator
import com.ridemode.app.service.RideForegroundService
import com.ridemode.app.service.ServiceRunMarker
import com.ridemode.app.settings.RideSettings
import com.ridemode.app.settings.SettingsRepository
import com.ridemode.app.speech.VoskSpeechEngine
import com.ridemode.app.speech.WakeGate
import com.ridemode.app.state.RideController
import com.ridemode.app.state.RideEffect
import com.ridemode.app.state.RideEffectHandler
import com.ridemode.app.state.RideEvent
import com.ridemode.app.state.RideState
import com.ridemode.app.state.StopReason
import com.ridemode.app.state.isRunning
import com.ridemode.app.tts.AndroidSpeaker
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Logcat sink: enumerated names only, same content as Diagnostics. */
private class LogcatSink : DiagSink {
    override fun record(event: DiagEvent) {
        Log.i("RideMode", "${event.subsystem} ${event.code} ${event.outcome}")
    }
}

/** Manual dependency graph (no DI framework). */
class AppGraph(
    val diag: DiagBuffer,
    val diagSink: DiagSink,
    val controller: RideController,
    val settingsRepo: SettingsRepository,
    val settingsFlow: StateFlow<RideSettings>,
    val btMonitor: BluetoothAudioMonitor,
    val wakeGate: WakeGate,
    val contactIndex: AndroidContactIndex,
    val listenerComponent: ComponentName,
    val runMarker: ServiceRunMarker,
    val coordinator: RideCoordinator,
    val notificationBridge: NotificationBridge,
    val intercomController: IntercomController,
    val groupIntercomController: com.ridemode.app.intercom.group.GroupIntercomController,
    val activityVisible: AtomicBoolean = AtomicBoolean(false),
)

class RideApp : Application() {
    lateinit var graph: AppGraph
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        val buffer = DiagBuffer(500)
        val fileStore = DiagFileStore(File(filesDir, "diag_ring.log"), maxEvents = 300)
        buffer.seed(fileStore.loadExisting())
        val sink = TeeSink(buffer, fileStore, LogcatSink())

        val runMarker = ServiceRunMarker(File(filesDir, "service_running.flag"))
        if (runMarker.wasRunning()) {
            // Previous foreground service was killed by the OS (ADR-006).
            sink.record(DiagEvent(System.currentTimeMillis(), Subsystem.SERVICE, DiagCode.STOPPED_BY_SYSTEM, Outcome.ERROR))
            runMarker.clear()
        }

        val defaultUncaught = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                sink.record(DiagEvent(System.currentTimeMillis(), Subsystem.SERVICE, DiagCode.FAULT_SERVICE_ERROR, Outcome.ERROR))
                fileStore.flush()
                runMarker.clear()
            } catch (_: Exception) {
            }
            defaultUncaught?.uncaughtException(thread, throwable)
        }

        val settingsRepo = SettingsRepository(this)
        val settingsFlow = settingsRepo.settings.stateIn(
            appScope,
            SharingStarted.Eagerly,
            RideSettings(),
        )
        val listenerComponent = ComponentName(this, RideNotificationListenerService::class.java)

        lateinit var coordinator: RideCoordinator
        lateinit var controller: RideController

        controller = RideController(
            handler = RideEffectHandler { effect ->
                when (effect) {
                    RideEffect.StartService -> startForegroundService(RideForegroundService.startIntent(this))
                    is RideEffect.RunShutdown -> coordinator.shutdown()
                    RideEffect.ShowPermissionHelp -> Unit
                }
            },
            diag = sink,
        )

        val focusController = AudioFocusController(this, sink)
        val earcon = EarconPlayer(sink)
        var speakerRef: AndroidSpeaker? = null
        val btMonitor = BluetoothAudioMonitor(
            context = this,
            diag = sink,
            listenerComponent = listenerComponent,
            isOwnGuidancePlaying = { (speakerRef?.isSpeaking?.value == true) || earcon.isPlaying },
        )
        val speechEngine = VoskSpeechEngine(this, sink)
        lateinit var wakeGate: WakeGate
        wakeGate = WakeGate(
            engine = speechEngine,
            earcon = earcon,
            diag = sink,
            scope = appScope,
            onEvent = { ev -> coordinator.onWakeGateEvent(ev) },
            preferredInputProvider = {
                if (btMonitor.isBluetoothHeadsetConnected()) {
                    btMonitor.findBluetoothInputDevice()
                } else {
                    null
                }
            },
            builtInMicProvider = {
                btMonitor.findBuiltInMicDevice()
            },
            shouldUseBtScoProvider = {
                settingsFlow.value.inputSource.shouldUseEarbudMic(
                    earbudsConnected = btMonitor.isBluetoothHeadsetConnected(),
                    musicPlaying = btMonitor.isMusicPlaying(),
                    windowOrWakeActive = wakeGate.isBtScoRequestedForSpeech(),
                )
            },
            onSwitchBtRoute = { useEarbud ->
                btMonitor.applyInputRouting(useEarbud)
            },
            onCaptureClosed = {
                if (!controller.state.value.isRunning) {
                    btMonitor.clearEarbudMicRouting()
                }
            },
        )
        val speaker = AndroidSpeaker(
            context = this,
            focus = focusController,
            diag = sink,
            scope = appScope,
            onCooldownNeeded = { ms -> wakeGate.setTtsSpeaking(false, cooldownMs = ms) },
        ).also { speakerRef = it }
        val contactIndex = AndroidContactIndex(this)
        val callControl = AndroidCallControl(this, sink)
        val phoneMonitor = PhoneStateMonitor(this)
        val capabilityTester = CallVoiceCapabilityTester(settingsRepo, sink, appScope)
        val mediaControl = AndroidMediaControl(this, listenerComponent, sink)

        coordinator = RideCoordinator(
            controller = controller,
            speechEngine = speechEngine,
            wakeGate = wakeGate,
            speaker = speaker,
            btMonitor = btMonitor,
            phoneMonitor = phoneMonitor,
            callControl = callControl,
            contactIndex = contactIndex,
            capabilityTester = capabilityTester,
            mediaControl = mediaControl,
            settingsFlow = settingsFlow,
            permissionProvider = { PermissionChecker.check(this, listenerComponent) },
            onPlayEngineStartRev = { earcon.playEngineStartRev() },
            onPlayReadyBeep = { earcon.playReadyBeep() },
            diag = sink,
            scope = appScope,
        )

        val notificationBridge = NotificationBridge(
            ownPackage = packageName,
            appLabelResolver = { pkg ->
                try {
                    val info = packageManager.getApplicationInfo(pkg, 0)
                    packageManager.getApplicationLabel(info).toString()
                } catch (_: Exception) {
                    pkg
                }
            },
            onSpeakOrHold = { spoken -> coordinator.onNotificationPosted(spoken) },
            selectedAppsProvider = { settingsFlow.value.selectedNotificationApps },
            isRideActiveProvider = { controller.state.value.isRunning && controller.state.value !is RideState.Starting },
        )

        val activityVisibleFlag = AtomicBoolean(false)
        val audioManager = getSystemService(android.media.AudioManager::class.java)
        val intercomLog = IntercomLog(sink)
        val intercomRouteManager = AudioRouteManager(this, intercomLog)
        val loopbackTester = LoopbackTester(intercomRouteManager, intercomLog, appScope)
        val streamPipeline = com.ridemode.app.intercom.audio.StreamAudioPipeline(
            routeManager = intercomRouteManager,
            log = intercomLog,
            inputSourceProvider = { settingsFlow.value.inputSource },
        )
        val pairStore = com.ridemode.app.intercom.security.PairStore(this)
        val nearbyTransport = com.ridemode.app.intercom.net.NearbyTransport(this)
        val callObserver = IntercomCallObserver(this)
        val systemBridge = object : IntercomSystemBridge {
            override fun isAssistantActive(): Boolean = controller.state.value.isRunning

            override fun stopAssistant() {
                coordinator.requestSilentShutdown()
                controller.dispatch(RideEvent.StopRequested(StopReason.USER_UI))
            }

            override fun restoreAssistant() {
                val p = PermissionChecker.check(this@RideApp, listenerComponent)
                controller.dispatch(RideEvent.UiStart(permissionsOk = p.essentialGranted, activityVisible = activityVisibleFlag.get()))
            }

            override fun isActivityVisible(): Boolean = activityVisibleFlag.get()

            override fun isMusicPlaying(): Boolean = audioManager?.isMusicActive == true

            override fun resumeMusicIfNeeded() {
                appScope.launch {
                    val p = PermissionChecker.check(this@RideApp, listenerComponent)
                    mediaControl.playOrResume(settingsFlow.value.defaultPlayerPackage, p.notificationListenerEnabled)
                }
            }

            override fun startCallObserver(onCallStateChanged: (Int) -> Unit) {
                callObserver.start(onCallStateChanged)
            }

            override fun stopCallObserver() {
                callObserver.stop()
            }
        }
        lateinit var groupIntercomController: com.ridemode.app.intercom.group.GroupIntercomController
        lateinit var intercomController: IntercomController

        intercomController = IntercomController(
            log = intercomLog,
            scope = appScope,
            preconditionsProvider = { IntercomPermissions.check(this) },
            startForegroundService = { startForegroundService(IntercomService.startIntent(this)) },
            loopbackTester = loopbackTester,
            pairStore = pairStore,
            transport = nearbyTransport,
            audioPipeline = streamPipeline,
            systemBridge = systemBridge,
            initialAudioOutput = settingsFlow.value.intercomAudioOutput,
            onPersistAudioOutput = { out -> appScope.launch { settingsRepo.setIntercomAudioOutput(out) } },
            onBeforeStartDuoSession = {
                if (groupIntercomController.state.value.isSessionActive) {
                    groupIntercomController.leaveOrEndGroup(restoreAssistant = false)
                }
            },
        )
        val groupAudioPipeline = com.ridemode.app.intercom.group.GroupAudioPipeline(
            routeManager = intercomRouteManager,
            log = intercomLog,
            inputSourceProvider = { settingsFlow.value.inputSource },
        )
        val groupNearbyTransport = com.ridemode.app.intercom.group.GroupNearbyTransport(this)
        groupIntercomController = com.ridemode.app.intercom.group.GroupIntercomController(
            log = intercomLog,
            scope = appScope,
            preconditionsProvider = { IntercomPermissions.check(this) },
            startForegroundService = { startForegroundService(IntercomService.startIntent(this)) },
            transport = groupNearbyTransport,
            audioPipeline = groupAudioPipeline,
            systemBridge = systemBridge,
            localDeviceIdHexProvider = { pairStore.deviceIdHex() },
            displayNameProvider = { intercomController.state.value.displayName },
            initialAudioOutput = settingsFlow.value.intercomAudioOutput,
            onPersistAudioOutput = { out -> appScope.launch { settingsRepo.setIntercomAudioOutput(out) } },
            onBeforeStartGroupSession = {
                if (intercomController.state.value.isSessionActive) {
                    intercomController.endSessionWithoutAssistantRestore()
                }
            },
        )
        appScope.launch {
            settingsFlow
                .map { it.intercomAudioOutput }
                .distinctUntilChanged()
                .collect { out ->
                    if (intercomController.state.value.audioOutput != out) {
                        intercomController.setAudioOutput(out, persist = false)
                    }
                    if (groupIntercomController.state.value.audioOutput != out) {
                        groupIntercomController.setAudioOutput(out, persist = false)
                    }
                }
        }

        graph = AppGraph(
            diag = buffer,
            diagSink = sink,
            controller = controller,
            settingsRepo = settingsRepo,
            settingsFlow = settingsFlow,
            btMonitor = btMonitor,
            wakeGate = wakeGate,
            contactIndex = contactIndex,
            listenerComponent = listenerComponent,
            runMarker = runMarker,
            coordinator = coordinator,
            notificationBridge = notificationBridge,
            intercomController = intercomController,
            groupIntercomController = groupIntercomController,
            activityVisible = activityVisibleFlag,
        )
        // Pre-warm TTS, live audio-route monitor, and Vosk asset unpack (no mic/service active)
        btMonitor.observePassive()
        speaker.initialize()
        appScope.launch(Dispatchers.IO) {
            runCatching { speechEngine.unpackIfNeeded() }
        }
        sink.record(DiagEvent(System.currentTimeMillis(), Subsystem.APP, DiagCode.APP_CREATED))
    }
}
