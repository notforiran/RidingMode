# Google Play Data Safety preparation — Ride mode V35

This document describes source-controlled behavior. Final answers must be verified against the exact signed AAB and the speech-recognition/text-to-speech providers used during testing.

- No account system, advertising SDK, analytics SDK or proprietary network backend exists.
- The manifest does not request `INTERNET`.
- User-defined priority contacts remain local and are encrypted with Android Keystore-backed AES-GCM.
- Notification content is processed transiently for optional spoken announcements and is not written to an app database.
- Recent-notification deduplication and caller identity are memory-only and cleared when Ride mode stops or the listener disconnects.
- Microphone audio is consumed by the selected Android speech-recognition provider while the user-started foreground session is active.
- Voice recognition and TTS stop when connected call audio is detected.
- Call permissions are optional, contextual and requested separately from core Ride mode startup.

Provider-side processing or transmission must be disclosed according to the actual recognition/TTS provider and Play policy interpretation for the submitted AAB.
