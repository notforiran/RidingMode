# ADR-001: Single Gradle module, package-per-subsystem
Status: accepted (Stage 2)
- Context: one developer, one device, CI build only. Multi-module adds build time and config with no benefit here.
- Decision: one `:app` module. Packages: core, ui, state, speech, tts, audio, phone, media, notifications, service, permissions, settings, diagnostics.
- Rule: `core`, `speech.grammar`, `phone.matching`, `state` (reducer) have NO android.* imports so they run as plain JVM unit tests.
- Manual DI: one `AppGraph` object created in `Application`, no DI framework.
