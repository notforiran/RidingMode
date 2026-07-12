# RidingMode V35 — Android 15 startup hardening audit

## Incident

The V34 verification APK installed on a Samsung Galaxy A14 running Android 15 but the launcher activity immediately closed. A device stack trace was unavailable, so the exact thrown exception could not be proven. The launcher path was therefore reviewed as a failure-domain and all nonessential platform integrations were removed from the critical startup path.

## Corrective changes

- Removed the redundant `requestWindowFeature()` call; the theme already provides a titleless activity.
- Removed direct `OnBackInvokedDispatcher` registration from `onCreate()` and opted this single-activity UI out of predictive-back dispatch. Back navigation remains handled through the stable framework activity callback.
- Reworked fullscreen setup for Android 15 edge-to-edge behavior and made system-bar control nonfatal.
- Made dynamic internal receiver registration nonfatal and used `RECEIVER_NOT_EXPORTED` on API 33+.
- Isolated service-state, contact-store and call-control startup synchronization so a vendor/platform exception cannot terminate the activity.
- Made receiver cleanup idempotent.
- Added debug-only on-device crash capture and recovery. Verification APKs can show and copy the previous stack trace directly on the phone without ADB. Release builds do not install the debug crash handler.
- Added Android 15 API 35 instrumentation coverage and bounded emulator startup waits so CI cannot hang indefinitely.
- Bumped the application to versionCode 35 / versionName 1.0.35.
- Added `.gitattributes` to preserve Linux-compatible line endings for Gradle and GitHub Actions files when commits are made from Windows.

## Validation performed

- Source policy verification: PASS
- Runtime flow source test: PASS
- Runtime policy Java test: PASS
- Physical-device evidence validator tests: PASS
- Play release evidence validator tests: PASS
- XML parsing: PASS
- GitHub Actions YAML parsing: PASS
- Java brace/syntax structure scan: PASS

## Remaining external gate

The signed APK/AAB must still be built by GitHub Actions. The Android 15 instrumentation job is intentionally manual and must pass before public release. The physical Samsung test remains mandatory because an OEM-specific stack trace was not available during this source review.
