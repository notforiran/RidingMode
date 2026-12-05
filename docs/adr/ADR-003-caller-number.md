# ADR-003: Incoming caller number via READ_CALL_LOG + phone-state broadcast
Status: accepted, device verification required
- Need: read the contact name or the number for an incoming call, for contacts and non-contacts.
- Option A, CallScreeningService (role `ROLE_CALL_SCREENING`): documented as removing the READ_CALL_LOG requirement, BUT the docs describe `onScreenCall` being invoked for numbers not in the user's contacts. We need the number for contacts too (to speak the name). Rejected as the primary path.
- Option B (chosen): `READ_PHONE_STATE` + `READ_CALL_LOG`; register a runtime receiver for `TelephonyManager.ACTION_PHONE_STATE_CHANGED` inside the foreground service while Ride is on. Legacy API (number extra deprecated since API 29) but present; not removed from the SDK.
- Play policy on READ_CALL_LOG is irrelevant (sideload, personal use).
- If the number comes back null: say "Incoming call, number unavailable" and still open the answer/reject window. No other workaround.
- [U] Whether A14 / Android 15 delivers the number to this receiver: first device test item.
- Privacy: number is used in memory only; never logged (Diagnostics logs outcome type only).
