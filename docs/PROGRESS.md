# PROGRESS
Last updated: 2026-12-05

| Stage | Status | Evidence |
|---|---|---|
| 1 Product Spec | done | `SPEC.md`, `COMMANDS.md`, `PERMISSIONS.md` |
| 2 Architecture | done | `ARCHITECTURE.md`, `ADR-001..009` |
| 3 Foundation | done | Gradle/CI/Wrapper, `state/`, `diagnostics/`, `core/` |
| 4 Audio, TTS, Speech, Wake Gate, FGS | implemented in source; CI/device unverified | `audio/`, `tts/`, `speech/`, `service/` |
| 5 Commands, Calls, Contacts, SIM, Capability Gate | implemented in source; CI/device unverified | `core/CommandParser.kt`, `phone/`, unit tests |
| 6 Media | implemented in source; CI/device unverified | `media/MediaControl.kt` |
| 7 Notifications | implemented in source; CI/device unverified | `notifications/` + unit tests |
| 8 UI, Onboarding, Settings, Diagnostics | implemented in source; CI/device unverified | `ui/`, `settings/`, `permissions/`, `MainActivity.kt` |
| 9 System Integration | implemented in source; CI/device unverified | `RideApp.kt`, `RideCoordinator.kt`, `AndroidManifest.xml` |
| 10 Hardening & Docs | implemented in source; CI/device unverified | `DiagFileStore.kt`, `ServiceRunMarker.kt`, `README.md` |
| 11 Release Verification | ready for CI & device checklist | `.github/workflows/build.yml`, `DEVICE_TEST_CHECKLIST.md` |

## Verification State (§14)

1. **Verified in earlier Stage 3 sandbox:** Core `state/` and `diagnostics/` compiled with Kotlin 2.2.10 and passed 29 JUnit tests.
2. **Unverified (no JDK / Android SDK / Gradle / device in current Windows workspace):**
   - Full Gradle build (`testDebugUnitTest`, `lintRelease`, `assembleRelease`) with Compose, DataStore, and Vosk AAR.
   - New unit tests (`CommandParserTest`, `ContactMatcherTest`, `TextFormattersTest`, `NotificationFilterTest`, `EnergyVadTest`, `DiagFileStoreTest`) have not been executed locally yet.
   - `scripts/check_no_internet.sh` on the built APK.
   - All on-device runtime behavior on Samsung Galaxy A14 + Soundcore R50i (wake accuracy, Call Voice Capability for `End call`, Bluetooth A2DP/SCO routing, JetAudio/Telegram media control, battery/RAM/latency budgets).
3. **Owner action required:**
   - Upload `RideMode` (or `RideMode-final.zip`) to GitHub and run the `build` GitHub Actions workflow.
   - Pin `MODEL_SHA256` in `.github/workflows/build.yml` from the first CI run output.
   - Complete `docs/DEVICE_TEST_CHECKLIST.md` on the Galaxy A14 + R50i.
