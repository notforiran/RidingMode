# Ride Mode — Rider Intercom Module

Offline, full-duplex two-rider voice intercom integrated into **Ride Mode** using **Google Nearby Connections** (`Strategy.P2P_POINT_TO_POINT`, `serviceId = com.ridemode.app.intercom.v1`) and **Concentus** pure-Java Opus (`16 kHz` mono, `20 ms` / `320` samples, `24 kbps` CBR, complexity `5`, DTX disabled). Zero internet servers, accounts, analytics, or Firebase are used.

---

## Quick Start (First-Time Pairing)

1. Connect Bluetooth earbuds/headset to each phone (pairing itself works without earbuds active, while starting an Intercom session requires Bluetooth earbuds).
2. Open **Ride Mode** -> tap the **headset button** at the top-right to open **Rider Intercom**.
3. **Rider A** optionally edits **Your Rider Name** (up to 16 chars), taps **Make me visible**, and enters a `4–12` character password twice -> tap **Start** (visible for `5:00`, auto-closes on `5` total failed attempts).
4. **Rider B** taps **Find riders**, taps Rider A's name in the list, enters the password, and taps **Connect**. Wrong password locks that device for `30 s` after `3` failed attempts.
5. Once verified, both phones save the peer key encrypted under an `AndroidKeyStore` AES-256-GCM key (`filesDir/intercom_pairs.enc`). Plaintext passwords are wiped immediately after key derivation and are never saved or logged.
6. Either rider can later tap **Forget** next to a paired rider to remove the local key.

## Riding Together (Auto-Connect & Auto-Reconnect)

1. Both riders turn **Intercom session** **ON** in Rider Intercom.
2. Any active **Ride Assistant** listening session is automatically stopped while Intercom runs (never holding microphone or Bluetooth SCO simultaneously) and restored when you tap **End session** (on return to foreground if ended from the notification).
3. The foreground notification shows `CONNECTED` / `SEARCHING FOR <Peer>` along with **Mute / Unmute** and **End** actions, and holds a partial `WakeLock` so the link stays active with screens locked in your pocket.
4. When riders drift out of range (`> 3 s` heartbeat loss or Nearby disconnect), both hear a short **disconnect tone** (`ToneArbiter` enforces a `4 s` cooldown) and the module automatically searches with backoff `1 s -> 2 s -> 3 s -> 5 s` using rotating 5-minute HMAC-SHA256 advertising tokens (`flags = 0x00`).
5. Coming back into range automatically restores voice and plays a short **connect chime**.
6. Incoming or active phone calls (`TelephonyCallback.CallStateListener`) pause Intercom capture/playout cleanly without playing a disconnect tone and resume once the call ends.

---

## Hardware & Physics Trade-offs (§2.2, §8)

- **Effective Range:** Bluetooth BR/EDR + BLE + Wi-Fi Direct via Nearby Connections typically delivers **~20–40 m** in city/traffic (riders near each other at lights or riding in staggered formation) and **~50–100 m** line-of-sight on open roads. Nearby dynamically upgrades between Bluetooth (`LOW`) and Wi-Fi Direct (`HIGH`).
- **Audio Quality vs. Music:** Because Bluetooth headset microphones (`TYPE_BLUETOOTH_SCO` / `TYPE_BLE_HEADSET`) operate in Hands-Free (`MODE_IN_COMMUNICATION`) `16 kHz` mono profile rather than stereo `A2DP`, music players cannot stay in high-fidelity stereo while full-duplex mic capture is open. If music was active before starting an Intercom session, Ride Mode resumes music automatically after `End session` releases the communication route.
- **No Phone-Mic / Speaker Fallback:** Intercom requires connected Bluetooth earbuds/headset (`requireEarbuds = true`). If earbuds disconnect mid-session, capture/playout pauses and an error banner prompts reconnection rather than falling back to the phone speaker or phone mic.
- **Local Debug Loopback:** On Idle screen (when not in a session), tap the `"Rider Intercom"` title **5 times** to reveal the `Start Audio Loopback Test (200ms)` button to test Capture -> Opus -> JitterBuffer -> Playout on a single phone with earbuds.

