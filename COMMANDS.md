# Ride mode voice commands — V35

Commands are normalized for common recognition variants. High-risk call actions require exact supported phrases and either valid confidence metadata or the restricted no-confidence policy.

- `Ride off`
- `Play music`, `Pause music`, `Next song`, `Previous song`
- `Volume up`, `Volume down`, `Volume max`
- `Mute on`, `Mute off`
- `Notification on`, `Notification off`
- `Call <saved priority contact>` followed by explicit confirmation
- `Answer call`, `Decline call` only while an incoming call is verified

Voice listening pauses after a call connects. Connected-call voice hang-up is intentionally unsupported because normal Android applications cannot reliably own the microphone during an active call.
