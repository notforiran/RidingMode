# ADR-007: Notification Listener, restricted settings on sideloaded APK
Status: accepted
- Needed for both selected-app notification reading and `MediaSessionManager.getActiveSessions`.
- Android 13+ treats Notification Access as a restricted setting for sideloaded apps (not installed through a session-based installer): the toggle is greyed out until the user opens App info -> three dots -> "Allow restricted settings". Onboarding must show this step BEFORE sending the user to Notification Access. Wording on One UI may differ; checklist item.
- The listener service is the only exported component (`BIND_NOTIFICATION_LISTENER_SERVICE`).
