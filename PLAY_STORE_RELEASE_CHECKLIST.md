# Ride mode V34 Play Store release checklist

## Source-controlled and automated gates

- [x] `versionCode 34`, `versionName 1.0.34`, `targetSdk 36`, `minSdk 26`.
- [x] API 36-compatible AGP 8.13.2, Gradle 8.13 and Build Tools 35.0.0 are pinned; the committed Wrapper bootstrap JAR is hash-verified.
- [x] Release lint is configured to treat warnings as errors.
- [x] R8 and resource shrinking are enabled.
- [x] CI requires signed-AAB certificate verification and `bundletool validate`.
- [x] Verification CI runs instrumentation on API 26 and 36; the signed-candidate gate runs API 26, 30, 33 and 36.
- [x] App backup and cleartext traffic are disabled.
- [x] No `INTERNET` or broad contacts permission is requested.
- [x] Local priority contacts use Android Keystore AES-GCM encryption.
- [x] Recognition and TTS stop while cellular or VoIP call audio is active.
- [x] Candidate metadata is packaged in a JAR signed by the protected upload key.
- [x] Public approval requires the exact signed AAB hash, fresh device evidence, the raw Pre-launch report, structured Play evidence and a separate immutable approval artifact.

## Create the signed candidate

- [ ] Confirm `versionCode 34` has not already been used in Play Console.
- [ ] Run `android-release.yml` from protected `main` or `master`.
- [ ] Confirm API 36 instrumentation, `lintRelease`, R8, signing, certificate validation and `bundletool validate` pass.
- [ ] Preserve the signed AAB, `release-attestation.jar`, mapping files and SHA-256 files from the candidate artifact.
- [ ] Upload that exact signed AAB to Internal or Closed testing.

## Test that exact signed AAB on physical devices

Complete one immutable JSON report whose `testedArtifactSha256` equals the signed AAB SHA-256 from the signed attestation:

- [ ] Android 8, 10, 12, 14, 15 and 16.
- [ ] At least one Samsung device and one Xiaomi/HyperOS device.
- [ ] Single-SIM and Dual-SIM outgoing-call confirmation.
- [ ] Incoming cellular answer and decline.
- [ ] Supported VoIP CallStyle answer and decline.
- [ ] Bluetooth headset and vehicle audio routing.
- [ ] Lock screen, background, process kill and permission revocation.
- [ ] Recognition-provider unavailable/offline behavior.
- [ ] One-hour continuous Ride mode soak test with battery/thermal observations.
- [ ] Accessibility, RTL, rotation and predictive-back behavior.

The public-publish workflow verifies the report SHA-256, exact signed AAB, signed Git commit/version, required device matrix and completion time. Reports older than 14 days are rejected.

## Required Play Console gates before public rollout

- [ ] Confirm upload/app-signing certificate configuration.
- [ ] Complete Data Safety against the exact signed AAB and enabled system providers.
- [ ] Submit microphone foreground-service declaration and demonstration video.
- [ ] Verify the public HTTPS privacy policy and support details.
- [ ] Pass the Google Play pre-launch report and export immutable evidence.
- [ ] Resolve all policy, crash, ANR and compatibility findings.
- [ ] Complete `play-release-evidence.template.json` with passed Play Console results for the exact AAB.
- [ ] Run `android-publish-approval.yml` with the signed attestation, physical-device report, raw Pre-launch report and structured Play evidence.
- [ ] Confirm the immutable approval artifact references the exact signed AAB SHA-256.
- [ ] Use staged Production rollout and monitor Android vitals.