---

## Architecture Summary

| Component | Purpose |
|---|---|
| `intercom/security/PairingCrypto.kt` | `16`-byte IDs, PBKDF2-HMAC-SHA256 (`120,000` iter), HKDF-SHA256 `pairKey`, EndpointInfo `[1][flags][payload]`, rotating `300 s` HMAC tokens |
| `intercom/security/PairStore.kt` | Encrypted JSON in `filesDir/intercom_pairs.enc` backed by `AndroidKeyStore` AES-256-GCM |
| `intercom/net/ControlProtocol.kt` | Compact binary frames (`HelloChallenge`, `ProofJ`, `ProofH`, `Reject`, `Heartbeat`, `Ping`, `Pong`, `MuteState`) |
| `intercom/net/NearbyTransport.kt` | Isolated `ConnectionsClient` wrapper (`com.google.android.gms:play-services-nearby:19.3.0`) |
| `intercom/audio/*` | `AudioRouteManager`, `CaptureEngine` (`16 kHz` mono + AEC/NS/AGC), `ConcentusOpusCodec`, `FrameCodec`, `JitterBuffer`, `ToneGenerator`, `PlayoutEngine`, `StreamAudioPipeline`, `LoopbackTester` |
| `intercom/core/*` | `IntercomController`, `LinkStateMachine`, `ToneArbiter`, `IntercomCallObserver`, `IntercomModels` |
| `intercom/service/IntercomService.kt` | Foreground service (`microphone|connectedDevice`), notification Mute/End actions, WakeLock |

---

## Two-Phone Acceptance Test Checklist (§12)

1. Install the same signed release APK on **Phone A** and **Phone B** with Bluetooth earbuds paired to each.
2. Open Rider Intercom via the top-right headset icon and grant all Nearby / Bluetooth / Location / Mic / Phone permissions when prompted.
3. **Stage 2 Solo Check:** Tap `"Rider Intercom"` 5 times on Idle -> run **Audio Loopback Test (200ms)** -> verify spoken audio returns cleanly in your earbuds after ~200 ms without speaker bleed, then stop loopback.
4. **Stage 3 Pairing & Lockout Check:** On Phone A tap **Make me visible** (`5:00` countdown). On Phone B tap **Find riders** -> select Phone A -> enter wrong password 3 times -> verify `30 s` lockout message; wait `30 s` (or enter correct password earlier) -> verify both phones show the paired peer, kill and relaunch both apps -> confirm pairing persists -> test **Forget** + re-pair.
5. **Stage 4–5 Live Audio, Tones, Screen-Off & Range Drop:** Enable **Intercom session** on both phones -> wait for **CONNECT chime** & `CONNECTED` badge -> verify full-duplex voice clarity, **Mute mic** on A shows `(muted)` on B and stops A's voice, turn screens off in pockets -> audio keeps streaming. Walk phones apart (`~40–60 m`) until **DISCONNECT tone** + `SEARCHING`, walk back into range -> auto-reconnects with **CONNECT chime**.
6. **Stage 6 Exclusivity & Call Interrupt:** With **Ride Assistant** active on Phone A, start **Intercom session** -> Assistant stops cleanly before SCO acquires -> end Intercom -> Assistant restores cleanly. While Intercom is active, place/receive a cellular call -> state shows `PAUSED FOR CALL` (no disconnect tone) and resumes automatically when the call hangs up.
7. **Long-Run Stability:** Tap **End session** -> verify immediate stop, zero disconnect tone, music playback resumes if previously active. Open **Settings -> Diagnostics** to verify `INTERCOM_*` events appear with zero passwords, keys, or tokens logged.
