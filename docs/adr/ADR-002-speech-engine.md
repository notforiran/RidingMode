# ADR-002: Vosk small English model, grammar mode, behind `SpeechEngine`
Status: accepted, with unverified items
- Library: `com.alphacephei:vosk-android`, Apache-2.0 (POM on Maven Central). Version 0.3.75 seen on Central on 2026-12-05; pin the exact version in the Version Catalog at Stage 3 and re-check it resolves in CI.
- Model: `vosk-model-small-en-us-0.15` (~41 MB, Apache-2.0 per Vosk models page and mirrors). Not committed to Git.
- Delivery: CI downloads it, checks SHA-256, unpacks into assets. Runtime needs no network.
- SHA-256: NOT verified. Third-party mirrors list different files/sizes (zip vs. tar.gz repackaging), so none is trusted. Procedure: first CI run is set to print the hash and fail; the owner compares it with alphacephei.com/vosk/models and pins it in the workflow (`MODEL_SHA256`). Until pinned, the build is not reproducible and this is reported as such.
- Grammar design (important): a closed grammar forces the recognizer to map ANY speech onto the nearest phrase. The grammar MUST include the `[unk]` token so out-of-grammar speech maps to unknown, and results must be read with word-level confidence (`setWords(true)`) with a threshold. Without this, ordinary speech triggers commands. Unit-tested via a fake engine; real accuracy only on device.
- Dynamic contact names change the grammar -> recognizer is rebuilt on contact/alias change, never while a session is active. [U] confirm the small model accepts runtime grammar (device/emulator-free JVM test is not possible; first on-device smoke test).
- Only `arm64-v8a` packaged.
- Rejected for now: on-device `SpeechRecognizer` (restart loops, beeps, language-pack dependence; Stage 1 reasoning). Revisit only with measurements.
