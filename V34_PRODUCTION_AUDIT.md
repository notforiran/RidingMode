# RidingMode V34 production hardening audit

V34 closes the remaining source-controlled publication gates:

- Upgraded compile/target SDK to API 36.
- Pinned Android Gradle Plugin 8.13.2, Gradle 8.13 and Build Tools 35.0.0; the committed Wrapper bootstrap JAR is independently hash-verified.
- Added predictive-back handling for API 33+ while preserving API 26-32 behavior.
- Added platform instrumentation smoke tests for startup, manifest security, cleartext denial and encrypted local-contact storage.
- Added verification emulator coverage for API 26/36 and signed-candidate coverage for API 26/30/33/36.
- Corrected release ordering so the signed candidate is created before physical-device and Play testing.
- Added `release-attestation.jar`, cryptographically signed by the protected upload key, to bind candidate version, commit, AAB hash, mapping hash, privacy URL and certificate fingerprint.
- Added mandatory physical-device JSON evidence that must identify the exact signed AAB, exact signed commit/version, required matrix and a completion time no older than 14 days.
- Added a separate public-publish approval workflow that verifies the signed attestation, physical-device report, raw Play pre-launch report and structured Play Console evidence before producing an immutable approval artifact.
- Removed manual publish checkboxes; Data Safety, microphone FGS, Internal Testing, privacy metadata and App Signing now require hash-verified structured evidence tied to the exact signed AAB.
- Prioritized incoming call notifications over ongoing calls, including decline-only incoming VoIP notifications.
- Serialized shared call-notification state, priority-contact read/modify/write operations and Android Keystore key lifecycle to close runtime races.
- Upgraded AGP to 8.13.2 while retaining the pinned Gradle 8.13/API 36 toolchain.
- Removed historical audit documents from the distribution to keep one authoritative release contract.

No source package can perform physical-device testing or obtain Google Play acceptance by itself. V34 therefore fails closed: a signed candidate may be created for Internal/Closed testing, but public-publish approval cannot be produced until external evidence is cryptographically tied to that exact AAB.

## Validation performed on the delivered source

- Source/manifest/resource contract: PASS.
- Runtime policy tests: PASS.
- Runtime flow source tests: PASS.
- Physical-device evidence validator tests: PASS.
- Structured Play evidence validator tests: PASS.
- Python, XML and GitHub Actions YAML syntax: PASS.
- GitHub Actions Bash block syntax: PASS.
- Secret, keystore, APK/AAB and native-library scan: PASS.

The local audit environment cannot download the Gradle distribution because external DNS access to `services.gradle.org` is unavailable. Consequently, the actual `lintRelease`, R8, signed AAB and emulator jobs remain mandatory CI gates and are not represented as locally executed.
