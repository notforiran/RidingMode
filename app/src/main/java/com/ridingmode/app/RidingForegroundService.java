package com.ridingmode.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.session.MediaController;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telephony.PhoneNumberUtils;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Log;
import android.view.KeyEvent;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RidingForegroundService extends Service implements TextToSpeech.OnInitListener {
    public static final String ACTION_START = "com.ridingmode.app.action.START";
    public static final String ACTION_STOP = "com.ridingmode.app.action.STOP";
    public static final String ACTION_REFRESH_CALL_CONTROLS = "com.ridingmode.app.action.REFRESH_CALL_CONTROLS";
    public static final String ACTION_STATE_CHANGED = "com.ridingmode.app.action.STATE_CHANGED";
    public static final String INTERNAL_STATE_PERMISSION = "com.ridingmode.app.permission.INTERNAL_STATE";

    private static final String TAG = "RidingModeService";
    private static final int NOTIF_ID = 12345;
    private static final String CHANNEL_ID = "riding_mode_channel_v3";
    private static final String LEGACY_CHANNEL_ID = "riding_mode_channel_v2";
    private static final int CONTACT_PAGE_SIZE = 2;
    private static final long NOISE_RESTART_DELAY_MS = 1700L;
    private static final long RECOGNITION_SESSION_TIMEOUT_MS = 18000L;
    private static final long INITIAL_LISTEN_DELAY_MS = 2200L;
    private static final long OUTGOING_CALL_START_TIMEOUT_MS = 15000L;
    private static final long CALL_ACTION_VERIFY_DELAY_MS = 3000L;
    private static final long CALL_CONFIRMATION_TIMEOUT_MS = 18000L;
    private static final long SIM_SELECTION_TIMEOUT_MS = 18000L;
    private static final long RECENT_MEDIA_PLAYBACK_WINDOW_MS = 8000L;
    private static final long RECOGNITION_RATE_WINDOW_MS = 60000L;
    private static final int MAX_RECOGNITION_SESSIONS_PER_WINDOW = 18;
    private static final long RECOGNITION_CIRCUIT_BREAK_MS = 12000L;
    private static final long MAX_ENGINE_SESSION_MS = 2L * 60L * 60L * 1000L;
    private static final float MIN_HIGH_RISK_CONFIDENCE = 0.55f;

    private static volatile boolean isRiding = false;
    private static volatile WeakReference<RidingForegroundService> activeInstanceRef =
            new WeakReference<>(null);

    private AudioManager audioManager;
    private SpeechRecognizer speechRecognizer;
    private Intent speechIntent;
    private TextToSpeech tts;
    private boolean ttsReady;
    private volatile Handler mainHandler;
    private Runnable restartRunnable;
    private Runnable voiceWatchdogRunnable;
    private Runnable speechWatchdogRunnable;
    private Runnable recognitionTimeoutRunnable;
    private Runnable mediaRestoreRunnable;
    private Runnable outgoingCallWatchdogRunnable;
    private Runnable callActionVerificationRunnable;
    private Runnable callConfirmationTimeoutRunnable;
    private Runnable simSelectionTimeoutRunnable;
    private Runnable engineSessionTimeoutRunnable;
    private TelephonyManager telephonyManager;
    private CallStateMonitor callStateMonitor;
    private ExecutorService contactExecutor;
    private AudioFocusRequest speechAudioFocusRequest;
    private boolean speechAudioFocusHeld;
    private boolean mediaWasPlayingBeforeListen;
    private boolean mediaRestoreAttempted;
    private int mediaRestoreRetries;
    private boolean callFlowMediaWasPlaying;
    private boolean outgoingCallPending;
    private boolean callAudioWasActive;
    private boolean restoreMediaWhenStopping;
    private boolean stopAfterCurrentSpeech;
    private boolean speechOutputActive;
    private boolean foregroundPromoted;
    private boolean recognitionSessionActive;
    private boolean stopping;
    private boolean usingOnDeviceRecognizer;
    private boolean onDeviceFallbackAttempted;
    private String activeUtteranceId;
    private boolean contactLookupInProgress;
    private int contactLookupGeneration;
    private int incomingCallAnnouncementGeneration;
    private int recognitionErrorCount;
    private int recognizerGeneration;
    private int recognitionSessionToken;
    private final ArrayDeque<Long> recognitionSessionStarts = new ArrayDeque<>();
    private long recognitionCircuitOpenUntil;
    private int consecutiveRecognitionFailures;
    private long utteranceCounter;
    private long engineSessionDeadlineElapsedRealtime;
    private int currentCallState = TelephonyManager.CALL_STATE_IDLE;
    private String lastHandledCommand = "";
    private long lastHandledCommandAt;
    private long suppressListeningUntilMillis;
    private long lastKnownMediaPlayingAt;

    private List<ContactMatch> pendingContactMatches;
    private int pendingContactPage;
    private PendingCallRequest pendingCallRequest;
    private PendingCallConfirmation pendingCallConfirmation;

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstanceRef = new WeakReference<>(this);
        mainHandler = new Handler(Looper.getMainLooper());
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        telephonyManager = (TelephonyManager) getSystemService(TELEPHONY_SERVICE);
        contactExecutor = Executors.newSingleThreadExecutor();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) {
            updateRidingState(false);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_REFRESH_CALL_CONTROLS.equals(action)) {
            if (RuntimePolicy.shouldStopInactiveControlRefresh(isRiding(), stopping)) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            if (!stopping) refreshCallControls();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            stopRidingModeWithSpeech("Ride mode off");
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            startForegroundMode();
        } else {
            updateRidingState(false);
            stopSelf(startId);
        }
        return START_NOT_STICKY;
    }

    private static RidingForegroundService getActiveInstance() {
        WeakReference<RidingForegroundService> reference = activeInstanceRef;
        return reference == null ? null : reference.get();
    }

    public static boolean isRiding() {
        return isRiding && getActiveInstance() != null;
    }

    public static boolean canAnnounceNotifications() {
        RidingForegroundService service = getActiveInstance();
        return service != null
                && isRiding()
                && !service.stopping
                && !service.isCallInteractionActive()
                && !MyNotificationListener.hasActiveCallNotification()
                && !UserPreferences.isMuted(service)
                && UserPreferences.areNotificationsEnabled(service);
    }

    private void updateRidingState(boolean active) {
        isRiding = active;
        if (!active) MyNotificationListener.clearRuntimeStateForRideMode();
        Intent stateIntent = new Intent(ACTION_STATE_CHANGED);
        stateIntent.setPackage(getPackageName());
        sendBroadcast(stateIntent, INTERNAL_STATE_PERMISSION);
    }


    public static void deliverNotificationFromListener(String text) {
        RidingForegroundService service = getActiveInstance();
        if (service == null || text == null || text.trim().length() == 0) return;
        if (!canAnnounceNotifications()) return;
        Handler handler = service.mainHandler;
        if (handler != null) {
            handler.post(() -> service.speakNotification(text));
        }
    }

    private void startForegroundMode() {
        if (stopping) cancelPendingStopSpeech();
        createNotificationChannel();
        Notification notification = buildNotification();
        if (!foregroundPromoted && !promoteToForegroundSafely(notification)) {
            updateRidingState(false);
            stopSelf();
            return;
        }
        initTextToSpeechIfNeeded();
        if (isRiding()) {
            startVoiceWatchdog();
            scheduleListeningRestart(500L);
            return;
        }

        stopping = false;
        recognitionErrorCount = 0;
        onDeviceFallbackAttempted = false;
        // Microphone ownership is centralized here: the foreground service is
        // the only component that creates and owns SpeechRecognizer.
        if (!initSpeechRecognizer()) {
            Log.e(TAG, "No usable speech recognizer is available");
            shutdownRidingMode(true);
            stopSelf();
            return;
        }
        // Mark the service active before registering call callbacks. Some OEMs
        // synchronously deliver the current call state during registration.
        // Registering first would record that state but skip its safety actions.
        updateRidingState(true);
        registerPhoneListener();
        scheduleEngineSessionTimeout();
        startVoiceWatchdog();
        suppressListeningUntilMillis = SystemClock.elapsedRealtime() + INITIAL_LISTEN_DELAY_MS;
        scheduleListeningRestart(INITIAL_LISTEN_DELAY_MS);
    }

    private void initTextToSpeechIfNeeded() {
        if (tts != null) return;
        ttsReady = false;
        try {
            tts = new TextToSpeech(this, this);
        } catch (RuntimeException e) {
            Log.e(TAG, "Text-to-speech initialization failed", e);
            tts = null;
        }
    }

    private void markTextToSpeechUnavailable(TextToSpeech engine) {
        ttsReady = false;
        if (tts == engine) tts = null;
        if (engine == null) return;
        try {
            engine.stop();
            engine.shutdown();
        } catch (RuntimeException e) {
            Log.w(TAG, "Text-to-speech cleanup failed", e);
        }
    }

    private boolean promoteToForegroundSafely(Notification notification) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF_ID, notification);
            }
            foregroundPromoted = true;
            return true;
        } catch (SecurityException e) {
            Log.e(TAG, "Microphone foreground service permission was denied", e);
        } catch (RuntimeException e) {
            Log.e(TAG, "Foreground service could not be started", e);
        }
        foregroundPromoted = false;
        return false;
    }

    private void shutdownRidingMode(boolean destroySpeech) {
        updateRidingState(false);
        stopping = false;
        foregroundPromoted = false;
        recognitionSessionActive = false;
        speechOutputActive = false;
        stopAfterCurrentSpeech = false;
        activeUtteranceId = null;
        cancelContactLookup();
        cancelSpeechWatchdog();
        discardPendingMediaRestore();
        lastHandledCommand = "";
        lastHandledCommandAt = 0L;
        suppressListeningUntilMillis = 0L;
        clearPendingContactChoice();
        clearPendingCallRequest();
        clearPendingCallConfirmation();
        clearCallFlowMediaState();
        restoreMediaWhenStopping = false;
        outgoingCallPending = false;
        callAudioWasActive = false;
        cancelOutgoingCallWatchdog();
        cancelCallActionVerification();
        cancelEngineSessionTimeout();
        recognitionSessionStarts.clear();
        recognitionCircuitOpenUntil = 0L;
        consecutiveRecognitionFailures = 0;
        stopVoiceWatchdog();
        stopListening();
        unregisterPhoneListener();
        releaseSpeechAudioFocus();
        if (destroySpeech) destroySpeechRecognizer();
    }


    private void registerPhoneListener() {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) return;
        if (callStateMonitor == null) {
            callStateMonitor = new CallStateMonitor(this, this::onAggregateCallStateChanged);
        }
        if (!callStateMonitor.start()) {
            Log.w(TAG, "No call-state callback could be registered");
        }
    }

    private void refreshCallControls() {
        if (!isRiding() || stopping) return;
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            unregisterPhoneListener();
            return;
        }
        if (callStateMonitor == null) {
            callStateMonitor = new CallStateMonitor(this, this::onAggregateCallStateChanged);
        }
        callStateMonitor.refresh();
    }

    private void unregisterPhoneListener() {
        if (callStateMonitor != null) {
            callStateMonitor.stop();
        }
        incomingCallAnnouncementGeneration++;
        currentCallState = TelephonyManager.CALL_STATE_IDLE;
        cancelOutgoingCallWatchdog();
        cancelCallActionVerification();
    }

    private void onAggregateCallStateChanged(int previousState, int state,
                                             int subscriptionId, String incomingNumberHint) {
        currentCallState = state;
        if (!isRiding()) return;
        if (state == TelephonyManager.CALL_STATE_RINGING) {
            outgoingCallPending = false;
            cancelOutgoingCallWatchdog();
            rememberCallFlowMediaState();
            discardPendingMediaRestore();
            stopListening();
            stopSpeechOutputForActiveCall();
            pauseMusicSilently();
            MyNotificationListener.cancelPendingAnnouncements();
            announceIncomingCall(incomingNumberHint);
            return;
        }
        if (state == TelephonyManager.CALL_STATE_OFFHOOK) {
            callAudioWasActive = true;
            outgoingCallPending = false;
            cancelOutgoingCallWatchdog();
            cancelCallActionVerification();
            incomingCallAnnouncementGeneration++;
            clearPendingContactChoice();
            clearPendingCallRequest();
            clearPendingCallConfirmation();
            cancelContactLookup();
            stopListening();
            stopSpeechOutputForActiveCall();
            discardPendingMediaRestore();
            MyNotificationListener.cancelPendingAnnouncements();
            // Android gives an active voice call priority over ordinary app audio
            // capture. Do not claim or attempt connected-call voice control.
            return;
        }
        if (state == TelephonyManager.CALL_STATE_IDLE) {
            callAudioWasActive = isCallAudioActive();
            outgoingCallPending = false;
            cancelOutgoingCallWatchdog();
            cancelCallActionVerification();
            incomingCallAnnouncementGeneration++;
            boolean transitionedToIdle = previousState != TelephonyManager.CALL_STATE_IDLE;
            if (RuntimePolicy.shouldRestoreMediaAfterCall(
                    transitionedToIdle, isCallAudioActive(), callFlowMediaWasPlaying)) {
                resumeMediaAfterCompletedCall();
            }
            scheduleListeningRestart(900L);
        }
    }

    private void announceIncomingCall(String incomingNumberHint) {
        final int generation = ++incomingCallAnnouncementGeneration;
        Handler handler = mainHandler;
        if (handler == null) return;
        handler.postDelayed(() -> submitContactTask(() -> {
            String label = resolveSelectedCallerLabel(incomingNumberHint,
                    MyNotificationListener.getCurrentCallIdentity());
            Handler currentHandler = mainHandler;
            if (currentHandler == null) return;
            currentHandler.post(() -> {
                if (generation != incomingCallAnnouncementGeneration
                        || !isRiding()
                        || currentCallState != TelephonyManager.CALL_STATE_RINGING
                        || UserPreferences.isMuted(RidingForegroundService.this)) {
                    return;
                }
                if (label == null || label.length() == 0) {
                    speakSystem("Incoming call");
                } else {
                    speakSystem("Incoming call from " + label);
                }
            });
        }), 700L);
    }

    private String resolveSelectedCallerLabel(String incomingNumberHint, String callIdentityHint) {
        String normalizedIdentity = RuntimePolicy.normalizeContactName(callIdentityHint);
        for (UserPreferences.CustomContact contact : UserPreferences.getCustomContacts(this)) {
            String safeName = sanitizeContactName(contact.name);
            if (incomingNumberHint != null && phoneNumbersMatch(contact.number, incomingNumberHint)) {
                return safeName;
            }
            if (normalizedIdentity.length() > 0) {
                String normalizedName = RuntimePolicy.normalizeContactName(safeName);
                if (normalizedName.length() > 0
                        && (normalizedIdentity.equals(normalizedName)
                        || (" " + normalizedIdentity + " ").contains(" " + normalizedName + " "))) {
                    return safeName;
                }
            }
            if (callIdentityHint != null && phoneNumbersMatch(contact.number, callIdentityHint)) {
                return safeName;
            }
        }
        return "";
    }

    private void stopSpeechOutputForActiveCall() {
        activeUtteranceId = null;
        speechOutputActive = false;
        stopAfterCurrentSpeech = false;
        cancelSpeechWatchdog();
        try {
            if (tts != null) tts.stop();
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not stop speech for active call", e);
        }
        releaseSpeechAudioFocus();
    }

    private boolean initSpeechRecognizer() {
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) return false;

        boolean onDeviceAvailable = false;
        if (Build.VERSION.SDK_INT >= 31 && !onDeviceFallbackAttempted) {
            try {
                onDeviceAvailable = SpeechRecognizer.isOnDeviceRecognitionAvailable(this);
            } catch (Exception ignored) { }
        }
        boolean defaultAvailable;
        try {
            defaultAvailable = SpeechRecognizer.isRecognitionAvailable(this);
        } catch (Exception e) {
            defaultAvailable = false;
        }
        if (!onDeviceAvailable && !defaultAvailable) return false;

        destroySpeechRecognizer();
        if (Build.VERSION.SDK_INT >= 31 && onDeviceAvailable) {
            try {
                speechRecognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(this);
                usingOnDeviceRecognizer = true;
            } catch (Exception e) {
                Log.w(TAG, "On-device recognizer initialization failed; using system recognizer", e);
                speechRecognizer = null;
                usingOnDeviceRecognizer = false;
                onDeviceFallbackAttempted = true;
            }
        }
        if (speechRecognizer == null && defaultAvailable) {
            try {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this);
                usingOnDeviceRecognizer = false;
            } catch (Exception e) {
                Log.w(TAG, "System speech recognizer initialization failed", e);
                speechRecognizer = null;
            }
        }
        if (speechRecognizer == null) return false;

        try {
            speechIntent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            speechIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            speechIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US");
            speechIntent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-US");
            speechIntent.putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false);
            speechIntent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);
            speechIntent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            speechIntent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            speechIntent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L);
            speechIntent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L);
            speechIntent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
            // Vendor extras are best effort only. System and notification streams
            // must never be globally muted to suppress recognizer tones.
            speechIntent.putExtra("android.speech.extra.SUPPRESS_BEEP", true);
            speechIntent.putExtra("android.speech.extra.NO_BEEP", true);
            speechIntent.putExtra("android.speech.extra.DICTATION_MODE", true);
            recognitionSessionActive = false;
            recognitionErrorCount = 0;
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Speech recognizer configuration failed", e);
            destroySpeechRecognizer();
            return false;
        }
    }

    private void destroySpeechRecognizer() {
        cancelRecognitionTimeout();
        recognizerGeneration++;
        recognitionSessionToken++;
        recognitionSessionActive = false;
        if (speechRecognizer != null) {
            try { speechRecognizer.destroy(); } catch (Exception ignored) { }
        }
        speechRecognizer = null;
        speechIntent = null;
        usingOnDeviceRecognizer = false;
    }



    private void startVoiceWatchdog() {
        if (mainHandler == null) return;
        if (voiceWatchdogRunnable != null) mainHandler.removeCallbacks(voiceWatchdogRunnable);
        voiceWatchdogRunnable = new Runnable() {
            @Override
            public void run() {
                if (!isRiding() || mainHandler == null) return;
                if (RuntimePolicy.hasElapsedDeadline(
                        engineSessionDeadlineElapsedRealtime, SystemClock.elapsedRealtime())) {
                    stopRidingModeWithSpeech("Ride mode session ended");
                    return;
                }
                observeCallAudioFallback();
                if (!isCallInteractionActive()) isMusicPlaying();
                if (!stopping
                        && !speechOutputActive
                        && !stopAfterCurrentSpeech
                        && !recognitionSessionActive
                        && restartRunnable == null) {
                    startListening();
                }
                mainHandler.postDelayed(this, 3500L);
            }
        };
        mainHandler.postDelayed(voiceWatchdogRunnable, 3500L);
    }

    private void stopVoiceWatchdog() {
        if (mainHandler != null && voiceWatchdogRunnable != null) {
            mainHandler.removeCallbacks(voiceWatchdogRunnable);
        }
        voiceWatchdogRunnable = null;
    }

    public void restartListening() {
        scheduleListeningRestart(700L);
    }

    private void scheduleListeningRestart(long delayMs) {
        if (!isRiding() || stopping || mainHandler == null || stopAfterCurrentSpeech || speechOutputActive) return;
        if (restartRunnable != null) mainHandler.removeCallbacks(restartRunnable);
        restartRunnable = () -> {
            restartRunnable = null;
            startListening();
        };
        mainHandler.postDelayed(restartRunnable, Math.max(250L, delayMs));
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is checked immediately before recognizer start.
    private void startListening() {
        if (!isRiding() || stopping || stopAfterCurrentSpeech || speechOutputActive) return;
        if (isConnectedCallActive() || outgoingCallPending) return;
        long nowForListen = SystemClock.elapsedRealtime();
        long blockedUntil = Math.max(suppressListeningUntilMillis, recognitionCircuitOpenUntil);
        if (nowForListen < blockedUntil) {
            scheduleListeningRestart(Math.max(250L, blockedUntil - nowForListen));
            return;
        }
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            failVoiceRecognition("Microphone permission is missing");
            return;
        }
        if ((speechRecognizer == null || speechIntent == null) && !initSpeechRecognizer()) {
            failVoiceRecognition("Speech recognizer could not be initialized");
            return;
        }
        if (speechRecognizer == null || speechIntent == null || recognitionSessionActive) return;
        if (!reserveRecognitionSession(nowForListen)) {
            scheduleListeningRestart(Math.max(250L, recognitionCircuitOpenUntil - nowForListen));
            return;
        }
        try {
            int generation = recognizerGeneration;
            int sessionToken = ++recognitionSessionToken;
            speechRecognizer.setRecognitionListener(
                    new RiderRecognitionListener(this, generation, sessionToken));
            recognitionSessionActive = true;
            mediaWasPlayingBeforeListen = isMusicPlaying();
            mediaRestoreAttempted = false;
            speechRecognizer.startListening(speechIntent);
            scheduleRecognitionTimeout(generation, sessionToken);
        } catch (Exception e) {
            cancelRecognitionTimeout();
            recognitionSessionToken++;
            recognitionSessionActive = false;
            recognitionErrorCount++;
            Log.w(TAG, "startListening failed", e);
            if (recognitionErrorCount >= 3) {
                if (!initSpeechRecognizer()) {
                    failVoiceRecognition("Speech recognizer repeatedly failed to start");
                    return;
                }
                recognitionErrorCount = 0;
            }
            restoreMediaPlaybackIfRecognitionPausedIt();
            scheduleListeningRestart(1200L);
        }
    }

    private boolean reserveRecognitionSession(long now) {
        while (!recognitionSessionStarts.isEmpty()
                && now - recognitionSessionStarts.peekFirst() > RECOGNITION_RATE_WINDOW_MS) {
            recognitionSessionStarts.removeFirst();
        }
        if (recognitionSessionStarts.size() >= MAX_RECOGNITION_SESSIONS_PER_WINDOW) {
            recognitionCircuitOpenUntil = now + RECOGNITION_CIRCUIT_BREAK_MS;
            recognitionSessionStarts.clear();
            Log.w(TAG, "Speech recognizer rate limited; opening recovery circuit");
            return false;
        }
        recognitionSessionStarts.addLast(now);
        return true;
    }

    private long recognitionBackoffMillis(boolean transientNoise) {
        if (transientNoise) {
            consecutiveRecognitionFailures = 0;
            return NOISE_RESTART_DELAY_MS;
        }
        consecutiveRecognitionFailures = Math.min(6, consecutiveRecognitionFailures + 1);
        return RuntimePolicy.recognitionBackoffMillis(consecutiveRecognitionFailures);
    }

    private void resetRecognitionHealth() {
        consecutiveRecognitionFailures = 0;
        recognitionCircuitOpenUntil = 0L;
    }

    private void stopListening() {
        cancelRecognitionTimeout();
        recognitionSessionToken++;
        if (mainHandler != null && restartRunnable != null) {
            mainHandler.removeCallbacks(restartRunnable);
            restartRunnable = null;
        }
        recognitionSessionActive = false;
        if (speechRecognizer != null) {
            try {
                speechRecognizer.cancel();
            } catch (Exception ignored) { }
        }
    }

    public void onRecognizerReady(int generation, int sessionToken) {
        if (!isCurrentRecognitionSession(generation, sessionToken)) return;
        recognitionSessionActive = true;
        recognitionErrorCount = 0;
    }

    public void onRecognizerSpeechStarted(int generation, int sessionToken) {
        if (!isCurrentRecognitionSession(generation, sessionToken)) return;
        recognitionSessionActive = true;
    }

    public void onRecognizerSpeechEnded(int generation, int sessionToken) {
        if (!isCurrentRecognitionSession(generation, sessionToken)) return;
        // Keep the session active until onResults/onError. Restarting here can
        // race the recognizer while it is still producing its final result.
    }

    public void onRecognizerResults(int generation, int sessionToken,
                                    ArrayList<String> matches, float[] confidenceScores) {
        if (!completeRecognitionSession(generation, sessionToken)) return;
        recognitionErrorCount = 0;
        resetRecognitionHealth();
        String recognizedCommand = findTrustedCommand(matches, confidenceScores);
        if (recognizedCommand != null) {
            String normalizedCommand = normalizeCommand(recognizedCommand);
            boolean keepMediaPaused = shouldKeepMediaPausedForCommand(normalizedCommand);
            if (isCallFlowCommand(normalizedCommand)) rememberCallFlowMediaState();
            if (keepMediaPaused) discardPendingMediaRestore();
            handleCommand(recognizedCommand);
            if (!keepMediaPaused) restoreMediaPlaybackIfRecognitionPausedIt();
            restartListening();
            return;
        }
        // Unknown recognizer text is intentionally ignored in noisy traffic.
        restoreMediaPlaybackIfRecognitionPausedIt();
        restartListening();
    }

    private String findTrustedCommand(ArrayList<String> matches, float[] confidenceScores) {
        if (matches == null || matches.isEmpty()) return null;
        String top = matches.get(0);
        if (top == null || !looksLikeKnownCommand(top)) return null;
        String normalized = normalizeCommand(top);
        boolean confidenceAvailable = confidenceScores != null
                && confidenceScores.length > 0
                && RuntimePolicy.isValidRecognitionConfidence(confidenceScores[0]);
        float confidence = confidenceAvailable ? confidenceScores[0] : Float.NaN;
        boolean highRisk = RuntimePolicy.isHighRiskVoiceCommand(normalized)
                || (pendingCallConfirmation != null && isConfirmCommand(normalized));
        if (highRisk) {
            if (confidenceAvailable && confidence < MIN_HIGH_RISK_CONFIDENCE) {
                Log.w(TAG, "Ignoring high-risk voice command with low confidence");
                return null;
            }
            if (!confidenceAvailable
                    && !RuntimePolicy.isAllowedWithoutConfidence(
                            normalized, pendingCallConfirmation != null, isIncomingCallInteraction())) {
                Log.w(TAG, "Ignoring ambiguous high-risk voice command without confidence metadata");
                return null;
            }
        }
        return top;
    }

    private boolean shouldKeepMediaPausedForCommand(String command) {
        if (command == null || command.length() == 0) return false;
        if (isCallControlOnlyMode()) return true;
        if (isRideOffCommand(command)
                || isMusicPauseCommand(command)
                || isMusicPlayCommand(command)
                || isMuteOnCommand(command)
                || command.startsWith("call ")) {
            return true;
        }
        if (isIncomingCallInteraction() && isAnswerCallCommand(command)) {
            return true;
        }
        if (pendingCallConfirmation != null
                && (isConfirmCommand(command) || isCancelCommand(command))) return true;
        if (pendingCallRequest != null && parseSimSelection(command) != null) return true;
        return pendingContactMatches != null
                && !pendingContactMatches.isEmpty()
                && (parseSelection(command) != null || command.startsWith("call "));
    }

    public void onRecognizerError(int generation, int sessionToken, int error) {
        if (!completeRecognitionSession(generation, sessionToken)) return;
        restoreMediaPlaybackIfRecognitionPausedIt();
        if (!isRiding() || stopping || stopAfterCurrentSpeech || speechOutputActive) return;

        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
            failVoiceRecognition("Speech recognition permission was revoked");
            return;
        }
        if (usingOnDeviceRecognizer
                && (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
                || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                || error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED)) {
            onDeviceFallbackAttempted = true;
            if (!initSpeechRecognizer()) {
                failVoiceRecognition("On-device and system recognizers are unavailable");
                return;
            }
            scheduleListeningRestart(900L);
            return;
        }

        recognitionErrorCount++;
        if (error == SpeechRecognizer.ERROR_TOO_MANY_REQUESTS) {
            recognitionCircuitOpenUntil = SystemClock.elapsedRealtime() + 30000L;
            scheduleListeningRestart(30000L);
            return;
        }
        if (error == SpeechRecognizer.ERROR_NETWORK
                || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                || error == SpeechRecognizer.ERROR_SERVER) {
            recognitionCircuitOpenUntil = SystemClock.elapsedRealtime()
                    + RuntimePolicy.recognitionBackoffMillis(Math.min(6, recognitionErrorCount));
        }
        if (error == SpeechRecognizer.ERROR_CLIENT
                || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                || recognitionErrorCount >= 5) {
            if (!initSpeechRecognizer()) {
                failVoiceRecognition("Speech recognizer recovery failed");
                return;
            }
            recognitionErrorCount = 0;
        }
        boolean transientNoise = error == SpeechRecognizer.ERROR_NO_MATCH
                || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT;
        scheduleListeningRestart(recognitionBackoffMillis(transientNoise));
    }

    private boolean isCurrentRecognitionSession(int generation, int sessionToken) {
        return generation == recognizerGeneration
                && sessionToken == recognitionSessionToken;
    }

    private boolean completeRecognitionSession(int generation, int sessionToken) {
        if (!isCurrentRecognitionSession(generation, sessionToken)) return false;
        cancelRecognitionTimeout();
        recognitionSessionToken++;
        recognitionSessionActive = false;
        return true;
    }

    private void scheduleRecognitionTimeout(int generation, int sessionToken) {
        cancelRecognitionTimeout();
        Handler handler = mainHandler;
        if (handler == null) return;
        recognitionTimeoutRunnable = () -> {
            recognitionTimeoutRunnable = null;
            if (!isCurrentRecognitionSession(generation, sessionToken)
                    || !recognitionSessionActive
                    || !isRiding()
                    || stopping
                    || speechOutputActive) {
                return;
            }
            Log.w(TAG, "Speech recognition session timed out; recreating recognizer");
            recognitionSessionToken++;
            recognitionSessionActive = false;
            restoreMediaPlaybackIfRecognitionPausedIt();
            if (!initSpeechRecognizer()) {
                failVoiceRecognition("Speech recognizer timeout recovery failed");
                return;
            }
            scheduleListeningRestart(900L);
        };
        handler.postDelayed(recognitionTimeoutRunnable, RECOGNITION_SESSION_TIMEOUT_MS);
    }

    private void cancelRecognitionTimeout() {
        Handler handler = mainHandler;
        if (handler != null && recognitionTimeoutRunnable != null) {
            handler.removeCallbacks(recognitionTimeoutRunnable);
        }
        recognitionTimeoutRunnable = null;
    }

    private void failVoiceRecognition(String reason) {
        Log.e(TAG, reason);
        rememberMediaForShutdown();
        restoreMediaBeforeShutdown();
        shutdownRidingMode(true);
        stopSelf();
    }

    private boolean looksLikeKnownCommand(String rawCommand) {
        String command = normalizeCommand(rawCommand);
        if (command.length() == 0) return false;
        if (command.startsWith("call ")) return true;
        return isRideOffCommand(command)
                || isCancelCommand(command)
                || (isDeclineCallCommand(command) && isIncomingCallInteraction())
                || isMusicPlayCommand(command)
                || isMusicPauseCommand(command)
                || isMusicNextCommand(command)
                || isMusicPreviousCommand(command)
                || isVolumeMaxCommand(command)
                || isVolumeUpCommand(command)
                || isVolumeDownCommand(command)
                || isMuteOnCommand(command)
                || isMuteOffCommand(command)
                || isNotificationOffCommand(command)
                || isNotificationOnCommand(command)
                || (pendingContactMatches != null && parseSelection(command) != null)
                || (pendingCallConfirmation != null
                    && (isConfirmCommand(command) || isCancelCommand(command)))
                || (pendingCallRequest != null && parseSimSelection(command) != null)
                || (isIncomingCallInteraction() && isAnswerCallCommand(command));
    }

    private boolean isCallAudioActive() {
        if (audioManager == null) return false;
        try {
            int mode = audioManager.getMode();
            return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not determine call audio mode", e);
            return false;
        }
    }

    private void observeCallAudioFallback() {
        boolean active = isCallAudioActive();
        if (active) {
            if (!callAudioWasActive) {
                callAudioWasActive = true;
                rememberCallFlowMediaState();
                outgoingCallPending = false;
                cancelOutgoingCallWatchdog();
                stopListening();
                stopSpeechOutputForActiveCall();
                MyNotificationListener.cancelPendingAnnouncements();
            }
            return;
        }
        if (!callAudioWasActive) return;
        callAudioWasActive = false;
        if (currentCallState == TelephonyManager.CALL_STATE_IDLE) {
            resumeMediaAfterCompletedCall();
            scheduleListeningRestart(1200L);
        }
    }

    private boolean isIncomingCallInteraction() {
        return RuntimePolicy.isIncomingCallInteractionState(
                currentCallState == TelephonyManager.CALL_STATE_OFFHOOK,
                isCallAudioActive(),
                callAudioWasActive,
                MyNotificationListener.hasOngoingCallNotification(),
                currentCallState == TelephonyManager.CALL_STATE_RINGING,
                MyNotificationListener.hasIncomingCallNotification());
    }

    private boolean isCallControlOnlyMode() {
        return !isIncomingCallInteraction()
                && (isConnectedCallActive() || outgoingCallPending);
    }

    private boolean isConnectedCallActive() {
        return currentCallState == TelephonyManager.CALL_STATE_OFFHOOK
                || callAudioWasActive
                || isCallAudioActive()
                || MyNotificationListener.hasOngoingCallNotification();
    }

    private boolean isSpeechUnsafeDuringCall() {
        return outgoingCallPending || isConnectedCallActive();
    }

    private boolean isCallInteractionActive() {
        return currentCallState != TelephonyManager.CALL_STATE_IDLE
                || outgoingCallPending
                || pendingCallConfirmation != null
                || pendingCallRequest != null
                || pendingContactMatches != null
                || contactLookupInProgress
                || isCallAudioActive()
                || MyNotificationListener.hasActiveCallNotification();
    }

    private boolean isMusicPlaying() {
        boolean playing = false;
        try {
            MediaController controller = MyNotificationListener.getActiveController();
            if (controller != null && controller.getPlaybackState() != null) {
                int state = controller.getPlaybackState().getState();
                playing = state == android.media.session.PlaybackState.STATE_PLAYING
                        || state == android.media.session.PlaybackState.STATE_BUFFERING
                        || state == android.media.session.PlaybackState.STATE_FAST_FORWARDING
                        || state == android.media.session.PlaybackState.STATE_REWINDING;
            }
        } catch (Exception ignored) { }
        if (!playing) {
            try {
                playing = audioManager != null && audioManager.isMusicActive();
            } catch (Exception ignored) { }
        }
        if (playing) lastKnownMediaPlayingAt = SystemClock.elapsedRealtime();
        return playing;
    }

    private boolean wasMediaPlayingRecently() {
        long last = lastKnownMediaPlayingAt;
        return last > 0L
                && SystemClock.elapsedRealtime() - last <= RECENT_MEDIA_PLAYBACK_WINDOW_MS;
    }

    private void restoreMediaPlaybackIfRecognitionPausedIt() {
        if (!mediaWasPlayingBeforeListen || mediaRestoreAttempted || mainHandler == null) return;
        mediaRestoreAttempted = true;
        mediaWasPlayingBeforeListen = false;
        scheduleMediaRestore(350L);
    }

    private void scheduleMediaRestore(long delayMs) {
        if (mainHandler == null) return;
        if (mediaRestoreRunnable != null) mainHandler.removeCallbacks(mediaRestoreRunnable);
        mediaRestoreRetries = 0;
        mediaRestoreRunnable = this::performPendingMediaRestore;
        mainHandler.postDelayed(mediaRestoreRunnable, Math.max(0L, delayMs));
    }

    private void performPendingMediaRestore() {
        if (mainHandler == null || mediaRestoreRunnable == null) return;
        if (speechOutputActive) {
            mainHandler.postDelayed(mediaRestoreRunnable, 250L);
            return;
        }
        if (!isRiding() || stopping || UserPreferences.isMuted(this)) {
            mediaRestoreRunnable = null;
            return;
        }
        if (currentCallState != TelephonyManager.CALL_STATE_IDLE
                || isCallAudioActive()
                || outgoingCallPending) {
            if (++mediaRestoreRetries <= 20) {
                mainHandler.postDelayed(mediaRestoreRunnable, 500L);
            } else {
                mediaRestoreRunnable = null;
                Log.w(TAG, "Media restore timed out while call audio remained active");
            }
            return;
        }
        mediaRestoreRunnable = null;
        if (pendingCallRequest != null
                || pendingCallConfirmation != null
                || pendingContactMatches != null
                || contactLookupInProgress) {
            return;
        }
        resumeMediaPlaybackIfStopped();
        clearCallFlowMediaState();
    }

    private void resumeMediaPlaybackIfStopped() {
        if (isMusicPlaying()) return;
        try {
            MediaController controller = MyNotificationListener.getActiveController();
            if (controller != null && controller.getTransportControls() != null) {
                controller.getTransportControls().play();
                return;
            }
        } catch (Exception e) {
            Log.w(TAG, "Media-session playback restore failed; using media-key fallback", e);
        }
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY);
    }

    private void rememberMediaForShutdown() {
        if (mediaWasPlayingBeforeListen || callFlowMediaWasPlaying || mediaRestoreRunnable != null) {
            restoreMediaWhenStopping = true;
        }
    }

    private void restoreMediaBeforeShutdown() {
        boolean shouldRestore = restoreMediaWhenStopping;
        restoreMediaWhenStopping = false;
        if (!shouldRestore || UserPreferences.isMuted(this)) return;
        if (currentCallState != TelephonyManager.CALL_STATE_IDLE || isCallAudioActive()) return;
        resumeMediaPlaybackIfStopped();
    }

    private boolean isCallFlowCommand(String command) {
        if (command == null || command.length() == 0) return false;
        if (command.startsWith("call ")) return true;
        if (contactLookupInProgress && isCancelCommand(command)) return true;
        if (pendingCallConfirmation != null) {
            return isCancelCommand(command) || isConfirmCommand(command);
        }
        if (pendingCallRequest != null) {
            return isCancelCommand(command) || parseSimSelection(command) != null;
        }
        if (pendingContactMatches != null && !pendingContactMatches.isEmpty()) {
            return isCancelCommand(command)
                    || parseSelection(command) != null
                    || command.equals("find more")
                    || command.equals("more")
                    || command.equals("show more")
                    || command.equals("next results");
        }
        return false;
    }

    private void rememberCallFlowMediaState() {
        if (mediaWasPlayingBeforeListen || isMusicPlaying() || wasMediaPlayingRecently()) {
            callFlowMediaWasPlaying = true;
        }
    }

    private void resumeMediaAfterCancelledCallFlow() {
        if (!callFlowMediaWasPlaying) return;
        callFlowMediaWasPlaying = false;
        mediaWasPlayingBeforeListen = true;
        mediaRestoreAttempted = false;
        restoreMediaPlaybackIfRecognitionPausedIt();
    }

    private void resumeMediaAfterCompletedCall() {
        if (!callFlowMediaWasPlaying) return;
        mediaWasPlayingBeforeListen = true;
        mediaRestoreAttempted = false;
        scheduleMediaRestore(1200L);
    }

    private void clearCallFlowMediaState() {
        callFlowMediaWasPlaying = false;
    }

    private void discardPendingMediaRestore() {
        if (mainHandler != null && mediaRestoreRunnable != null) {
            mainHandler.removeCallbacks(mediaRestoreRunnable);
        }
        mediaRestoreRunnable = null;
        mediaWasPlayingBeforeListen = false;
        mediaRestoreAttempted = true;
    }


    public void handleCommand(String rawCommand) {
        if (rawCommand == null) return;
        String command = normalizeCommand(rawCommand);
        if (command.length() == 0 || isSelfEchoCommand(command)) return;
        if (isDebouncedCommand(command)) return;
        rememberHandledCommand(command);

        if (isCallControlOnlyMode()) return;

        if (handlePendingCallConfirmation(command)) return;
        if (handlePendingSimSelection(command)) return;
        if (handlePendingContactCommand(command)) return;

        if (isMuteOnCommand(command)) {
            enableMuteMode();
            return;
        }
        if (isMuteOffCommand(command)) {
            disableMuteMode();
            return;
        }

        if (isNotificationOffCommand(command)) {
            UserPreferences.setNotificationsEnabled(this, false);
            speakSystem("Notification turned off");
            return;
        }
        if (isNotificationOnCommand(command)) {
            UserPreferences.setNotificationsEnabled(this, true);
            speakSystem("Notification turned on");
            return;
        }

        if (isCancelCommand(command)) {
            clearPendingContactChoice();
            clearPendingCallRequest();
            clearPendingCallConfirmation();
            cancelContactLookup();
            speakSystem("Cancelled");
            resumeMediaAfterCancelledCallFlow();
            return;
        }

        if (isRideOffCommand(command)) {
            stopRidingModeWithSpeech("Ride mode off");
            return;
        }

        if (isIncomingCallInteraction()) {
            if (isAnswerCallCommand(command)) {
                answerCall();
            } else if (isDeclineCallCommand(command)) {
                declineIncomingCall();
            }
            return;
        }

        if (command.startsWith("call ")) {
            callContact(command.substring(5).trim());
        } else if (isMusicPlayCommand(command)) {
            controlMusic(KeyEvent.KEYCODE_MEDIA_PLAY);
        } else if (isMusicPauseCommand(command)) {
            controlMusic(KeyEvent.KEYCODE_MEDIA_PAUSE);
        } else if (isMusicNextCommand(command)) {
            controlMusic(KeyEvent.KEYCODE_MEDIA_NEXT);
        } else if (isMusicPreviousCommand(command)) {
            controlMusic(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
        } else if (isVolumeMaxCommand(command)) {
            setMusicVolumeToMax();
        } else if (isVolumeUpCommand(command)) {
            adjustMusicVolume(true);
        } else if (isVolumeDownCommand(command)) {
            adjustMusicVolume(false);
        }
    }

    private boolean isSelfEchoCommand(String command) {
        // Suppress the spoken mute confirmation if the recognizer hears it.
        // Media and volume commands are silent.
        return command.equals("mute off") && lastHandledCommand.equals("mute off");
    }

    private boolean isDebouncedCommand(String command) {
        long now = SystemClock.elapsedRealtime();
        long windowMs = isMediaOrVolumeCommand(command) ? 2500L : 1200L;
        return command.equals(lastHandledCommand) && now - lastHandledCommandAt < windowMs;
    }

    private void rememberHandledCommand(String command) {
        lastHandledCommand = command;
        lastHandledCommandAt = SystemClock.elapsedRealtime();
    }

    private boolean isMediaOrVolumeCommand(String command) {
        return isMusicPlayCommand(command)
                || isMusicPauseCommand(command)
                || isMusicNextCommand(command)
                || isMusicPreviousCommand(command)
                || isVolumeMaxCommand(command)
                || isVolumeUpCommand(command)
                || isVolumeDownCommand(command);
    }

    private String normalizeCommand(String raw) {
        return RuntimePolicy.normalizeVoiceCommand(raw);
    }

    private boolean isRideOffCommand(String command) {
        return command.equals("ride off")
                || command.contains(" ride off")
                || command.contains("ride off ")
                || command.equals("motor off")
                || command.equals("engine off")
                || command.equals("stop riding")
                || command.equals("stop riding mode")
                || command.equals("turn off riding mode")
                || command.equals("turn off ride mode")
                || command.equals("turn off engine")
                || command.equals("shutdown riding mode")
                || command.equals("shut down riding mode")
                || command.equals("shut off ride mode")
                || command.equals("bike off");
    }

    private boolean isCancelCommand(String command) {
        return command.equals("cancel")
                || command.equals("cancel call")
                || command.equals("never mind")
                || command.equals("nevermind");
    }

    private boolean isConfirmCommand(String command) {
        return command.equals("confirm")
                || command.equals("confirm call")
                || command.equals("yes call")
                || command.equals("call now");
    }

    private boolean isAnswerCallCommand(String command) {
        return command.equals("answer")
                || command.equals("accept")
                || command.equals("answer call")
                || command.equals("accept call");
    }

    private boolean isDeclineCallCommand(String command) {
        return command.equals("decline call")
                || command.equals("reject call");
    }

    private boolean isMusicPlayCommand(String command) {
        return command.equals("play music")
                || command.equals("play song")
                || command.equals("play track")
                || command.equals("resume music")
                || command.equals("resume song")
                || command.equals("start music")
                || command.equals("start song");
    }

    private boolean isMusicPauseCommand(String command) {
        return command.equals("pause")
                || command.equals("pause music")
                || command.equals("pause song")
                || command.equals("stop music")
                || command.equals("stop song");
    }

    private boolean isMusicNextCommand(String command) {
        return command.equals("next")
                || command.equals("next song")
                || command.equals("next track")
                || command.equals("next music");
    }

    private boolean isMusicPreviousCommand(String command) {
        return command.equals("previous")
                || command.equals("previous song")
                || command.equals("previous track")
                || command.equals("previous music")
                || command.equals("pre song")
                || command.equals("pre music")
                || command.equals("pre track")
                || command.equals("prev song")
                || command.equals("prev music")
                || command.equals("prev track");
    }

    private boolean isVolumeUpCommand(String command) {
        return command.equals("volume up")
                || command.equals("increase volume")
                || command.equals("sound up")
                || command.equals("turn volume up")
                || command.equals("raise volume")
                || command.equals("louder");
    }

    private boolean isVolumeDownCommand(String command) {
        return command.equals("volume down")
                || command.equals("decrease volume")
                || command.equals("sound down")
                || command.equals("turn volume down")
                || command.equals("lower volume")
                || command.equals("quieter");
    }

    private boolean isVolumeMaxCommand(String command) {
        return command.equals("volume max")
                || command.equals("max volume")
                || command.equals("maximum volume")
                || command.equals("increase to max volume")
                || command.equals("full volume");
    }

    private boolean isMuteOnCommand(String command) {
        return command.equals("mute on");
    }

    private boolean isMuteOffCommand(String command) {
        return command.equals("mute off");
    }

    private boolean isNotificationOffCommand(String command) {
        return command.equals("notif off") || command.equals("notification off");
    }

    private boolean isNotificationOnCommand(String command) {
        return command.equals("notif on") || command.equals("notification on");
    }

    private boolean handlePendingContactCommand(String command) {
        if (pendingContactMatches == null || pendingContactMatches.isEmpty()) return false;

        if (isCancelCommand(command)) {
            clearPendingContactChoice();
            speakSystem("Cancelled");
            resumeMediaAfterCancelledCallFlow();
            return true;
        }

        if (command.equals("find more") || command.equals("more") || command.equals("show more") || command.equals("next results")) {
            int nextStart = (pendingContactPage + 1) * CONTACT_PAGE_SIZE;
            if (nextStart >= pendingContactMatches.size()) {
                speakSystem("No more matches. Say first one, second one, or cancel.");
            } else {
                pendingContactPage++;
                announcePendingContactChoices();
            }
            return true;
        }

        Integer selected = parseSelection(command);
        if (selected != null) {
            int index = pendingContactPage * CONTACT_PAGE_SIZE + selected;
            if (index >= 0 && index < pendingContactMatches.size()) {
                ContactMatch match = pendingContactMatches.get(index);
                clearPendingContactChoice();
                requestCallConfirmation(match.number, match.name);
            } else {
                speakSystem("That option is not available. Say find more or cancel.");
            }
            return true;
        }

        if (command.startsWith("call ")) {
            clearPendingContactChoice();
            callContact(command.substring(5).trim());
            return true;
        }
        return false;
    }

    private boolean handlePendingSimSelection(String command) {
        if (pendingCallRequest == null) return false;
        if (RuntimePolicy.isExpired(
                pendingCallRequest.createdAt,
                SystemClock.elapsedRealtime(),
                SIM_SELECTION_TIMEOUT_MS)) {
            clearPendingCallRequest();
            speakSystem("SIM selection expired");
            resumeMediaAfterCancelledCallFlow();
            return true;
        }

        if (isCancelCommand(command)) {
            clearPendingCallRequest();
            speakSystem("Cancelled");
            resumeMediaAfterCancelledCallFlow();
            return true;
        }

        Integer simIndex = parseSimSelection(command);
        if (simIndex == null) return false;
        if (!RuntimePolicy.isSelectionAvailable(
                simIndex, pendingCallRequest.phoneAccounts.size())) {
            speakSystem("That sim is not available. Say sim one, sim two, or cancel.");
            return true;
        }

        PendingCallRequest request = pendingCallRequest;
        clearPendingCallRequest();
        placeCall(request.number, request.phoneAccounts.get(simIndex));
        return true;
    }

    private Integer parseSelection(String command) {
        if (command.equals("first") || command.equals("first one") || command.equals("one") || command.equals("number one") || command.equals("option one") || command.equals("call first") || command.equals("call one")) return 0;
        if (command.equals("second") || command.equals("second one") || command.equals("two") || command.equals("number two") || command.equals("option two") || command.equals("call second") || command.equals("call two")) return 1;
        return null;
    }

    private Integer parseSimSelection(String command) {
        if (command.equals("sim 1") || command.equals("sim one") || command.equals("simcard one") || command.equals("first sim") || command.equals("first simcard") || command.equals("first")) return 0;
        if (command.equals("sim 2") || command.equals("sim two") || command.equals("simcard two") || command.equals("second sim") || command.equals("second simcard") || command.equals("second")) return 1;
        return null;
    }

    private void callContact(String nameOrNumber) {
        rememberCallFlowMediaState();
        if (nameOrNumber == null || nameOrNumber.trim().length() == 0) {
            speakSystem("Invalid contact");
            resumeMediaAfterCancelledCallFlow();
            return;
        }
        String query = nameOrNumber.trim();
        cancelContactLookup();
        if (!hasPermission(Manifest.permission.CALL_PHONE)) {
            speakSystem("Open Ride mode Contacts and enable call controls");
            resumeMediaAfterCancelledCallFlow();
            return;
        }
        if (query.matches("[+0-9 ()-]+")) {
            String normalizedNumber = normalizePhoneNumber(query);
            if (!RuntimePolicy.isDialablePhoneNumber(normalizedNumber)) {
                speakSystem("Invalid phone number");
                resumeMediaAfterCancelledCallFlow();
                return;
            }
            requestCallConfirmation(normalizedNumber, null);
            return;
        }
        contactLookupInProgress = true;
        final int lookupGeneration = ++contactLookupGeneration;
        boolean submitted = submitContactTask(() -> {
            List<ContactMatch> matches = findContactMatches(query);
            if (mainHandler == null) return;
            mainHandler.post(() -> {
                if (lookupGeneration != contactLookupGeneration) return;
                contactLookupInProgress = false;
                if (!isRiding() || stopping) return;
                if (matches.isEmpty()) {
                    speakSystem("Contact not found");
                    resumeMediaAfterCancelledCallFlow();
                    return;
                }
                if (isConfidentSingleMatch(query, matches)) {
                    ContactMatch match = matches.get(0);
                    requestCallConfirmation(match.number, match.name);
                    return;
                }
                pendingContactMatches = matches;
                pendingContactPage = 0;
                announcePendingContactChoices();
            });
        });
        if (!submitted) {
            if (lookupGeneration == contactLookupGeneration) contactLookupInProgress = false;
            speakSystem("Contact search failed");
            resumeMediaAfterCancelledCallFlow();
        }
    }

    private void cancelContactLookup() {
        contactLookupGeneration++;
        contactLookupInProgress = false;
    }

    private boolean submitContactTask(Runnable task) {
        ExecutorService executor = contactExecutor;
        if (task == null || executor == null || executor.isShutdown()) return false;
        try {
            executor.execute(task);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Contact task rejected", e);
            return false;
        }
    }


    private boolean isConfidentSingleMatch(String query, List<ContactMatch> matches) {
        ContactMatch top = matches.get(0);
        String normalizedQuery = RuntimePolicy.normalizeContactName(query);
        int exactCount = 0;
        for (ContactMatch match : matches) {
            if (match.normalizedName.equals(normalizedQuery)) exactCount++;
        }
        if (top.customPriority && top.normalizedName.equals(normalizedQuery)) return true;
        if (top.normalizedName.equals(normalizedQuery) && exactCount == 1) return true;
        if (matches.size() == 1 && RuntimePolicy.isSafeSingleContactMatch(top.score)) return true;
        if (matches.size() > 1) {
            ContactMatch second = matches.get(1);
            return top.score >= 960 && top.score - second.score >= 160;
        }
        return false;
    }

    private void announcePendingContactChoices() {
        if (pendingContactMatches == null || pendingContactMatches.isEmpty()) return;
        int start = pendingContactPage * CONTACT_PAGE_SIZE;
        int end = Math.min(start + CONTACT_PAGE_SIZE, pendingContactMatches.size());
        if (start >= end) {
            speakSystem("No more matches. Say cancel.");
            return;
        }
        StringBuilder builder = new StringBuilder();
        builder.append("I found ");
        for (int i = start; i < end; i++) {
            if (i > start) builder.append(i == end - 1 ? " and " : ", ");
            builder.append(pendingContactMatches.get(i).name);
        }
        builder.append(". Say ");
        builder.append(end - start == 1 ? "first one" : "first one or second one");
        if (end < pendingContactMatches.size()) builder.append(", find more");
        builder.append(", or cancel.");
        speakSystem(builder.toString());
    }

    private void clearPendingContactChoice() {
        pendingContactMatches = null;
        pendingContactPage = 0;
    }

    private void requestCallConfirmation(String number, String displayName) {
        String normalizedNumber = normalizePhoneNumber(number);
        if (!RuntimePolicy.isDialablePhoneNumber(normalizedNumber)) {
            speakSystem("Invalid phone number");
            resumeMediaAfterCancelledCallFlow();
            return;
        }
        if (isEmergencyNumber(normalizedNumber)) {
            speakSystem("Emergency numbers must be dialed manually");
            resumeMediaAfterCancelledCallFlow();
            return;
        }
        clearPendingCallConfirmation();
        pendingCallConfirmation = new PendingCallConfirmation(
                displayName, normalizedNumber, SystemClock.elapsedRealtime());
        scheduleCallConfirmationTimeout();
        String target = displayName == null || displayName.trim().length() == 0
                ? "this number"
                : sanitizeContactName(displayName);
        speakSystem("Call " + target + "? Say confirm call or cancel.");
    }

    private boolean handlePendingCallConfirmation(String command) {
        if (pendingCallConfirmation == null) return false;
        if (RuntimePolicy.isExpired(
                pendingCallConfirmation.createdAt,
                SystemClock.elapsedRealtime(),
                CALL_CONFIRMATION_TIMEOUT_MS)) {
            clearPendingCallConfirmation();
            speakSystem("Call confirmation expired");
            resumeMediaAfterCancelledCallFlow();
            return true;
        }
        if (isCancelCommand(command)) {
            clearPendingCallConfirmation();
            speakSystem("Cancelled");
            resumeMediaAfterCancelledCallFlow();
            return true;
        }
        if (!isConfirmCommand(command)) return false;
        PendingCallConfirmation confirmation = pendingCallConfirmation;
        clearPendingCallConfirmation();
        routeConfirmedCall(confirmation.number, confirmation.displayName);
        return true;
    }

    private void routeConfirmedCall(String number, String displayName) {
        List<PhoneAccountHandle> phoneAccounts = getCallCapablePhoneAccounts();
        if (phoneAccounts.size() > 1) {
            clearPendingCallRequest();
            pendingCallRequest = new PendingCallRequest(
                    displayName, number, phoneAccounts, SystemClock.elapsedRealtime());
            scheduleSimSelectionTimeout();
            String target = displayName == null || displayName.trim().length() == 0 ? "this number" : displayName;
            speakSystem("Choose sim one or sim two to call " + target + ".");
            return;
        }
        placeCall(number, phoneAccounts.isEmpty() ? null : phoneAccounts.get(0));
    }

    private void clearPendingCallRequest() {
        Handler handler = mainHandler;
        if (handler != null && simSelectionTimeoutRunnable != null) {
            handler.removeCallbacks(simSelectionTimeoutRunnable);
        }
        simSelectionTimeoutRunnable = null;
        pendingCallRequest = null;
    }

    private void clearPendingCallConfirmation() {
        Handler handler = mainHandler;
        if (handler != null && callConfirmationTimeoutRunnable != null) {
            handler.removeCallbacks(callConfirmationTimeoutRunnable);
        }
        callConfirmationTimeoutRunnable = null;
        pendingCallConfirmation = null;
    }

    private void scheduleCallConfirmationTimeout() {
        Handler handler = mainHandler;
        if (handler == null) return;
        if (callConfirmationTimeoutRunnable != null) {
            handler.removeCallbacks(callConfirmationTimeoutRunnable);
        }
        callConfirmationTimeoutRunnable = () -> {
            callConfirmationTimeoutRunnable = null;
            if (pendingCallConfirmation == null) return;
            pendingCallConfirmation = null;
            if (isRiding() && !stopping) speakSystem("Call cancelled");
            resumeMediaAfterCancelledCallFlow();
        };
        handler.postDelayed(callConfirmationTimeoutRunnable, CALL_CONFIRMATION_TIMEOUT_MS);
    }

    private void scheduleSimSelectionTimeout() {
        Handler handler = mainHandler;
        if (handler == null) return;
        if (simSelectionTimeoutRunnable != null) {
            handler.removeCallbacks(simSelectionTimeoutRunnable);
        }
        simSelectionTimeoutRunnable = () -> {
            simSelectionTimeoutRunnable = null;
            if (pendingCallRequest == null) return;
            pendingCallRequest = null;
            if (isRiding() && !stopping) speakSystem("SIM selection cancelled");
            resumeMediaAfterCancelledCallFlow();
        };
        handler.postDelayed(simSelectionTimeoutRunnable, SIM_SELECTION_TIMEOUT_MS);
    }

    @SuppressWarnings("deprecation")
    private boolean isEmergencyNumber(String normalizedNumber) {
        if (normalizedNumber == null || normalizedNumber.length() == 0) return true;
        Boolean systemEmergencyResult = null;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                if (telephonyManager == null) {
                    Log.w(TAG, "Emergency-number service unavailable; blocking voice dial");
                } else {
                    systemEmergencyResult = telephonyManager.isEmergencyNumber(normalizedNumber);
                }
            } else {
                systemEmergencyResult = PhoneNumberUtils.isEmergencyNumber(normalizedNumber);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Emergency-number lookup failed; blocking voice dial", e);
        }
        return RuntimePolicy.shouldBlockVoiceDial(systemEmergencyResult, normalizedNumber);
    }

    private List<ContactMatch> findContactMatches(String query) {
        List<ContactMatch> matches = new ArrayList<>();
        String normalizedQuery = RuntimePolicy.normalizeContactName(query);
        if (normalizedQuery.length() == 0) return matches;

        for (UserPreferences.CustomContact contact : UserPreferences.getCustomContacts(this)) {
            String name = sanitizeContactName(contact.name);
            String number = normalizePhoneNumber(contact.number);
            if (name.length() == 0 || !RuntimePolicy.isDialablePhoneNumber(number)) continue;
            int baseScore = RuntimePolicy.contactNameScore(name, normalizedQuery);
            if (baseScore > 0) {
                matches.add(new ContactMatch(name, number, baseScore + 150, true));
            }
        }


        Collections.sort(matches, new Comparator<ContactMatch>() {
            @Override
            public int compare(ContactMatch left, ContactMatch right) {
                if (right.score != left.score) return right.score - left.score;
                if (left.customPriority != right.customPriority) return right.customPriority ? 1 : -1;
                return left.name.length() - right.name.length();
            }
        });
        return dedupeContacts(matches);
    }

    private List<ContactMatch> dedupeContacts(List<ContactMatch> input) {
        List<ContactMatch> output = new ArrayList<>();
        for (ContactMatch match : input) {
            boolean exists = false;
            String normalizedNumber = normalizePhoneNumber(match.number);
            if (!RuntimePolicy.isDialablePhoneNumber(normalizedNumber)) continue;
            for (ContactMatch seen : output) {
                if (normalizePhoneNumber(seen.number).equals(normalizedNumber)) {
                    exists = true;
                    break;
                }
            }
            if (!exists) output.add(match);
            if (output.size() >= 12) break;
        }
        return output;
    }

    private String sanitizeContactName(String value) {
        if (value == null) return "";
        String sanitized = value
                .replaceAll("[\\p{Cc}\\p{Cf}]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (sanitized.length() <= 80) return sanitized;
        int end = 80;
        if (Character.isHighSurrogate(sanitized.charAt(end - 1))) end--;
        return sanitized.substring(0, Math.max(0, end)).trim();
    }

    @SuppressLint("MissingPermission")
    private void placeCall(String number, PhoneAccountHandle phoneAccountHandle) {
        String normalizedNumber = normalizePhoneNumber(number);
        if (!RuntimePolicy.isDialablePhoneNumber(normalizedNumber) || isEmergencyNumber(normalizedNumber)) {
            speakSystem("This number cannot be called by voice");
            resumeMediaAfterCancelledCallFlow();
            return;
        }
        if (!hasPermission(Manifest.permission.CALL_PHONE)) {
            speakSystem("Open Ride mode Contacts and enable call controls");
            resumeMediaAfterCancelledCallFlow();
            return;
        }
        try {
            TelecomManager telecomManager = (TelecomManager) getSystemService(TELECOM_SERVICE);
            if (telecomManager == null) {
                speakSystem("Call service unavailable");
                resumeMediaAfterCancelledCallFlow();
                return;
            }
            Bundle extras = new Bundle();
            if (phoneAccountHandle != null) {
                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, phoneAccountHandle);
            }
            // Publish the pending state before Telecom can synchronously emit
            // OFFHOOK. Do not play TTS after dialing because it can leak into
            // the call audio path.
            outgoingCallPending = true;
            scheduleOutgoingCallWatchdog();
            suppressListeningUntilMillis = Math.max(
                    suppressListeningUntilMillis,
                    SystemClock.elapsedRealtime() + 900L);
            discardPendingMediaRestore();
            telecomManager.placeCall(Uri.fromParts("tel", normalizedNumber, null), extras);
        } catch (SecurityException e) {
            Log.w(TAG, "Call permission was revoked", e);
            outgoingCallPending = false;
            cancelOutgoingCallWatchdog();
            speakSystem("Open Ride mode Contacts and enable call controls");
            resumeMediaAfterCancelledCallFlow();
        } catch (Exception e) {
            Log.w(TAG, "Call failed", e);
            outgoingCallPending = false;
            cancelOutgoingCallWatchdog();
            speakSystem("Call failed");
            resumeMediaAfterCancelledCallFlow();
        }
    }

    private void scheduleOutgoingCallWatchdog() {
        cancelOutgoingCallWatchdog();
        Handler handler = mainHandler;
        if (handler == null) return;
        outgoingCallWatchdogRunnable = () -> {
            outgoingCallWatchdogRunnable = null;
            if (!outgoingCallPending || currentCallState != TelephonyManager.CALL_STATE_IDLE) return;
            if (isCallAudioActive()) {
                outgoingCallPending = false;
                callAudioWasActive = true;
                stopListening();
                stopSpeechOutputForActiveCall();
                return;
            }
            outgoingCallPending = false;
            speakSystem("Call did not start");
            resumeMediaAfterCancelledCallFlow();
            scheduleListeningRestart(900L);
        };
        handler.postDelayed(outgoingCallWatchdogRunnable, OUTGOING_CALL_START_TIMEOUT_MS);
    }

    private void cancelOutgoingCallWatchdog() {
        Handler handler = mainHandler;
        if (handler != null && outgoingCallWatchdogRunnable != null) {
            handler.removeCallbacks(outgoingCallWatchdogRunnable);
        }
        outgoingCallWatchdogRunnable = null;
    }


    @SuppressLint("MissingPermission")
    private List<PhoneAccountHandle> getCallCapablePhoneAccounts() {
        List<PhoneAccountHandle> simAccounts = new ArrayList<>();
        try {
            TelecomManager telecomManager = (TelecomManager) getSystemService(TELECOM_SERVICE);
            if (telecomManager == null) return simAccounts;
            List<PhoneAccountHandle> accounts = telecomManager.getCallCapablePhoneAccounts();
            if (accounts == null) return simAccounts;
            for (PhoneAccountHandle handle : accounts) {
                if (handle == null) continue;
                try {
                    PhoneAccount account = telecomManager.getPhoneAccount(handle);
                    if (account != null && account.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION)) {
                        simAccounts.add(handle);
                    }
                } catch (SecurityException e) {
                    Log.w(TAG, "Phone account details unavailable", e);
                }
            }
            if (Build.VERSION.SDK_INT >= 30
                    && simAccounts.size() > 1
                    && telephonyManager != null
                    && hasPermission(Manifest.permission.READ_PHONE_STATE)) {
                simAccounts.sort(Comparator.comparingInt(this::getPhoneAccountSlotIndex));
            }
        } catch (SecurityException e) {
            Log.w(TAG, "Call-capable phone accounts unavailable", e);
        } catch (Exception e) {
            Log.w(TAG, "Phone account lookup failed", e);
        }
        return simAccounts;
    }

    private int getPhoneAccountSlotIndex(PhoneAccountHandle handle) {
        if (Build.VERSION.SDK_INT < 30 || telephonyManager == null || handle == null) {
            return Integer.MAX_VALUE;
        }
        if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED) {
            return Integer.MAX_VALUE;
        }
        try {
            int subscriptionId = telephonyManager.getSubscriptionId(handle);
            int slotIndex = SubscriptionManager.getSlotIndex(subscriptionId);
            return slotIndex < 0 ? Integer.MAX_VALUE : slotIndex;
        } catch (SecurityException e) {
            Log.w(TAG, "SIM slot permission unavailable", e);
            return Integer.MAX_VALUE;
        } catch (RuntimeException e) {
            Log.w(TAG, "SIM slot index unavailable", e);
            return Integer.MAX_VALUE;
        }
    }

    @SuppressLint({"MissingPermission", "Deprecated"})
    @SuppressWarnings("deprecation") // Telecom fallback is restricted to verified RINGING state.
    private void answerCall() {
        boolean telephonyRinging = currentCallState == TelephonyManager.CALL_STATE_RINGING;
        boolean attempted = MyNotificationListener.performCallAction(
                MyNotificationListener.CALL_ACTION_ANSWER);
        if (!attempted && telephonyRinging
                && hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) {
            try {
                TelecomManager tm = (TelecomManager) getSystemService(TELECOM_SERVICE);
                if (tm != null) {
                    tm.acceptRingingCall();
                    attempted = true;
                }
            } catch (Exception e) {
                Log.w(TAG, "Telecom answer failed; trying headset fallback", e);
            }
        }
        if (!attempted && telephonyRinging) {
            attempted = dispatchMediaKey(KeyEvent.KEYCODE_HEADSETHOOK);
        }
        if (attempted) {
            // Do not play acknowledgement TTS after answering. The call can
            // connect synchronously and route this audio into the conversation.
            scheduleCallActionVerification(false, "Answer may not be supported on this phone");
        } else if (telephonyRinging
                && !hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) {
            speakSystem("Open Ride mode Contacts and enable call controls");
        } else {
            speakSystem("Answer failed");
        }
    }

    @SuppressLint({"MissingPermission", "Deprecated"})
    @SuppressWarnings("deprecation") // Telecom fallback is restricted to verified RINGING state.
    private void declineIncomingCall() {
        if (!isIncomingCallInteraction()) return;
        boolean telephonyRinging = currentCallState == TelephonyManager.CALL_STATE_RINGING;
        boolean attempted = MyNotificationListener.performCallAction(
                MyNotificationListener.CALL_ACTION_DECLINE);
        if (!attempted && telephonyRinging && Build.VERSION.SDK_INT >= 28
                && hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) {
            try {
                TelecomManager tm = (TelecomManager) getSystemService(TELECOM_SERVICE);
                if (tm != null) attempted = tm.endCall();
            } catch (Exception e) {
                Log.w(TAG, "Telecom decline failed; trying headset fallback", e);
            }
        }
        if (!attempted && telephonyRinging) {
            attempted = dispatchMediaKey(KeyEvent.KEYCODE_HEADSETHOOK);
        }
        if (attempted) {
            if (!isCallAudioActive()) speakSystem("Declining call");
            scheduleCallActionVerification(true, "Decline may not be supported on this phone");
        } else if (!isCallAudioActive()) {
            speakSystem("Decline failed");
        }
    }

    private void scheduleCallActionVerification(boolean expectIdle, String failureMessage) {
        cancelCallActionVerification();
        Handler handler = mainHandler;
        if (handler == null) return;
        callActionVerificationRunnable = () -> {
            callActionVerificationRunnable = null;
            boolean success = expectIdle
                    ? currentCallState == TelephonyManager.CALL_STATE_IDLE
                        && !isCallAudioActive()
                        && !MyNotificationListener.hasActiveCallNotification()
                    : currentCallState != TelephonyManager.CALL_STATE_RINGING
                        && !MyNotificationListener.hasIncomingCallNotification();
            if (!success && isRiding() && !UserPreferences.isMuted(this)
                    && !isCallAudioActive()) {
                speakSystem(failureMessage);
            }
        };
        handler.postDelayed(callActionVerificationRunnable, CALL_ACTION_VERIFY_DELAY_MS);
    }

    private void cancelCallActionVerification() {
        Handler handler = mainHandler;
        if (handler != null && callActionVerificationRunnable != null) {
            handler.removeCallbacks(callActionVerificationRunnable);
        }
        callActionVerificationRunnable = null;
    }

    private void controlMusic(int keyCode) {
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            lastKnownMediaPlayingAt = 0L;
        } else if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) {
            lastKnownMediaPlayingAt = SystemClock.elapsedRealtime();
        }
        boolean handledByController = false;
        try {
            MediaController controller = MyNotificationListener.getActiveController();
            if (controller != null && controller.getTransportControls() != null) {
                if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY) controller.getTransportControls().play();
                else if (keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE) controller.getTransportControls().pause();
                else if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) controller.getTransportControls().skipToNext();
                else if (keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS) controller.getTransportControls().skipToPrevious();
                handledByController = true;
            }
        } catch (Exception e) {
            Log.w(TAG, "Media-session command failed; using media-key fallback", e);
            handledByController = false;
        }
        if (!handledByController) dispatchMediaKey(keyCode);
    }


    private void pauseMusicSilently() {
        controlMusic(KeyEvent.KEYCODE_MEDIA_PAUSE);
    }

    private boolean dispatchMediaKey(int keyCode) {
        if (audioManager == null) return false;
        try {
            long now = SystemClock.uptimeMillis();
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Media-key dispatch failed", e);
            return false;
        }
    }

    private void adjustMusicVolume(boolean increase) {
        if (audioManager == null) return;
        try {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    increase ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_REMOVE_SOUND_AND_VIBRATE);
            // Keep media/volume commands silent so TTS does not interrupt or get re-recognized.
        } catch (RuntimeException e) {
            Log.w(TAG, "Music volume adjustment failed", e);
        }
    }

    private void setMusicVolumeToMax() {
        if (audioManager == null) return;
        try {
            int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_REMOVE_SOUND_AND_VIBRATE);
            // Keep media/volume commands silent so TTS does not interrupt or get re-recognized.
        } catch (RuntimeException e) {
            Log.w(TAG, "Setting maximum music volume failed", e);
        }
    }

    private void enableMuteMode() {
        UserPreferences.setMuted(this, true);
        clearPendingContactChoice();
        clearPendingCallRequest();
        clearPendingCallConfirmation();
        cancelContactLookup();
        clearCallFlowMediaState();
        discardPendingMediaRestore();
        pauseMusicSilently();
        activeUtteranceId = null;
        cancelSpeechWatchdog();
        try {
            if (tts != null) tts.stop();
        } catch (Exception ignored) { }
        stopAfterCurrentSpeech = false;
        speechOutputActive = false;
        releaseSpeechAudioFocus();
        restartListening();
    }

    private void disableMuteMode() {
        UserPreferences.setMuted(this, false);
        speakSystem("Mute off");
    }

    private boolean hasPermission(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void speakSystem(String text) {
        if (UserPreferences.isMuted(this)) return;
        speakInternal(text, false);
    }

    private void speakNotification(String text) {
        if (!canAnnounceNotifications()) return;
        // Ride mode announces only the newest notification. Queueing stale
        // notifications can keep the microphone disabled for an unsafe duration.
        speakInternal(text, false);
    }

    private void stopRidingModeWithSpeech(String message) {
        if (stopping) return;
        boolean stopSilentlyForCall = isSpeechUnsafeDuringCall();
        rememberMediaForShutdown();
        stopping = true;
        updateRidingState(false);
        clearPendingContactChoice();
        clearPendingCallRequest();
        clearPendingCallConfirmation();
        cancelContactLookup();
        clearCallFlowMediaState();
        discardPendingMediaRestore();
        stopVoiceWatchdog();
        cancelEngineSessionTimeout();
        stopListening();
        unregisterPhoneListener();
        if (stopSilentlyForCall
                || !ttsReady
                || tts == null
                || UserPreferences.isMuted(this)) {
            restoreMediaBeforeShutdown();
            shutdownRidingMode(true);
            stopSelf();
            return;
        }
        speakInternal(message, true);
    }

    private void cancelPendingStopSpeech() {
        boolean shouldRestoreMedia = restoreMediaWhenStopping;
        restoreMediaWhenStopping = false;
        stopping = false;
        stopAfterCurrentSpeech = false;
        speechOutputActive = false;
        activeUtteranceId = null;
        cancelSpeechWatchdog();
        try {
            if (tts != null) tts.stop();
        } catch (Exception ignored) { }
        releaseSpeechAudioFocus();
        if (shouldRestoreMedia && !UserPreferences.isMuted(this)) {
            mediaWasPlayingBeforeListen = true;
            mediaRestoreAttempted = false;
            restoreMediaPlaybackIfRecognitionPausedIt();
        }
    }

    private void speakInternal(String text, boolean stopAfterSpeech) {
        if (isSpeechUnsafeDuringCall()) {
            if (stopAfterSpeech) {
                restoreMediaBeforeShutdown();
                shutdownRidingMode(true);
                stopSelf();
            }
            return;
        }
        if (!ttsReady || tts == null || text == null || text.trim().length() == 0) {
            if (stopAfterSpeech) {
                shutdownRidingMode(true);
                stopSelf();
            }
            return;
        }
        try {
            stopAfterCurrentSpeech = stopAfterSpeech;
            speechOutputActive = true;
            stopListening();
            requestSpeechAudioFocus();
            Bundle params = new Bundle();
            params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
            String utteranceId = "RidingModeUtterance" + (++utteranceCounter);
            activeUtteranceId = utteranceId;
            cancelSpeechWatchdog();
            int result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId);
            if (result == TextToSpeech.ERROR) {
                onSpeechFinished(utteranceId);
                return;
            }
            if (mainHandler != null) {
                long watchdogMs = RuntimePolicy.speechWatchdogMillis(text);
                speechWatchdogRunnable = () -> onSpeechFinished(utteranceId);
                mainHandler.postDelayed(speechWatchdogRunnable, watchdogMs);
            }
        } catch (Exception e) {
            Log.w(TAG, "Text-to-speech failed", e);
            onSpeechFinished(activeUtteranceId);
        }
    }

    private void cancelSpeechWatchdog() {
        if (mainHandler != null && speechWatchdogRunnable != null) {
            mainHandler.removeCallbacks(speechWatchdogRunnable);
        }
        speechWatchdogRunnable = null;
    }

    private AudioAttributes buildSpeechAudioAttributes() {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
    }

    private void requestSpeechAudioFocus() {
        if (audioManager == null || speechAudioFocusHeld) return;
        try {
            speechAudioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(buildSpeechAudioAttributes())
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener(focusChange -> { })
                    .build();
            speechAudioFocusHeld = audioManager.requestAudioFocus(speechAudioFocusRequest)
                    == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            if (!speechAudioFocusHeld) speechAudioFocusRequest = null;
        } catch (Exception e) {
            Log.w(TAG, "Speech audio focus request failed", e);
            speechAudioFocusHeld = false;
            speechAudioFocusRequest = null;
        }
    }

    private void releaseSpeechAudioFocus() {
        if (audioManager != null && speechAudioFocusHeld && speechAudioFocusRequest != null) {
            try {
                audioManager.abandonAudioFocusRequest(speechAudioFocusRequest);
            } catch (Exception e) {
                Log.w(TAG, "Speech audio focus release failed", e);
            }
        }
        speechAudioFocusHeld = false;
        speechAudioFocusRequest = null;
    }

    private String normalizePhoneNumber(String value) {
        if (value == null) return "";
        String normalized = PhoneNumberUtils.normalizeNumber(value);
        return normalized == null ? "" : normalized.trim();
    }

    private boolean phoneNumbersMatch(String left, String right) {
        return RuntimePolicy.phoneNumbersMatchStrictly(
                normalizePhoneNumber(left), normalizePhoneNumber(right));
    }

    private void onSpeechFinished(String utteranceId) {
        if (utteranceId == null || !utteranceId.equals(activeUtteranceId)) return;
        cancelSpeechWatchdog();
        activeUtteranceId = null;
        speechOutputActive = false;
        releaseSpeechAudioFocus();
        suppressListeningUntilMillis = SystemClock.elapsedRealtime() + 1200L;
        if (stopping || stopAfterCurrentSpeech) {
            stopAfterCurrentSpeech = false;
            restoreMediaBeforeShutdown();
            shutdownRidingMode(true);
            stopSelf();
            return;
        }
        scheduleListeningRestart(1200L);
    }


    private void scheduleEngineSessionTimeout() {
        cancelEngineSessionTimeout();
        Handler handler = mainHandler;
        if (handler == null) return;
        engineSessionDeadlineElapsedRealtime =
                SystemClock.elapsedRealtime() + MAX_ENGINE_SESSION_MS;
        engineSessionTimeoutRunnable = () -> {
            engineSessionTimeoutRunnable = null;
            if (!isRiding() || stopping) return;
            long now = SystemClock.elapsedRealtime();
            if (RuntimePolicy.hasElapsedDeadline(engineSessionDeadlineElapsedRealtime, now)) {
                stopRidingModeWithSpeech("Ride mode session ended");
                return;
            }
            Handler currentHandler = mainHandler;
            if (currentHandler != null) {
                long remaining = Math.max(250L, engineSessionDeadlineElapsedRealtime - now);
                engineSessionTimeoutRunnable = this::checkEngineSessionTimeout;
                currentHandler.postDelayed(engineSessionTimeoutRunnable, remaining);
            }
        };
        handler.postDelayed(engineSessionTimeoutRunnable, MAX_ENGINE_SESSION_MS);
    }

    private void checkEngineSessionTimeout() {
        engineSessionTimeoutRunnable = null;
        if (!isRiding() || stopping) return;
        long now = SystemClock.elapsedRealtime();
        if (RuntimePolicy.hasElapsedDeadline(engineSessionDeadlineElapsedRealtime, now)) {
            stopRidingModeWithSpeech("Ride mode session ended");
            return;
        }
        Handler handler = mainHandler;
        if (handler != null) {
            long remaining = Math.max(250L, engineSessionDeadlineElapsedRealtime - now);
            engineSessionTimeoutRunnable = this::checkEngineSessionTimeout;
            handler.postDelayed(engineSessionTimeoutRunnable, remaining);
        }
    }

    private void cancelEngineSessionTimeout() {
        Handler handler = mainHandler;
        if (handler != null && engineSessionTimeoutRunnable != null) {
            handler.removeCallbacks(engineSessionTimeoutRunnable);
        }
        engineSessionTimeoutRunnable = null;
        engineSessionDeadlineElapsedRealtime = 0L;
    }

    private void createNotificationChannel() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) return;
        manager.deleteNotificationChannel(LEGACY_CHANNEL_ID);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.notification_channel_description));
        channel.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        channel.setShowBadge(false);
        channel.enableVibration(false);
        channel.setSound(null, null);
        manager.createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        Intent stopIntent = new Intent(this, RidingForegroundService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPendingIntent = PendingIntent.getService(
                this,
                7002,
                stopIntent,
                pendingIntentFlags());

        Intent contentIntent = new Intent(this, MainActivity.class);
        contentIntent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentPendingIntent = PendingIntent.getActivity(
                this,
                7003,
                contentIntent,
                pendingIntentFlags());

        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID);
        builder.setContentTitle(getString(R.string.foreground_notification_title))
                .setContentText(getString(R.string.foreground_notification_text))
                .setSmallIcon(R.drawable.ic_stat_riding)
                .setContentIntent(contentPendingIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setLocalOnly(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                        getString(R.string.foreground_notification_stop),
                        stopPendingIntent).build());
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return builder.build();
    }

    private int pendingIntentFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
    }

    @Override
    public void onInit(int status) {
        TextToSpeech engine = tts;
        ttsReady = false;
        if (status != TextToSpeech.SUCCESS || engine == null) {
            Log.e(TAG, "Text-to-speech engine is unavailable; status=" + status);
            markTextToSpeechUnavailable(engine);
            return;
        }

        try {
            int languageStatus = engine.setLanguage(Locale.US);
            if (languageStatus == TextToSpeech.LANG_MISSING_DATA
                    || languageStatus == TextToSpeech.LANG_NOT_SUPPORTED) {
                Log.e(TAG, "English text-to-speech language is unavailable");
                markTextToSpeechUnavailable(engine);
                return;
            }

            int attributesStatus = engine.setAudioAttributes(buildSpeechAudioAttributes());
            if (attributesStatus == TextToSpeech.ERROR) {
                Log.w(TAG, "Text-to-speech audio attributes were rejected");
            }

            int listenerStatus = engine.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override
                public void onStart(String utteranceId) { }

                @Override
                public void onDone(String utteranceId) {
                    Handler handler = mainHandler;
                    if (handler != null) handler.post(() -> onSpeechFinished(utteranceId));
                }

                @Override
                @SuppressWarnings("deprecation") // Abstract compatibility callback on older Android releases.
                public void onError(String utteranceId) {
                    Handler handler = mainHandler;
                    if (handler != null) handler.post(() -> onSpeechFinished(utteranceId));
                }

                @Override
                public void onStop(String utteranceId, boolean interrupted) {
                    Handler handler = mainHandler;
                    if (handler != null) handler.post(() -> onSpeechFinished(utteranceId));
                }
            });
            if (listenerStatus == TextToSpeech.ERROR) {
                Log.e(TAG, "Text-to-speech progress listener could not be registered");
                markTextToSpeechUnavailable(engine);
                return;
            }

            ttsReady = true;
            if (isRiding() && !stopping && !UserPreferences.isMuted(this)) {
                speakSystem("Voice ready");
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "Text-to-speech configuration failed", e);
            markTextToSpeechUnavailable(engine);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        rememberMediaForShutdown();
        restoreMediaBeforeShutdown();
        shutdownRidingMode(true);

        Handler handler = mainHandler;
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }
        mainHandler = null;

        TextToSpeech engine = tts;
        tts = null;
        ttsReady = false;
        if (engine != null) {
            try {
                engine.stop();
                engine.shutdown();
            } catch (RuntimeException e) {
                Log.w(TAG, "Text-to-speech shutdown failed", e);
            }
        }

        if (contactExecutor != null) {
            contactExecutor.shutdownNow();
            contactExecutor = null;
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) { }
        foregroundPromoted = false;
        RidingForegroundService active = getActiveInstance();
        if (active == this) activeInstanceRef = new WeakReference<>(null);
        super.onDestroy();
    }

    private static class ContactMatch {
        final String name;
        final String number;
        final int score;
        final String normalizedName;
        final boolean customPriority;

        ContactMatch(String name, String number, int score, boolean customPriority) {
            this.name = name == null ? "" : name;
            this.number = number == null ? "" : number;
            this.score = score;
            this.customPriority = customPriority;
            this.normalizedName = RuntimePolicy.normalizeContactName(this.name);
        }
    }

    private static class PendingCallConfirmation {
        final String displayName;
        final String number;
        final long createdAt;

        PendingCallConfirmation(String displayName, String number, long createdAt) {
            this.displayName = displayName;
            this.number = number;
            this.createdAt = createdAt;
        }
    }

    private static class PendingCallRequest {
        final String displayName;
        final String number;
        final List<PhoneAccountHandle> phoneAccounts;
        final long createdAt;

        PendingCallRequest(String displayName, String number,
                           List<PhoneAccountHandle> phoneAccounts, long createdAt) {
            this.displayName = displayName;
            this.number = number;
            this.phoneAccounts = new ArrayList<>(phoneAccounts);
            this.createdAt = createdAt;
        }
    }
}
