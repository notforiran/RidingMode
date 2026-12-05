package com.ridemode.app

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.Subsystem
import com.ridemode.app.media.AndroidMediaControl
import com.ridemode.app.permissions.PermissionChecker
import com.ridemode.app.state.RideEvent
import com.ridemode.app.state.RideState
import com.ridemode.app.state.StopReason
import com.ridemode.app.state.isRunning
import com.ridemode.app.ui.DiagnosticsScreen
import com.ridemode.app.ui.MainScreen
import com.ridemode.app.ui.OnboardingScreen
import com.ridemode.app.ui.RideModeTheme
import com.ridemode.app.ui.SettingsScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Screen { MAIN, ONBOARDING, SETTINGS, DIAGNOSTICS }

class MainActivity : ComponentActivity() {

    private var onPermissionResultCallback: (() -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        onPermissionResultCallback?.invoke()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        val graph = (application as RideApp).graph

        setContent {
            RideModeTheme {
                val scope = rememberCoroutineScope()
                val rideState by graph.controller.state.collectAsState()
                val settings by graph.settingsFlow.collectAsState()
                val route by graph.btMonitor.route.collectAsState()
                val wakeCount by graph.wakeGate.wakeCount.collectAsState()
                val lastLatency by graph.wakeGate.lastLatencyMs.collectAsState()

                var perms by remember {
                    mutableStateOf(PermissionChecker.check(this@MainActivity, graph.listenerComponent))
                }
                var screen by remember(settings.onboardingCompleted) {
                    mutableStateOf(if (settings.onboardingCompleted) Screen.MAIN else Screen.ONBOARDING)
                }

                onPermissionResultCallback = {
                    perms = PermissionChecker.check(this@MainActivity, graph.listenerComponent)
                }

                // Refresh permissions whenever returning from Android system Settings.
                DisposableEffect(this@MainActivity) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            perms = PermissionChecker.check(this@MainActivity, graph.listenerComponent)
                        }
                    }
                    this@MainActivity.lifecycle.addObserver(observer)
                    onDispose {
                        this@MainActivity.lifecycle.removeObserver(observer)
                    }
                }

                when (screen) {
                    Screen.MAIN -> MainScreen(
                        state = rideState,
                        route = route,
                        permissions = perms,
                        callVoiceCapability = settings.callVoiceCapability,
                        onEngineToggle = {
                            if (rideState.isRunning) {
                                graph.controller.dispatch(RideEvent.StopRequested(StopReason.USER_UI))
                            } else {
                                perms = PermissionChecker.check(this@MainActivity, graph.listenerComponent)
                                if (!perms.essentialGranted) {
                                    screen = Screen.ONBOARDING
                                } else {
                                    graph.controller.dispatch(
                                        RideEvent.UiStart(
                                            permissionsOk = true,
                                            activityVisible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                                        ),
                                    )
                                }
                            }
                        },
                        onOpenSettings = { screen = Screen.SETTINGS },
                        onOpenDiagnostics = { screen = Screen.DIAGNOSTICS },
                        onOpenOnboarding = { screen = Screen.ONBOARDING },
                    )

                    Screen.ONBOARDING -> OnboardingScreen(
                        permissions = perms,
                        onRequestRuntimePermissions = {
                            permissionLauncher.launch(perms.allRuntimePermissionsToRequest.toTypedArray())
                        },
                        onOpenAppInfo = { startActivity(PermissionChecker.appDetailsIntent(this@MainActivity)) },
                        onOpenNotificationAccess = {
                            startActivity(PermissionChecker.notificationListenerSettingsIntent())
                        },
                        onOpenBatterySettings = {
                            graph.diagSink.record(
                                DiagEvent(System.currentTimeMillis(), Subsystem.PERMISSIONS, DiagCode.BATTERY_EXEMPTION_REQUESTED),
                            )
                            startActivity(PermissionChecker.batteryOptimizationSettingsIntent())
                        },
                        onFinish = {
                            scope.launch {
                                graph.settingsRepo.setOnboardingCompleted(true)
                                graph.diagSink.record(
                                    DiagEvent(System.currentTimeMillis(), Subsystem.UI, DiagCode.UI_ONBOARDING_COMPLETED),
                                )
                            }
                            screen = Screen.MAIN
                        },
                    )

                    Screen.SETTINGS -> {
                        var installedApps by remember { mutableStateOf(emptyList<com.ridemode.app.media.InstalledApp>()) }
                        var contacts by remember { mutableStateOf(emptyList<com.ridemode.app.phone.ContactEntry>()) }
                        LaunchedEffect(Unit) {
                            installedApps = withContext(Dispatchers.IO) {
                                AndroidMediaControl.queryLauncherApps(this@MainActivity)
                            }
                            contacts = withContext(Dispatchers.IO) {
                                graph.contactIndex.loadContacts()
                            }
                        }
                        SettingsScreen(
                            settings = settings,
                            permissions = perms,
                            installedApps = installedApps,
                            contacts = contacts,
                            isInCall = rideState is RideState.InCall,
                            onBack = { screen = Screen.MAIN },
                            onInputSourceChange = { scope.launch { graph.settingsRepo.setInputSource(it) } },
                            onSimModeChange = { scope.launch { graph.settingsRepo.setDefaultSimMode(it) } },
                            onPlayerChange = { scope.launch { graph.settingsRepo.setDefaultPlayerPackage(it) } },
                            onToggleNotifApp = { pkg, checked ->
                                scope.launch { graph.settingsRepo.setNotificationAppSelected(pkg, checked) }
                            },
                            onAddAlias = { alias, key ->
                                scope.launch { graph.settingsRepo.setAlias(alias, key) }
                            },
                            onRemoveAlias = { alias ->
                                scope.launch { graph.settingsRepo.removeAlias(alias) }
                            },
                            onRunCallVoiceTest = {
                                graph.coordinator.runCallVoiceCapabilityTest { }
                            },
                            onOpenOnboarding = { screen = Screen.ONBOARDING },
                        )
                    }

                    Screen.DIAGNOSTICS -> DiagnosticsScreen(
                        state = rideState,
                        route = route,
                        permissions = perms,
                        callVoiceCapability = settings.callVoiceCapability,
                        wakeCount = wakeCount,
                        lastLatencyMs = lastLatency,
                        events = graph.diag.snapshot(),
                        onCopyReport = {
                            val cm = getSystemService(ClipboardManager::class.java)
                            cm.setPrimaryClip(ClipData.newPlainText("Ride Mode Diagnostics", graph.diag.report()))
                            graph.diagSink.record(
                                DiagEvent(System.currentTimeMillis(), Subsystem.UI, DiagCode.UI_REPORT_COPIED),
                            )
                        },
                        onBack = { screen = Screen.MAIN },
                    )
                }
            }
        }
    }
}
