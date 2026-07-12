# Ride mode privacy policy source — version 1.0.35

The production publisher must host an HTTPS version containing the exact legal publisher name and public support email configured in protected release variables. CI verifies that the live page contains both values before creating a signed production candidate.

Ride mode processes microphone audio only during a user-started foreground session to recognize supported commands through the device's configured Android speech-recognition provider. Recognition stops during connected cellular or VoIP call audio and when Ride mode is turned off.

Priority contacts are chosen or entered by the user. They are stored only on the device using Android Keystore-backed AES-GCM encryption. Ride mode does not request broad read-contacts access. Notification content may be processed transiently for optional spoken announcements, but it is not persisted in an app database or transmitted to a Ride mode server.

Version 1.0.35 contains no advertising SDK, analytics SDK, account system, proprietary backend or Android `INTERNET` permission. Ride mode does not sell user data. Android speech-recognition and text-to-speech providers are independent services and may process data according to their own settings and policies.

Users can stop Ride mode at any time, revoke permissions in Android settings, disable notification access, and remove locally stored priority contacts from the app.
