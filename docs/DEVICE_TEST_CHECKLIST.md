# Device Test Checklist — Galaxy A14 (Android 15 / One UI) + Soundcore R50i

Record every result honestly. Do not mark a feature as working until tested on the target hardware.

| # | Test Case | Steps | Expected Result | Result (Pass/Fail, Measured, Notes) |
|---|---|---|---|---|
| 1 | **Clean Install & Offline Proof** | Install release APK via sideload. Open App Info → Permissions. | No Network/Internet permission exists. App launches into Onboarding. | |
| 2 | **Restricted Settings & Permissions** | Follow Onboarding: grant runtime permissions, App Info → ⋮ → Allow restricted settings → enable Notification Access, set Battery to Unrestricted. | All essential permissions granted; Notification Access enabled; Battery Unrestricted. | |
| 3 | **Default Audio Input & Music Quality** | Connect R50i. Start JetAudio music. Tap **ENGINE START**. | Music stays on A2DP (high quality, no HFP/SCO degradation). Diagnostics shows `Phone mic (A2DP safe)` and `Bluetooth A2DP`. | |
| 4 | **Dual Control Sync** | Tap **ENGINE START**, then tap **Ride Off** in the notification. Start again, say `"Ride, stop"`. Start again, tap **ENGINE STOP**. | All 3 paths return UI & notification to `Off` immediately and release the microphone. | |
| 5 | **Wake Word in Wind & Traffic** | Test at idle, light wind, and riding speed (manual intensity). Speak normal conversation without `"Ride"`, then say `"Ride, next"`. | Conversation without `"Ride"` is ignored; `"Ride, next"` plays a short earcon and skips track. Record false accepts / misses. | |
| 6 | **Screen Off Listening** | With `Listening` active, lock the phone screen for 5 minutes, then say `"Ride, pause"`. | Command is recognized with screen off and pauses playback. | |
| 7 | **Outgoing Call & Ambiguity** | Say `"Ride, call <unique Latin name>"`. Then test a shared first name (e.g. `"John"`) and say `"first"`. | Unique match dials (or asks SIM if Ask mode). Ambiguous match asks `"Did you mean A or B? Say first or second."` and dials after `"first"`. | |
| 8 | **Non-Latin Alias** | In Settings, map `"mom"` to a Persian contact. Say `"Ride, call mom"`. | Resolves and dials the mapped contact. | |
| 9 | **Dual SIM Choice** | Set Default SIM to `Ask each time`. Call a contact. Say `"one"` or `"two"`. | Asks `"Which SIM? One or two?"` and places call on chosen SIM. | |
| 10 | **Incoming Call & Answer** | Receive a call from (a) Latin contact, (b) unknown/Persian number. Say `"Answer"`. | (a) Speaks `"Incoming call from <name>"`; (b) reads digits one-by-one. After `"Answer"`, call connects and assistant stays silent. | |
| 11 | **Call Voice Capability Gate (`End Call`)** | During an active call, open Settings → tap **Test "Ride, end call" now** and speak `"Ride, end call"`. | Test does NOT hang up. Reports `Supported` or `Unsupported`. If `Unsupported`, UI displays notice and no workaround is used. | |
| 12 | **End Call by Voice (only if #11 = Supported)** | During a real call with screen off and R50i connected, say `"Ride, end call"`. | Active call ends cleanly without audio glitches. | |
| 13 | **Media: JetAudio & Telegram** | Test `"Ride, play"` with (a) paused Telegram audio, (b) no session (launches JetAudio), (c) `"Ride, pause"`, `"next"`, `"previous"`, `"volume up/down"`, `"mute/unmute"`. | Resumes Telegram when active/paused; launches JetAudio if no session; reports honestly if playback didn't start. | |
| 14 | **Selected Notifications** | Select Telegram in Settings (leave others unchecked). Receive (a) English message, (b) Persian message. Receive an unselected app notification. | (a) Speaks `"Telegram: <sender> says <text>"`; (b) speaks `"New message from Telegram"`; unselected app is silent. | |
| 15 | **Bluetooth Disconnect / Reconnect** | While `Listening`, put R50i in case (disconnect). Wait 10s, then take earbuds out (reconnect). | State becomes `Waiting for earbuds`, mic stops, no phone-speaker TTS. On reconnect, resumes `Listening` automatically. | |
| 16 | **1-Hour Soak & Budgets** | Ride/listen for 60 minutes. Check `adb shell dumpsys meminfo com.ridemode.app`, battery %, and Diagnostics latency. | Target: latency ≤ 1.5s p95, RAM ≤ 300 MB PSS, zero leaks/crashes. Record actual numbers below. | |
