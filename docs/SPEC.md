# Ride Mode — Product Spec (Stage 1)

Status: DRAFT for user review. Source of truth: `RideMode_Master_Execution_Prompt.md` v1.0. Locked decisions (prompt §2) are not restated as options here.

## 1. Product
Offline voice assistant for one motorcyclist (the phone owner). Rider taps **ENGINE START**; until Off, voice commands handle calls, music and selected notifications hands-free.
- Personal use, sideload APK. Not for Google Play (no Data Safety / Privacy Policy / AAB).
- Target: Samsung Galaxy A14, Android 15 (One UI), Soundcore R50i (Bluetooth only).
- Language: English UI, English STT, English TTS.
- Build: GitHub Actions only. minSdk 31, compile/target 35.
- No `INTERNET` permission, ever.

Priorities: 1 safety/low distraction, 2 no wrong command executed, 3 truly offline, 4 stability, 5 battery/resources, 6 simple UI, 7 honesty about what works.

## 2. Scope
In: wake word "Ride", command catalog (see COMMANDS.md), outgoing/incoming calls, dual SIM, media-session control, per-app notification reading, Settings, Diagnostics, Onboarding.
Out (this version): navigation, SMS, clock/battery announcements, any online feature, any workaround for Android limits.

## 3. States (single source of truth: `RideController`, StateFlow)
`Off` → `Listening` ⇄ `Listening(ResponseWindow)` ; `InCall` ; `WaitingForEarbuds` ; `Fault(reason)`.
- ENGINE START/STOP, notification "Ride Off", and "Ride, stop" all invoke ONE shutdown path: release mic, TTS, audio focus, listeners, remove notification.
- System kills service → UI shows Off, Diagnostics logs `Stopped by system`, no auto-restart.
- Earbuds disconnect → `WaitingForEarbuds`: no speech from phone speaker, listening stopped; auto-resume on reconnect.
- ENGINE START with missing essential permission → explain + deep-link to the right setting; service not started.
- Service start only from the visible activity (Android 15 FGS-microphone rule, see PERMISSIONS.md).

## 4. Audio
- Input default: phone mic. Setting: `Phone mic (default)` / `Earbud mic (lower music quality)` with warning label.
- Output: A2DP to R50i. No SCO request except system-opened during calls or explicit user choice.
- Wake Gate: VAD → grammar-limited recognition; anything without "Ride" (or an open response window) is discarded. Only a short RAM buffer; nothing recorded or sent.
- Self-hearing guard: ignore input during TTS + 300 ms. Duplicate-command guard: command id + debounce.
- Recognition cycle is an explicit state machine with epoch tokens (stale callbacks ignored), bounded retry with backoff, no restart loops, no concurrent sessions.
- Engine: Vosk small English model, grammar mode, arm64-v8a only, model downloaded + SHA-256-verified in CI (Stage 2 ADR confirms license, coordinates, size). Behind a `SpeechEngine` interface.

## 5. Response windows (no "Ride" needed, 8–10 s, restricted grammar)
Incoming call (answer/reject sets), contact ambiguity (first/second/cancel), SIM choice (one/two/cancel), low-confidence confirm (yes/no).

## 6. TTS
Own subsystem: init, engine/voice check, priority queue (incoming call > command reply > notification), no overlap, cancel, start/end callbacks, audio focus (`MAY_DUCK`), release. Failure never crashes; goes to safe state. No speech during an active call.

## 7. Call Voice Capability gate
In-app test measures, during a real call, whether mic samples are non-silent and whether "Ride, end call" is recognized. Result Supported / Unsupported / Unknown shown in Diagnostics and checklist.
- Unsupported → end-call command not registered, UI says "End call by voice is not supported on this device", no alternative, no listening during calls.
- Until real-device result exists, nothing claims it works.

## 8. UI
Home: big ENGINE START/STOP, one real status line (Off / Listening / In call / Waiting for earbuds / Fault+reason), links to Settings and Diagnostics. Dark theme default, large targets, glove-friendly.
Onboarding: purpose, "Allow restricted settings" step before Notification Access (sideloaded APK), each permission explained BEFORE the request, Samsung battery guidance, known limits (incl. §7).
Settings: notification apps (select, default none), Default SIM (Ask / SIM 1 / SIM 2), aliases (English alias → contact; store only key + alias), Input source, default offline player (JetAudio, change allowed), permission status.
Diagnostics: controller/service state, audio in/out route, capability test results, permissions, wake counter, last errors, command latency. Logs command type + outcome only — never contact names, numbers, notification text, audio. Copy-report button. In-memory buffer + small reviewed file (max few hundred events).
Small design system (colors, type, spacing, components, states) before UI is finalized (Stage 8).

## 9. Performance budgets (provisional, to be measured on A14)
p95 end-of-utterance → action ≤ 1.5 s; Listening PSS ≤ 300 MB; idle-listening CPU < 1/3 core (record + optimize); battery %/h measured; zero leaks in long run. Misses are reported with measured values, targets not silently changed.

## 10. Error scenarios (summary; per-subsystem failure/recovery tables come in Stage 2)
| Scenario | Required behavior |
|---|---|
| RECORD_AUDIO revoked while running | Stop, state Off/Fault with reason, no crash |
| STT engine/model fails to init | Fault(reason), no retry loop beyond bounded backoff |
| TTS engine/voice missing | Log real status, safe state, no crash, UI shows it |
| Contact permission missing | Say so once (outside calls), command rejected |
| Ambiguous / low-confidence contact | Ask in response window; timeout → cancel, no call placed |
| No active media + no player | "No active media" |
| Media key sent, no session appears | Open JetAudio, say "Starting JetAudio"; if playback didn't start, say so |
| Notification access missing | Notification + media-session features disabled, status shown honestly |
| Incoming call during response window/other TTS | Incoming-call priority preempts |
| Bluetooth drop | WaitingForEarbuds, nothing from phone speaker |
| Process killed | UI shows Off; Diagnostics `Stopped by system` |
| Dual-SIM, default set | Use it; Ask mode → "Which SIM? One or two?" |
| Caller number unavailable | "Incoming call, number unavailable"; window still opens |
| Emergency call active | `endCall` cannot end it (platform rule); do not attempt workaround |

## 11. Acceptance criteria (high level; per-command detail in COMMANDS.md)
A1 Manifest has no INTERNET (CI check). A2 Start/Stop paths converge (unit + lifecycle test). A3 Dual control always in sync. A4 No command executes without "Ride"/window (unit tests incl. near-miss words). A5 Incoming call: name or digit-by-digit number read, bare answer words work only in window, silent after answer. A6 Media Play/Resume 3-step ladder. A7 Notification filter rules (select list, dedupe, no Ongoing, no own, no logging of content). A8 Diagnostics contains no personal content. A9 Capability gate result recorded. A10 Budgets measured or explained. A11 Workflow builds APK (verified by actual run). Device-dependent items are listed in `DEVICE_TEST_CHECKLIST.md` (Stage 11) and stay "unverified" until run on A14 + R50i.
