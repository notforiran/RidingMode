# RidingMode V35 GitHub Actions

## Verification workflow

`.github/workflows/android-build.yml` runs source-policy tests, runtime-policy tests, release lint with warnings as errors, R8/resource shrinking, unsigned AAB validation, and instrumentation smoke tests on Android API 26 and API 36.

Artifacts:

- `RidingMode-V35-verification-build`
- `RidingMode-V35-instrumentation-api-26`
- `RidingMode-V35-instrumentation-api-36`

## Signed production-candidate workflow

`.github/workflows/android-release.yml` requires:

- protected `main` or `master` branch;
- Production environment approval;
- instrumentation tests on API 26, 30, 33 and 36;
- protected signing secrets and expected certificate fingerprint;
- reachable HTTPS privacy policy containing the configured legal name and support email;
- successful `lintRelease`, R8, signing, certificate verification and `bundletool validate`.

It creates the exact signed AAB first and emits `release-attestation.jar`. That attestation contains the candidate metadata and is signed with the protected upload key, so later approval cannot substitute a different AAB, commit or certificate. The workflow creates `RidingMode-V35-signed-production-candidate`; it does not grant public-publish approval.

## Public-publish approval workflow

After the exact signed AAB is uploaded to Internal or Closed testing, complete physical-device testing against that exact AAB and export the Google Play pre-launch report. `.github/workflows/android-publish-approval.yml` then:

- verifies the signed release-attestation JAR and its upload-certificate fingerprint;
- obtains the authoritative AAB SHA-256, version and Git commit from signed metadata;
- validates the physical-device report against that exact signed AAB;
- enforces a 14-day device-report window and a 30-day candidate-approval window;
- verifies the raw pre-launch report file and all supplied SHA-256 values;
- validates a structured Play evidence JSON tied to the same AAB, commit, version, pre-launch report, publisher identity and upload certificate;
- requires passed Pre-launch status with zero blocking issues, crashes and ANRs, Internal Testing availability, completed Data Safety, accepted microphone FGS declaration/video, verified privacy metadata and configured Play App Signing.

The resulting approval artifact is the final auditable public-publish gate.
