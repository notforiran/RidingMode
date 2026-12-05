# Ride Mode — Command Catalog (Stage 1)

All commands start with the wake word **"Ride"** (except response windows). Full sentence in one utterance is accepted ("Ride, next"). Grammar is closed: catalog phrases + Latin contact names + aliases. Out-of-catalog or low-confidence → rejected silently/short. Unprefixed speech → ignored.
Each command: accepted phrases · preconditions · expected result · reply · error conditions · acceptance test.

## Control
| Cmd | Phrases | Preconditions | Result | Reply | Errors | Acceptance |
|---|---|---|---|---|---|---|
| OFF | Ride, stop / off / power off | Listening | Single shutdown path | short tone or "Ride off" | — | Unit: same path as button + notification; mic released (lifecycle test) |
| CANCEL | Ride, cancel | pending op / window | Cancel pending op | none/very short | nothing pending → ignore | Unit: cancels ambiguity, SIM, confirm |

## Calls
| Cmd | Phrases | Preconditions | Result | Reply | Errors | Acceptance |
|---|---|---|---|---|---|---|
| CALL | Ride, call `<name>` | READ_CONTACTS, CALL_PHONE, not in call | Match Latin names + aliases. One confident hit → call. Ambiguous → "Did you mean A or B? Say first or second." Low confidence → "Did you mean X? Yes or no." SIM per setting | "Calling `<name>`" | no permission, no match, window timeout → announce, no call | Unit: matcher (exact, ambiguous, low-confidence, alias, non-Latin); no call on uncertain match |
| END CALL | Ride, end call / hang up / disconnect | active call AND Call Voice Capability = Supported | `TelecomManager.endCall()` | none during call | Unsupported → command not registered, UI states it; emergency call cannot be ended | Device test only; unverified until run |
| ANSWER / REJECT | (window, no "Ride") Answer / Accept / Pick up · Reject / Decline / Ignore | incoming call, ANSWER_PHONE_CALLS | accept or reject, 10 s window | after accept: silence | window expires → nothing, ring continues | Unit: window grammar; Device: real call |
| Incoming announce | (automatic) | READ_PHONE_STATE (+ number permission per ADR) | "Incoming call from `<name>`" or digits one by one (unknown/non-Latin) | as left | — | Unit: digit formatter, non-Latin detection |
| SIM choice | (window) one / two / cancel | Ask mode, 2 SIMs | pick SIM | "Which SIM? One or two?" | timeout → cancel | Unit |

## Media
| Cmd | Phrases | Preconditions | Result | Reply | Errors | Acceptance |
|---|---|---|---|---|---|---|
| PLAY | Ride, play / resume | Notification access for sessions | 1) resume active/recent session; 2) else `KEYCODE_MEDIA_PLAY` and check a session appears; 3) else open default offline player (JetAudio via PackageManager, no hardcoded guess) | short; "Starting JetAudio"; honest if playback didn't start | no player → "No active media" | Device: JetAudio + Telegram |
| PAUSE | Ride, pause / stop music | session | pause | — | none → "No active media" | Device |
| NEXT / PREV | Ride, next / skip · previous / back | session | skip | — | same | Device |
| VOLUME | Ride, volume up / down · mute / unmute | — | change music volume | — | — | Unit+Device |
No auto-play at Engine Start. Controlling an already-active online session (e.g. Spotify) is allowed; searching/opening online services is not.

## Notifications (automatic, not voice)
Selected apps only (default none). Read "`<App>`: `<sender>` says `<text>`", ≤ ~140 chars. Mostly non-Latin text → "New message from `<App>`" (+ sender only if Latin). Skip duplicates, Ride's own, grouped repeats, Ongoing. Hold in low-priority queue (time cap, drop oldest) during call, incoming call, response window, command capture. Never log content.

## Open risks to watch (noted, not decisions)
- "Ride" is short and confusable ("right", "I'd") → confidence threshold + earcon feedback.
- "Ride, stop" (off) vs "Ride, stop music" (pause) differ by one word; grammar must match whole phrases only.
