# ADR-005: Package visibility via <queries>, no QUERY_ALL_PACKAGES
Status: accepted
- Need: notification app picker + locate JetAudio/offline player via PackageManager (no hard-coded package guess).
- Decision: `<queries>` with the MAIN/LAUNCHER intent. Covers apps with a launcher icon (Telegram, JetAudio). Apps without a launcher entry will not appear in the picker; accepted limitation.
- If a media session owner has no launcher entry it is still controllable via MediaController; only the picker is affected.
