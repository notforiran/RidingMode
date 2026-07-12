# RidingMode V35 production build

- versionCode: `35`
- versionName: `1.0.35`
- minSdk: `26`
- compileSdk / targetSdk: `36`
- Android Gradle Plugin: `8.13.2`
- Gradle distribution: `8.13`
- Committed Wrapper bootstrap JAR: pinned and SHA-256 verified
- Java: `17`

## Local verification

```bash
python3 scripts/verify_source.py
mkdir -p build/policy-tests
javac -encoding UTF-8 -d build/policy-tests \
  app/src/main/java/com/ridingmode/app/RuntimePolicy.java \
  tools/RuntimePolicyTest.java
java -cp build/policy-tests com.ridingmode.app.RuntimePolicyTest
python3 tools/RuntimeFlowSourceTest.py
python3 tools/ReleaseEvidenceValidatorTest.py
python3 tools/PlayReleaseEvidenceValidatorTest.py
./gradlew --no-daemon --no-configuration-cache --warning-mode all \
  :app:lintRelease :app:assembleDebug :app:bundleRelease
```

`bundleRelease` is an unsigned verification bundle unless production signing variables are configured. `bundleProduction` fails closed unless all signing and public publisher metadata variables are valid.

## Production environment variables

- `RIDINGMODE_KEYSTORE_PATH`
- `RIDINGMODE_KEYSTORE_PASSWORD`
- `RIDINGMODE_KEY_ALIAS`
- `RIDINGMODE_KEY_PASSWORD`
- `RIDINGMODE_LEGAL_NAME`
- `RIDINGMODE_SUPPORT_EMAIL`
- `RIDINGMODE_PRIVACY_POLICY_URL`

GitHub Actions also requires `RIDINGMODE_KEYSTORE_BASE64` and
`RIDINGMODE_UPLOAD_CERT_SHA256` as protected Production-environment secrets. The
release workflow validates the upload-certificate SHA-256 before signing, after
signing the AAB, and again when verifying the signed release attestation.
