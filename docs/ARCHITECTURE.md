# Ride Mode — Architecture (Stage 2)

Status: DRAFT. No code exists yet. Claims about runtime behavior are unverified unless marked [V].

## 1. Layers and dependency direction
```
ui (Compose)  ──intents──►  state/RideController  ◄──events──  service
     ▲                           │  StateFlow<RideState>              │
     └────── observes ───────────┘                                    │
                                 ▼ commands                           ▼ owns lifecycle
   speech (WakeGate, SpeechEngine)   tts   audio   phone   media   notifications
                                 └── all report to diagnostics (no content) ──┘
core: pure Kotlin (command grammar, parser, matcher, formatters, response-window rules)
```
Rules: `ui` never holds state of its own and never talks to subsystems; `core` and the `state` reducer have no android.* imports; subsystems expose interfaces (`SpeechEngine`, `Speaker`, `CallControl`, `MediaControl`, `ContactIndex`) so tests use fakes.

## 2. RideController (single source of truth)
States: `Off`, `Starting`, `Listening`, `ResponseWindow(kind, deadline)`, `InCall`, `WaitingForEarbuds`, `Stopping`, `Fault(reason)`.

| From | Event | To | Notes |
|---|---|---|---|
| Off / Fault | UiStart (permissions OK, activity visible) | Starting → Listening or WaitingForEarbuds (by real earbud presence) | service started from activity |
| Off | UiStart (permission missing) | Off | explain + deep link |
| Listening | RideStop / UiStop / NotifStop | Stopping → Off | one `shutdown()` |
| Listening | IncomingCall | ResponseWindow(IncomingCall) | preempts any TTS |
| Listening | command needs choice | ResponseWindow(Ambiguity/Sim/Confirm) | 8–10 s |
| ResponseWindow | valid answer / cancel / timeout | Listening | timeout = cancel, no side effect |
| Listening/Window | CallActive | InCall | TTS silent; listening only if capability = Supported |
| InCall | CallEnded | Listening | |
| Listening / Window | EarbudsDisconnected | WaitingForEarbuds | stop listening, no phone-speaker speech |
| WaitingForEarbuds | EarbudsConnected | Listening | auto |
| any running | critical error | Stopping → Fault(reason) | Fault = stopped, everything released, reason shown; UiStart may leave it |
| any | process killed | (UI derives Off) | Diagnostics "Stopped by system" |

Invariant tests: every path into Off calls the same `shutdown()`; `Off` implies no mic, no TTS, no focus, no receivers (lifecycle test with fakes; real mic release verified on device).

## 3. Speech cycle (per session, epoch-guarded)
`Idle → Armed(epoch) → Hearing → Final(result) → Dispatch → Cooldown → Armed(epoch+1)`
- Every callback carries its epoch; stale epoch → dropped.
- Cooldown = TTS duration + 300 ms (self-hearing guard). Input is discarded during TTS.
- One recognizer session at a time. Failure → bounded retry (e.g. 3, exponential backoff 0.5/1/2 s) → `Fault(SttInitFailed)`. No restart loops.
- Dispatch rules: result must contain wake word "Ride" first (or be inside an open ResponseWindow using its restricted grammar), pass the word-confidence threshold, and parse to exactly one catalog command; else discard silently. Duplicate guard: (command id, 1.5 s debounce).
- VAD gate before decoding to save CPU (simple energy VAD first; measure before anything fancier).
- Grammar includes `[unk]` (see ADR-002). "Ride, stop" vs "Ride, stop music": whole-phrase grammar entries only.
- Earcon on wake word via the TTS/audio subsystem (short tone, ducking, not queued behind notifications).

## 4. Audio and TTS
- Capture: `AudioRecord`, 16 kHz mono, source = MIC (default) or Bluetooth/SCO only if user selects the earbud-mic setting. No `startBluetoothSco` otherwise.
- Output: media stream to R50i over A2DP. Focus: `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` while speaking, abandoned after.
- TTS queue priorities: IncomingCall > CommandReply > Notification; no overlap; cancel; start/done callbacks drive the Cooldown; init failure → recorded, safe state, never crash.
- No speech when `InCall` or `WaitingForEarbuds`. Earbud presence = connected A2DP/headset device in `AudioManager` output devices / BluetoothProfile state (needs BLUETOOTH_CONNECT).
- Open: incoming ring may sound on the phone speaker or earbuds and contaminate the response-window audio; effect measured on device, not worked around.

