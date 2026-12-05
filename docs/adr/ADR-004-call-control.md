# ADR-004: Answer / reject / end call via TelecomManager
Status: accepted, device verification required
- `acceptRingingCall()` and `endCall()` need `ANSWER_PHONE_CALLS`. Both are marked deprecated since API 29 (docs point wearable companion apps to InCallService) but are not removed. `endCall()` rejects a ringing call, otherwise ends the foreground call, returns false for emergency calls and for self-managed calls (e.g. VoIP apps).
- InCallService would need the default-dialer role: replacing the phone app contradicts safety and simplicity. Rejected.
- Reject uses `endCall()` while ringing.
- Return value of `endCall()` is checked and reported; false -> honest "could not end call", no alternative attempt.
- [U] Real behavior on One UI 7 / A14: device test. Nothing is claimed to work until then.
