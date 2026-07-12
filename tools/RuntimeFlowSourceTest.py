#!/usr/bin/env python3
from __future__ import annotations

import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SERVICE = (ROOT / "app/src/main/java/com/ridingmode/app/RidingForegroundService.java").read_text(encoding="utf-8")
ACTIVITY = (ROOT / "app/src/main/java/com/ridingmode/app/MainActivity.java").read_text(encoding="utf-8")
LISTENER = (ROOT / "app/src/main/java/com/ridingmode/app/MyNotificationListener.java").read_text(encoding="utf-8")
POLICY = (ROOT / "app/src/main/java/com/ridingmode/app/RuntimePolicy.java").read_text(encoding="utf-8")
CALL_MONITOR = (ROOT / "app/src/main/java/com/ridingmode/app/CallStateMonitor.java").read_text(encoding="utf-8")
MANIFEST = (ROOT / "app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
STRINGS = (ROOT / "app/src/main/res/values/strings.xml").read_text(encoding="utf-8")


def require(condition: bool, message: str) -> None:
    if not condition:
        raise AssertionError(message)


def method_body(source: str, signature_fragment: str) -> str:
    start = source.find(signature_fragment)
    require(start >= 0, f"Method not found: {signature_fragment}")
    brace = source.find("{", start)
    require(brace >= 0, f"Method body not found: {signature_fragment}")
    depth = 0
    for index in range(brace, len(source)):
        char = source[index]
        if char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
            if depth == 0:
                return source[brace + 1:index]
    raise AssertionError(f"Unclosed method: {signature_fragment}")


# Kill/restart safety.
on_start = method_body(SERVICE, "public int onStartCommand")
null_branch = re.search(
    r"if \(intent == null \|\| intent\.getAction\(\) == null\) \{(?P<body>.*?)\n\s*\}",
    on_start,
    re.S,
)
require(null_branch is not None, "Null-intent restart branch is missing")
require("updateRidingState(false)" in null_branch.group("body"),
        "Null-intent restart must clear Ride mode state")
require("stopSelf(startId)" in null_branch.group("body"),
        "Null-intent restart must stop the service")

# Permission refresh must not create a dormant service.
require("shouldStopInactiveControlRefresh(isRiding(), stopping)" in on_start,
        "Inactive call-control refresh guard is missing")
refresh_activity = method_body(ACTIVITY, "private void refreshRunningCallControls")
require("if (!RidingForegroundService.isRiding()) return;" in refresh_activity,
        "Activity must not start an inactive service for permission refresh")

# Connected calls must release microphone ownership and never claim voice hang-up.
call_state = method_body(SERVICE, "private void onAggregateCallStateChanged")
offhook = re.search(
    r"if \(state == TelephonyManager\.CALL_STATE_OFFHOOK\) \{(?P<body>.*?)\n\s*\}",
    call_state,
    re.S,
)
require(offhook is not None, "OFFHOOK call-state branch is missing")
require("stopListening()" in offhook.group("body"),
        "OFFHOOK must stop speech recognition")
require("scheduleListeningRestart" not in offhook.group("body"),
        "OFFHOOK must not restart recognition during a connected call")
start_listening = method_body(SERVICE, "private void startListening")
require("isConnectedCallActive() || outgoingCallPending" in start_listening,
        "Recognition must be blocked during connected and pending calls")
connected_call = method_body(SERVICE, "private boolean isConnectedCallActive")
require("isCallAudioActive()" in connected_call
        and "hasOngoingCallNotification()" in connected_call,
        "Connected-call guard must cover cellular and VoIP communication audio")
call_audio_fallback = method_body(SERVICE, "private void observeCallAudioFallback")
require("isCallAudioActive()" in call_audio_fallback
        and "resumeMediaAfterCompletedCall()" in call_audio_fallback,
        "Call-audio fallback must restore media after telephony or VoIP calls")
handle_command = method_body(SERVICE, "public void handleCommand")
require("if (isCallControlOnlyMode()) return;" in handle_command,
        "Connected-call mode must reject all voice commands")
require("declineIncomingCall()" in handle_command,
        "Incoming-call decline dispatch is missing")
require("private void endCall(" not in SERVICE and "CALL_ACTION_END" not in LISTENER,
        "Unsupported connected-call voice hang-up command path remains")
incoming_interaction = method_body(SERVICE, "private boolean isIncomingCallInteraction")
require("RuntimePolicy.isIncomingCallInteractionState" in incoming_interaction
        and "CALL_STATE_OFFHOOK" in incoming_interaction
        and "isCallAudioActive()" in incoming_interaction
        and "callAudioWasActive" in incoming_interaction
        and "hasOngoingCallNotification()" in incoming_interaction,
        "Connected cellular or VoIP state must override stale answerable notifications")
answer_body = method_body(SERVICE, "private void answerCall")
decline_body = method_body(SERVICE, "private void declineIncomingCall")
for call_body, label in ((answer_body, "answer"), (decline_body, "decline")):
    require("telephonyRinging" in call_body,
            f"Telecom/headset {label} fallback is not restricted to RINGING")
require("tm.endCall()" in decline_body,
        "Incoming-call decline fallback was removed")
require("if (!attempted && telephonyRinging)" in decline_body,
        "Generic headset decline fallback can affect a connected call")
require('speakSystem("Answering")' not in answer_body,
        "Post-answer TTS can leak into a synchronously connected call")
speech_call_guard = method_body(SERVICE, "private boolean isSpeechUnsafeDuringCall")
require("outgoingCallPending" in speech_call_guard
        and "isConnectedCallActive()" in speech_call_guard,
        "Central TTS guard must cover pending and connected calls")
speak_internal = method_body(SERVICE, "private void speakInternal")
require("isSpeechUnsafeDuringCall()" in speak_internal,
        "TTS is not centrally blocked during pending or connected calls")
stop_with_speech = method_body(SERVICE, "private void stopRidingModeWithSpeech")
require("stopSilentlyForCall" in stop_with_speech
        and "isSpeechUnsafeDuringCall()" in stop_with_speech,
        "Ride-mode stop can play TTS into an active call")
call_action_verification = method_body(SERVICE, "private void scheduleCallActionVerification")
require("hasActiveCallNotification()" in call_action_verification
        and "hasIncomingCallNotification()" in call_action_verification,
        "VoIP answer/decline verification relies only on telephony state")
for unsupported in ("Finish call", "End call", "Hang up"):
    require(unsupported not in STRINGS,
            f"Unsupported command is still advertised: {unsupported}")
require("Answer call" in STRINGS and "Decline call" in STRINGS,
        "Exact incoming-call commands are not advertised")
require("commandsText.setText(R.string.commands_preview)" in ACTIVITY,
        "Command preview must use a string resource")
require("Voice listening pauses after a call connects" in STRINGS,
        "Call microphone limitation is not disclosed")

# Optional confidence metadata must not disable exact high-risk fallback phrases.
trusted = method_body(SERVICE, "private String findTrustedCommand")
require("isValidRecognitionConfidence" in trusted,
        "Confidence metadata validation is missing")
require("isAllowedWithoutConfidence" in trusted,
        "Exact no-confidence fallback policy is missing")
require("confidenceAvailable && confidence < MIN_HIGH_RISK_CONFIDENCE" in trusted,
        "Reported low confidence must still be rejected")
require("isAllowedWithoutConfidence" in POLICY,
        "No-confidence policy helper is missing")

# SpeechRecognizer sessions are user-started, foreground, rate-limited, and time-bounded.
start_mode = method_body(SERVICE, "private void startForegroundMode")
require("scheduleEngineSessionTimeout()" in start_mode,
        "Engine session timeout is not scheduled")
session_timeout = method_body(SERVICE, "private void scheduleEngineSessionTimeout")
require("MAX_ENGINE_SESSION_MS" in session_timeout,
        "Engine session timeout is not bounded")
require("stopRidingModeWithSpeech" in session_timeout,
        "Engine session timeout does not stop the service")
require("engineSessionDeadlineElapsedRealtime" in session_timeout
        and "SystemClock.elapsedRealtime()" in session_timeout
        and "RuntimePolicy.hasElapsedDeadline" in SERVICE,
        "Engine session limit must use elapsed realtime and survive device sleep")
voice_watchdog = method_body(SERVICE, "private void startVoiceWatchdog")
require("engineSessionDeadlineElapsedRealtime" in voice_watchdog
        and "RuntimePolicy.hasElapsedDeadline" in voice_watchdog,
        "Voice watchdog must enforce the real-time engine deadline after device wake")
require("reserveRecognitionSession" in start_listening,
        "Recognition rate limiting is missing")
require("EXTRA_PREFER_OFFLINE" in SERVICE,
        "Offline recognition preference is missing")

# Outgoing call state must be published before Telecom callback can fire; no post-dial TTS.
place_call = method_body(SERVICE, "private void placeCall")
pending_index = place_call.find("outgoingCallPending = true")
dial_index = place_call.find("telecomManager.placeCall")
require(pending_index >= 0 and dial_index >= 0 and pending_index < dial_index,
        "Outgoing pending state must be set before Telecom.placeCall")
require('speakSystem("Calling ' not in place_call,
        "Post-dial TTS must not enter the call audio path")
require("outgoingCallPending = false" in place_call,
        "Call failure paths must clear pending state")

# Multi-SIM and timeout paths must use bounded policies.
sim_selection = method_body(SERVICE, "private boolean handlePendingSimSelection")
require("RuntimePolicy.isExpired" in sim_selection,
        "SIM selection timeout policy is missing")
require("RuntimePolicy.isSelectionAvailable" in sim_selection,
        "SIM selection bounds policy is missing")
confirmation = method_body(SERVICE, "private boolean handlePendingCallConfirmation")
require("RuntimePolicy.isExpired" in confirmation,
        "Call confirmation timeout policy is missing")

# Media restore must be gated on a real transition and previous playback.
require("RuntimePolicy.shouldRestoreMediaAfterCall" in call_state,
        "Call completion media-restore policy is missing")

# Call notifications must be actionable, not merely CATEGORY_CALL.
posted = method_body(LISTENER, "public void onNotificationPosted")
ride_gate = posted.find("if (!RidingForegroundService.isRiding())")
refresh_posted = posted.find("refreshCurrentCallNotificationFromActive")
require(ride_gate >= 0 and refresh_posted >= 0 and ride_gate < refresh_posted,
        "Call notification data is processed before Ride mode gating")
require("isActionableCallNotification(sourceNotification)" in posted,
        "Posted call notifications are not action-validated")
refresh = method_body(LISTENER, "private void refreshCurrentCallNotificationFromActive")
require("isActionableCallNotification" in refresh,
        "Active call notification refresh accepts stale/missed-call notifications")
actionable = method_body(LISTENER, "private static boolean isActionableCallNotification")
require("hasAnswerAction" in actionable
        and "hasDeclineAction" in actionable
        and "hasEndAction" in actionable,
        "Call notification validation does not require a real control action")
require("RuntimePolicy.isActionableCallNotificationState" in actionable,
        "Call notification state is not delegated to the tested runtime policy")
require("RuntimePolicy.callNotificationPriority" in refresh
        and "selectedPriority" in refresh,
        "Concurrent call notifications are not ranked safely")
require("hasIncomingCallNotification" in LISTENER
        and "currentCallIncoming" in LISTENER,
        "Decline-only incoming VoIP state is not represented")
require("CALL_STATE_LOCK" in LISTENER
        and "synchronized (CALL_STATE_LOCK)" in LISTENER,
        "Call notification state updates are not atomic")
require("Notification.FLAG_ONGOING_EVENT" in actionable
        and "notification.fullScreenIntent" in actionable,
        "Legacy call notifications are not constrained to active call UI")
require("refreshCurrentCallNotificationFromActive" in
        method_body(LISTENER, "public static boolean hasActiveCallNotification"),
        "Active call state is not periodically revalidated")
perform_action = method_body(LISTENER, "public static boolean performCallAction")
require("Fail closed" in perform_action
        and "preferredKey" in perform_action
        and "clearCurrentCallIdentity()" in perform_action,
        "Call actions may fall through to a different notification")
require("clearRuntimeStateForRideMode" in SERVICE,
        "Ride mode shutdown must clear retained runtime state")
clear_runtime_state = method_body(LISTENER, "public static void clearRuntimeStateForRideMode")
require("clearAnnouncementHistory()" in clear_runtime_state
        and "clearCurrentCallIdentity()" in clear_runtime_state
        and "cancelPendingAnnouncements()" in clear_runtime_state,
        "Ride mode shutdown must erase caller identity and notification-content history")
require("WeakReference<RidingForegroundService>" in SERVICE
        and "private static volatile RidingForegroundService activeInstance" not in SERVICE,
        "Foreground service instance must not be retained by a strong static reference")
require("WeakReference<MyNotificationListener>" in LISTENER
        and "private static volatile MyNotificationListener instance" not in LISTENER,
        "Notification listener instance must not be retained by a strong static reference")
USER_PREFERENCES = (ROOT / "app/src/main/java/com/ridingmode/app/UserPreferences.java").read_text(encoding="utf-8")
SECURE_STORE = (ROOT / "app/src/main/java/com/ridingmode/app/SecureValueStore.java").read_text(encoding="utf-8")
require("CONTACT_STORE_LOCK" in USER_PREFERENCES
        and "persistCustomContactsLocked" in USER_PREFERENCES,
        "Priority contact read-modify-write operations are not serialized")
require("KEY_LOCK" in SECURE_STORE
        and "synchronized (KEY_LOCK)" in SECURE_STORE,
        "Android Keystore key creation/reset is not serialized")

# SIM subscription changes must not poll throughout an active call.
schedule_subscription_refresh = method_body(CALL_MONITOR, "private void scheduleSubscriptionRefresh")
require("aggregateState != TelephonyManager.CALL_STATE_IDLE" in schedule_subscription_refresh
        and "mainHandler.postDelayed(this, 2000L)" not in CALL_MONITOR,
        "Subscription refresh must wait for IDLE without repeated active-call polling")
update_subscription_state = method_body(CALL_MONITOR, "private void updateSubscriptionState")
require("subscriptionRefreshPending" in update_subscription_state
        and "next == TelephonyManager.CALL_STATE_IDLE" in update_subscription_state,
        "Pending subscription refresh must resume when call state returns to IDLE")

# Contact picker must be visible and directly launchable on Android 11+.
require('android.intent.action.PICK' in MANIFEST and 'vnd.android.cursor.dir/phone_v2' in MANIFEST,
        "Contact picker package-visibility query is missing")
picker = method_body(ACTIVITY, "private void launchPhoneNumberPicker")
require("intent.resolveActivity" not in picker,
        "Contact picker still relies on package-visibility-sensitive preflight")
require("ActivityNotFoundException" in picker,
        "Contact picker must fail safely when no handler exists")


# Stable launcher navigation and Android 15 startup hardening.
require('android:enableOnBackInvokedCallback="false"' in MANIFEST,
        "Single-activity launcher must use the stable framework back path")
require("OnBackInvokedDispatcher" not in ACTIVITY
        and "requestWindowFeature" not in ACTIVITY,
        "Launcher still references fragile platform startup APIs")
require("applyApprovedFullScreenDesignSafely" in ACTIVITY
        and "registerServiceStateReceiverSafely" in ACTIVITY
        and "runStartupStep" in ACTIVITY,
        "Android 15 launcher startup hardening is incomplete")
SMOKE = (ROOT / "app/src/androidTest/java/com/ridingmode/app/ProductionSmokeTest.java").read_text(encoding="utf-8")
require("testManifestSecurityContract" in SMOKE
        and "testEncryptedContactRoundTrip" in SMOKE
        and "testEncryptedValueRejectsTampering" in SMOKE,
        "Production instrumentation smoke coverage is incomplete")

print("RuntimeFlowSourceTest: PASS")