## 5. Calls (see ADR-003/004)
- Outgoing: `ContactIndex` (Latin names + aliases) → matcher → decision {Confident, Ambiguous(2), LowConfidence(1), None} → place call with chosen `PhoneAccountHandle` (Default SIM setting or ask).
- Incoming: phone-state receiver → name lookup by number (READ_CONTACTS) or digit-by-digit → ResponseWindow(IncomingCall) → `acceptRingingCall()`/`endCall()`.
- End call by voice: registered only when `CallVoiceCapability == Supported`.
- Call Voice Capability test: during a real call, sample mic for non-silence and run the grammar; recognition of the test phrase is only REPORTED (the test never ends the call). States: Supported / Unsupported / Unknown (default). Persisted with date.

## 6. Media (see COMMANDS.md PLAY ladder)
`MediaSessionManager.getActiveSessions(listenerComponent)` (needs notification access) → prefer playing session, else most recent. Control via `MediaController.transportControls`. Step 2 `KEYCODE_MEDIA_PLAY` via `AudioManager.dispatchMediaKeyEvent`; verify a session appears within a timeout; step 3 launch default player resolved through PackageManager by user-chosen package, default found by name match among launcher apps (no hard-coded package).

## 7. Notifications
Listener → filter chain (selected app, not Ongoing, not own, not group summary, dedupe by key+text hash within window) → formatter (≤140 chars; non-Latin → generic) → priority queue to TTS. Held while `InCall`, `ResponseWindow`, or command capture; hold cap 2 min, drop oldest, max 5. Content never logged.

## 8. Failure modes (per subsystem)
| Subsystem | Failure | Recovery |
|---|---|---|
| speech | model missing/corrupt, init fails | Fault(reason), UI shows, no loop |
| speech | AudioRecord read error / mic taken by another app | stop session, one bounded retry, then Fault |
| tts | engine/voice missing | log real status, no speech, Fault only if nothing else works; UI shows |
| audio | focus lost | pause speaking, resume or drop by priority |
| phone | permission revoked | feature off, announced once (not in call) |
| phone | endCall false | report honestly, no workaround |
| media | no session/player | "No active media" |
| notifications | listener disconnected | feature off, status in UI |
| service | killed by system | UI Off, Diagnostics note |
| bluetooth | R50i drops | WaitingForEarbuds |

## 9. Build and CI (Stage 3 preview)
Version Catalog + dependency locking; Gradle Wrapper committed; workflow: checkout → JDK → model download + SHA-256 check → lint → unit tests → manifest check (fail if `INTERNET` present) → assemble release → upload APK artifact; keystore from Secrets or debug-sign with a visible notice. Versions of AGP/Gradle/Kotlin/Compose: chosen from official release pages at Stage 3, not now.

## 10. Risks (ranked)
1. Wake word false accepts/rejects with a tiny model and short word "Ride" (mitigation: `[unk]`, confidence threshold, earcon; measured only on device).
2. Mic unavailable during calls → end-call-by-voice Unsupported (planned outcome, not a failure).
3. One UI battery management killing the service (onboarding guidance; only soak test tells).
4. Caller number delivery on A14 (ADR-003).
5. Phone-mic wake listening in wind/traffic (manual severity test in checklist).
6. Model hash unpinned until owner pins it (ADR-002).

## 11. Implemented in Stage 3
`state` (RideState/Event/Effect, pure RideReducer, RideController: serialised dispatch, effect-failure handling), `diagnostics` (enum-only events, ring buffer, line codec, TeeSink), `core.guarded` error boundary. InCall tracks earbud presence so the correct state is restored when the call ends. The service must send the real current earbud presence right after `Started`. Stale-running-flag detection ("Stopped by system") lands with the service in Stage 4.
