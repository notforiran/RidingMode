# Ride Mode

Personal, 100% offline Android hands-free voice assistant for motorcycle riding (target: Samsung Galaxy A14, Android 15 / One UI, Soundcore R50i Bluetooth earbuds).

- **Offline guarantee:** No `INTERNET` permission in `AndroidManifest.xml`, enforced in CI by `scripts/check_no_internet.sh` (`aapt2 dump permissions`).
- **Wake word:** `"Ride"` (closed-grammar Vosk recognition + `[unk]` rejection + word-confidence threshold).
- **Single source of truth:** `RideController` (`StateFlow<RideState>`) drives both the Compose UI and the foreground service notification.

## Build & CI (GitHub Actions)

The project is built via `.github/workflows/build.yml`:
1. Push to GitHub. The workflow caches and downloads `vosk-model-small-en-us-0.15.zip`, runs `testDebugUnitTest`, `lintRelease`, `assembleRelease`, verifies no `INTERNET` permission exists in the APK, and uploads `ridemode-apk`.
2. **Pin the Vosk model hash (first CI run):** Check the computed SHA-256 printed in the CI warning, verify it against `https://alphacephei.com/vosk/models`, and set `MODEL_SHA256` in `.github/workflows/build.yml`.
3. **Optional personal signing:** Create a `.jks` keystore (`keytool -genkeypair ...`) and add repository secrets:
   - `RIDE_KEYSTORE_BASE64` (base64 of the `.jks` file)
   - `RIDE_KEYSTORE_PASSWORD`
   - `RIDE_KEY_ALIAS`
   - `RIDE_KEY_PASSWORD`
   Without these secrets, CI signs with the debug key and prints a warning.

## Installation & Samsung One UI Setup

1. Download the `ridemode-apk` artifact from GitHub Actions and sideload it on your Galaxy A14.
2. Open **Ride Mode** and follow the in-app **Setup / Onboarding**:
   - Grant runtime permissions (Microphone, Bluetooth Connect, Notifications, Contacts, Phone, Call Log).
   - **Notification & Media Access (Android 13+ sideload rule):**
     1. Tap **Open App Info** → tap the **⋮** menu (top right) → **Allow restricted settings**.
     2. Return and tap **Open Notification Access** → enable **Ride Mode**.
   - **Samsung Battery Optimization:**
     - Tap **Open Battery Settings** (or go to *Settings → Apps → Ride Mode → Battery*) and set it to **Unrestricted** so One UI does not kill the service mid-ride.
3. Run the manual verification steps in [`docs/DEVICE_TEST_CHECKLIST.md`](docs/DEVICE_TEST_CHECKLIST.md), including the **Call Voice Capability** test during a real call.

## Documentation

- [`docs/SPEC.md`](docs/SPEC.md) — Product specification
- [`docs/COMMANDS.md`](docs/COMMANDS.md) — Voice command catalog & acceptance criteria
- [`docs/PERMISSIONS.md`](docs/PERMISSIONS.md) — Permission & compatibility matrix
- [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) — Architecture & state machine
- [`docs/adr/`](docs/adr/) — Architecture Decision Records (`ADR-001`..`ADR-009`)
- [`docs/DEVICE_TEST_CHECKLIST.md`](docs/DEVICE_TEST_CHECKLIST.md) — On-device test protocol
- [`docs/PROGRESS.md`](docs/PROGRESS.md) — Current implementation & verification status
