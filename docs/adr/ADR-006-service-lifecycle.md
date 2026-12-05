# ADR-006: Foreground service type microphone, start only from visible UI
Status: accepted
- Service starts only from ENGINE START in the visible activity (Android 14+/15 while-in-use rule). No boot start, no background restart, no retry of FGS start from background.
- If the system kills it: UI shows Off, Diagnostics logs "Stopped by system". (Detect by persisting a "running" flag with a heartbeat timestamp; on next app open, stale flag => log it, set Off.)
- All shutdown triggers call `RideController.stop(reason)` -> single `shutdown()`: stop recognizer, release AudioRecord, stop+release TTS, abandon audio focus, unregister receivers/callbacks, cancel coroutines, remove notification, stopForeground, stopSelf.
- [U] No documented timeout for `microphone` FGS found so far (docs list others); soak test confirms.
