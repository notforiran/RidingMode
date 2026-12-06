# Rider Intercom Module — Stage 0 Integration Map

Generated against existing codebase at commit `1b91023` (`RideMode/`).

## 1. Build Setup & Language
- **Language:** Kotlin (built-in AGP 9.1.1 Kotlin, `kotlin = "2.2.21"`), Java 17 bytecode target.
- **Build system:** Gradle 9.3.1, AGP 9.1.1, Version Catalog `gradle/libs.versions.toml`, single `:app` module (`app/build.gradle.kts`).
- **SDK versions:** `minSdk = 31`, `compileSdk = 35`, `targetSdk = 35`, `abiFilters += "arm64-v8a"`.
- **UI toolkit:** Jetpack Compose (`composeBom = "2025.05.00"`, `activityCompose = "1.10.1"`, Material 3, manual DI via `AppGraph` in `RideApp.kt`, Coroutines `1.10.2` + `StateFlow`).
- **CI:** `.github/workflows/build.yml` (`testDebugUnitTest`, `lintRelease`, `assembleRelease`, `scripts/check_no_internet.sh`). Note: `check_no_internet.sh` fails if `"android.permission.INTERNET"` appears in any source manifest OR `"INTERNET"` appears in `aapt2 dump permissions` of the built APK.

## 2. Existing Audio & Mic Owners (Frozen)
- `speech/WakeGate.kt`: owns `AudioRecord` during Ride Assistant listening.
- `audio/AudioFocusController.kt`: owns `AudioFocusRequest` for TTS ducking.
- `audio/BluetoothAudioMonitor.kt`: owns passive `AudioDeviceCallback` and SCO/BLE communication device clearing.
- `tts/AndroidSpeaker.kt`: owns `TextToSpeech` instance.

## 3. Exact Integration Points (Section 10 Only)
1. **Home Screen & Navigation:**
   - `app/src/main/kotlin/com/ridemode/app/ui/MainScreen.kt`: add a `48.dp` touch-target headphone icon button (`contentDescription = "Rider Intercom"`) in the top-left of the header bar (`onOpenIntercom: () -> Unit`).
   - `app/src/main/kotlin/com/ridemode/app/MainActivity.kt`: add `Screen.INTERCOM` navigation state and runtime permission launcher callback for Intercom permissions; expose `isActivityVisible` via `lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)`.
2. **Manifest & Gradle:**
   - `gradle/libs.versions.toml` & `app/build.gradle.kts`: add `com.google.android.gms:play-services-nearby:19.5.1` and `io.github.jaredmdobson:concentus:1.0.2`.
   - `app/src/main/AndroidManifest.xml`: add `IntercomService` (`exported="false"`, `foregroundServiceType="microphone|connectedDevice"`) and merge required Nearby/BT/Location/Wi-Fi/Battery/WakeLock permissions (keeping `BLUETOOTH_SCAN` without `neverForLocation` and keeping all existing entries intact).
3. **Assistant Mutual Exclusivity (`RideApp.kt`):**
   - Check assistant active: `controller.state.value.isRunning` (`StateFlow<RideState>`).
   - Turn assistant OFF: `controller.dispatch(RideEvent.StopRequested(StopReason.USER_UI))`.
   - Restore assistant ON: `controller.dispatch(RideEvent.UiStart(permissionsOk = perms.essentialGranted, activityVisible = isActivityVisible()))` (respecting Android 15 visible-activity rule for microphone FGS).
4. **Phone Calls (Intercom-owned):**
   - `IntercomController` / `IntercomService` registers its own `TelephonyManager.registerTelephonyCallback` (`TelephonyCallback.CallStateListener`, API 31+) rather than modifying `phone/PhoneStateMonitor.kt`.
5. **Music Resume (`RideApp.kt` + `media/MediaControl.kt`):**
   - Expose existing `mediaControl` on `AppGraph` (or via callback `onResumeMusicIfNeeded`) to invoke `mediaControl.playOrResume(settingsFlow.value.defaultPlayerPackage, perms.notificationListenerEnabled)` after an Intercom session ends if music was active when Intercom started.
6. **Diagnostics (`diagnostics/Diagnostics.kt`):**
   - Add `Subsystem.INTERCOM` and `DiagCode.INTERCOM_*` enumerated codes to `diagnostics/Diagnostics.kt`; `intercom/diag/IntercomLog.kt` records events through `AppGraph.diagSink`, automatically surfacing them in `ui/DiagnosticsScreen.kt` with zero secrets/PII.
