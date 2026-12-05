# Permission & Compatibility Matrix (Stage 1)

Legend: [V] verified from official docs this session · [U] not yet verified, must be confirmed in Stage 2 ADR before use.

| Permission / access | Why | When requested | Status |
|---|---|---|---|
| RECORD_AUDIO (runtime) | wake word + commands | Onboarding, before ENGINE START | [V] system checks it when a microphone FGS is created (throws SecurityException otherwise) |
| FOREGROUND_SERVICE + FOREGROUND_SERVICE_MICROPHONE | Listening service, type `microphone` | manifest | [V] each FGS type needs its matching permission; [U] confirm no Android 15 timeout for `microphone` (doc excerpt lists dataSync/mediaProcessing only) |
| READ_CONTACTS | name → number matching | Onboarding | [U] |
| CALL_PHONE | place outgoing call | Onboarding | [U] |
| ANSWER_PHONE_CALLS | accept/reject incoming; `endCall()` | Onboarding | [V] `TelecomManager.endCall()` requires it; [V] cannot end emergency calls; [V] `endCall()`/`acceptRingingCall()` deprecated since API 29, not removed; ADR-004 keeps them, runtime behavior [U] |
| READ_PHONE_STATE | call state, SIM info | Onboarding | [U] confirm SIM-info needs on Android 15 at Stage 5 |
| READ_CALL_LOG | incoming number via phone-state broadcast (ADR-003) | Onboarding | decided: docs say call screening is invoked for non-contact numbers, so it cannot give contact numbers; [U] number delivery on A14 |
| BLUETOOTH_CONNECT | detect R50i connect/disconnect | Onboarding | [U] |
| POST_NOTIFICATIONS | service notification with Ride Off | Onboarding | [U] |
| Notification Listener (special access) | read selected notifications + `getActiveSessions` | Onboarding, optional | [V] sideloaded apps on Android 13+ must first use App info → ⋮ → Allow restricted settings (ADR-007); [U] exact One UI wording |
| Battery-optimization exemption | survive One UI sleeping | Onboarding, official path only | [U] choose settings-page intent vs REQUEST_IGNORE_BATTERY_OPTIMIZATIONS |
| `<queries>` MAIN/LAUNCHER intent | app picker; find offline player | manifest | decided (ADR-005); no QUERY_ALL_PACKAGES |
| INTERNET | — | never | locked decision; CI asserts absence |

## Platform facts relied on
- [V] Apps targeting API 31+ cannot start FGS from background except listed exemptions; FGS needing while-in-use permissions (microphone) must be started while the app has a visible activity (Android 14+ detail). Product flow (user taps ENGINE START) satisfies this. No background auto-restart will be attempted (prompt §3.3).
- [V] Android 15: apps can't launch a microphone FGS from a BOOT_COMPLETED receiver → no boot autostart.
- [U] Mic access during an active call on A14 → resolved only by the Call Voice Capability device test.
- [U] BT A2DP↔SCO behavior with R50i → device test.

## Compatibility
minSdk 31 / target 35 / arm64-v8a only. Exported components: only those the system requires (Notification Listener service); all others `exported=false`.
