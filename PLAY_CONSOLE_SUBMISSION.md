# Ride mode V34 Play Console submission

Ride mode is a user-started foreground riding assistant. While active, it uses the microphone for explicit voice commands, announces eligible notifications through the configured text-to-speech provider, controls media, and can place or manage calls only after the user separately grants contextual call permissions.

Voice recognition stops when cellular or VoIP call audio becomes active. The app does not advertise or implement voice hang-up during a connected call. Priority contacts are selected or entered by the user and stored locally with Android Keystore-backed AES-GCM encryption.

The app has no proprietary backend, analytics SDK, advertising SDK or Android `INTERNET` permission. Speech recognition and text-to-speech are Android system/provider capabilities; Play Console disclosures must reflect the exact providers and device configuration used for release testing.

The microphone foreground service begins only after an explicit user action, displays an ongoing notification, has a bounded session, and can be stopped from the app or notification. The public privacy-policy URL, legal publisher name and support email are injected only through protected release variables and verified by CI.
