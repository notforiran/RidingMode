package com.ridingmode.app;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Person;
import android.content.ComponentName;
import android.content.Context;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

public class MyNotificationListener extends NotificationListenerService {
    private static final String TAG = "NotifListener";
    private static final long DUPLICATE_COOLDOWN_MS = 120000L;
    private static final long MIN_ANNOUNCEMENT_INTERVAL_MS = 1500L;
    private static final int MAX_RECENT_NOTIFICATIONS = 60;
    private static final int MAX_SPOKEN_CHARACTERS = 240;
    private static final int MAX_RAW_NOTIFICATION_CHARACTERS = 2000;
    private static final Pattern URL_PATTERN = Pattern.compile("(?i)(?:https?://|www\\.)\\S+");
    private static final LinkedHashMap<String, Long> recentNotifications =
            new LinkedHashMap<String, Long>(MAX_RECENT_NOTIFICATIONS, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > MAX_RECENT_NOTIFICATIONS;
                }
            };

    public static final int CALL_ACTION_ANSWER = 1;
    public static final int CALL_ACTION_DECLINE = 2;
    private static final long CALL_IDENTITY_TTL_MS = 30000L;
    private static final long CALL_NOTIFICATION_VALIDATION_INTERVAL_MS = 3000L;

    private static volatile WeakReference<MyNotificationListener> instanceRef =
            new WeakReference<>(null);
    private static final Object CALL_STATE_LOCK = new Object();
    private static volatile String currentCallIdentity = "";
    private static volatile long currentCallIdentityAt;
    private static volatile String currentCallNotificationKey = "";
    private static volatile boolean currentCallIncoming;
    private static volatile boolean currentCallOngoing;
    private static volatile int currentCallPriority;
    private static volatile long currentCallPostTime;
    private static volatile long lastCallNotificationValidationAt;

    private final Handler announcementHandler = new Handler(Looper.getMainLooper());
    private final Object announcementLock = new Object();
    private Runnable pendingAnnouncementRunnable;
    private String pendingAnnouncement;
    private long lastAnnouncementAt;

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        instanceRef = new WeakReference<>(this);
        if (RidingForegroundService.isRiding()) {
            refreshCurrentCallNotificationFromActive();
        } else {
            clearCurrentCallIdentity();
        }
        Log.d(TAG, "Notification listener connected");
    }

    @Override
    public void onListenerDisconnected() {
        if (getInstance() == this) instanceRef = new WeakReference<>(null);
        clearCurrentCallIdentity();
        clearAnnouncementHistory();
        cancelPendingAnnouncement();
        try {
            requestRebind(new ComponentName(this, MyNotificationListener.class));
        } catch (Exception e) {
            Log.w(TAG, "Notification listener rebind request failed", e);
        }
        super.onListenerDisconnected();
    }

    @Override
    public void onDestroy() {
        if (getInstance() == this) instanceRef = new WeakReference<>(null);
        clearCurrentCallIdentity();
        clearAnnouncementHistory();
        cancelPendingAnnouncement();
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            if (sbn == null || sbn.getNotification() == null) return;
            if (getPackageName().equals(sbn.getPackageName())) return;
            Notification sourceNotification = sbn.getNotification();
            if (Notification.CATEGORY_CALL.equals(sourceNotification.category)) {
                // Do not retain caller identity while Ride mode is disabled.
                if (!RidingForegroundService.isRiding()) {
                    clearCurrentCallIdentity();
                    return;
                }
                if (isActionableCallNotification(sourceNotification)) {
                    // Re-rank active calls, then consider the posted notification
                    // directly in case NotificationManager has not exposed it yet.
                    refreshCurrentCallNotificationFromActive();
                    if (shouldSelectCallNotification(sbn, sourceNotification)) {
                        updateCurrentCallNotification(sbn, sourceNotification);
                    }
                } else if (isCurrentCallNotificationKey(sbn.getKey())) {
                    clearCurrentCallIdentity();
                    refreshCurrentCallNotificationFromActive();
                }
                return;
            }
            if (!RidingForegroundService.canAnnounceNotifications()) return;
            if (shouldIgnoreNotification(sbn, sourceNotification)) return;
            Notification readableNotification = resolveReadableNotification(sourceNotification);
            String message = readableNotification == null
                    ? buildLockedPrivateFallback()
                    : buildReadableMessage(readableNotification);
            if (message.length() == 0 || RuntimePolicy.containsSensitiveCode(message)) return;
            if (wasRecentlyRead(sbn.getPackageName() + "|" + message)) return;
            scheduleLatestAnnouncement(message);
        } catch (Exception e) {
            Log.w(TAG, "Ignoring notification after safe failure", e);
        }
    }

    private static MyNotificationListener getInstance() {
        WeakReference<MyNotificationListener> reference = instanceRef;
        return reference == null ? null : reference.get();
    }

    private static void clearCurrentCallIdentity() {
        synchronized (CALL_STATE_LOCK) {
            currentCallNotificationKey = "";
            currentCallIncoming = false;
            currentCallOngoing = false;
            currentCallPriority = 0;
            currentCallPostTime = 0L;
            currentCallIdentity = "";
            currentCallIdentityAt = 0L;
            lastCallNotificationValidationAt = 0L;
        }
    }

    private static boolean isCurrentCallNotificationKey(String key) {
        if (key == null) return false;
        synchronized (CALL_STATE_LOCK) {
            return key.equals(currentCallNotificationKey);
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn != null && isCurrentCallNotificationKey(sbn.getKey())) {
            clearCurrentCallIdentity();
            if (RidingForegroundService.isRiding()) {
                // Immediately select another concurrent call notification rather
                // than leaving call controls unavailable until the next poll.
                refreshCurrentCallNotificationFromActive();
            }
        }
        super.onNotificationRemoved(sbn);
    }

    private static boolean shouldSelectCallNotification(
            StatusBarNotification sbn, Notification notification) {
        if (sbn == null || notification == null) return false;
        int priority = RuntimePolicy.callNotificationPriority(
                hasAnswerAction(notification),
                hasDeclineAction(notification),
                hasEndAction(notification));
        synchronized (CALL_STATE_LOCK) {
            return currentCallNotificationKey == null
                    || currentCallNotificationKey.length() == 0
                    || priority > currentCallPriority
                    || (priority == currentCallPriority && sbn.getPostTime() > currentCallPostTime);
        }
    }

    private void updateCurrentCallNotification(StatusBarNotification sbn, Notification notification) {
        boolean answerable = hasAnswerAction(notification);
        boolean decline = hasDeclineAction(notification);
        boolean end = hasEndAction(notification);
        int priority = RuntimePolicy.callNotificationPriority(answerable, decline, end);
        long now = SystemClock.elapsedRealtime();
        String identity = extractCallIdentity(notification);
        synchronized (CALL_STATE_LOCK) {
            currentCallNotificationKey = sbn.getKey() == null ? "" : sbn.getKey();
            currentCallIncoming = priority >= 300;
            currentCallOngoing = priority == 200;
            currentCallPriority = priority;
            currentCallPostTime = sbn.getPostTime();
            currentCallIdentity = identity;
            currentCallIdentityAt = now;
            lastCallNotificationValidationAt = now;
        }
        cancelPendingAnnouncement();
    }

    private String extractCallIdentity(Notification notification) {
        if (notification == null || notification.extras == null) return "";
        ArrayList<String> candidates = new ArrayList<>();
        addIdentityCandidate(candidates,
                notification.extras.getCharSequence(Notification.EXTRA_TITLE));
        addIdentityCandidate(candidates,
                notification.extras.getCharSequence(Notification.EXTRA_TEXT));
        addIdentityCandidate(candidates,
                notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
        addLegacyPeopleCandidates(candidates, notification.extras);
        if (Build.VERSION.SDK_INT >= 28) {
            addPersonCandidates(candidates, notification.extras);
        }
        if (Build.VERSION.SDK_INT >= 31) {
            addCallStylePersonCandidate(candidates, notification.extras);
        }

        StringBuilder identity = new StringBuilder();
        for (String candidate : candidates) {
            if (candidate.length() == 0 || isGenericCallLabel(candidate)) continue;
            if (identity.length() > 0
                    && (" " + identity.toString().toLowerCase(Locale.ROOT) + " ")
                    .contains(" " + candidate.toLowerCase(Locale.ROOT) + " ")) {
                continue;
            }
            if (identity.length() > 0) identity.append(' ');
            identity.append(candidate);
            if (identity.length() >= MAX_SPOKEN_CHARACTERS) break;
        }
        return limitLength(identity.toString());
    }

    private void addIdentityCandidate(List<String> candidates, CharSequence value) {
        if (value == null) return;
        String cleaned = clean(value.toString());
        if (cleaned.length() > 0 && !candidates.contains(cleaned)) candidates.add(cleaned);
    }

    @SuppressWarnings("deprecation") // EXTRA_PEOPLE supports legacy notification producers.
    private void addLegacyPeopleCandidates(List<String> candidates, Bundle extras) {
        if (extras == null) return;
        String[] people = extras.getStringArray(Notification.EXTRA_PEOPLE);
        if (people == null) return;
        for (String person : people) addIdentityCandidate(candidates, person);
    }

    @android.annotation.TargetApi(28)
    @SuppressWarnings("deprecation") // Typed Bundle access exists only on API 33+.
    private void addPersonCandidates(List<String> candidates, Bundle extras) {
        ArrayList<Person> people;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                people = extras.getParcelableArrayList(
                        Notification.EXTRA_PEOPLE_LIST, Person.class);
            } else {
                people = extras.getParcelableArrayList(Notification.EXTRA_PEOPLE_LIST);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not inspect call notification people", e);
            return;
        }
        if (people == null) return;
        for (Person person : people) {
            if (person == null) continue;
            addIdentityCandidate(candidates, person.getName());
            addIdentityCandidate(candidates, person.getUri());
        }
    }

    @android.annotation.TargetApi(31)
    @SuppressWarnings("deprecation") // Typed Bundle access exists only on API 33+.
    private void addCallStylePersonCandidate(List<String> candidates, Bundle extras) {
        if (extras == null) return;
        try {
            Person person = Build.VERSION.SDK_INT >= 33
                    ? extras.getParcelable(Notification.EXTRA_CALL_PERSON, Person.class)
                    : extras.getParcelable(Notification.EXTRA_CALL_PERSON);
            if (person == null) return;
            addIdentityCandidate(candidates, person.getName());
            addIdentityCandidate(candidates, person.getUri());
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not inspect CallStyle person", e);
        }
    }

    private void refreshCurrentCallNotificationFromActive() {
        if (!RidingForegroundService.isRiding()) {
            clearCurrentCallIdentity();
            return;
        }
        StatusBarNotification[] active;
        try {
            active = getActiveNotifications();
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not inspect existing call notifications", e);
            return;
        }
        long validatedAt = SystemClock.elapsedRealtime();
        if (active == null) {
            clearCurrentCallIdentity();
            synchronized (CALL_STATE_LOCK) {
                lastCallNotificationValidationAt = validatedAt;
            }
            return;
        }
        StatusBarNotification selected = null;
        int selectedPriority = -1;
        for (StatusBarNotification sbn : active) {
            if (sbn == null || sbn.getNotification() == null) continue;
            Notification notification = sbn.getNotification();
            if (!isActionableCallNotification(notification)) continue;
            int priority = RuntimePolicy.callNotificationPriority(
                    hasAnswerAction(notification),
                    hasDeclineAction(notification),
                    hasEndAction(notification));
            if (priority > selectedPriority
                    || (priority == selectedPriority
                    && (selected == null || sbn.getPostTime() > selected.getPostTime()))) {
                selected = sbn;
                selectedPriority = priority;
            }
        }
        if (selected != null) {
            updateCurrentCallNotification(selected, selected.getNotification());
        } else {
            clearCurrentCallIdentity();
            synchronized (CALL_STATE_LOCK) {
                lastCallNotificationValidationAt = validatedAt;
            }
        }
    }

    private boolean isGenericCallLabel(String value) {
        if (value == null) return true;
        String normalized = value.toLowerCase(Locale.US).replaceAll("[^a-z ]", " ")
                .replaceAll("\\s+", " ").trim();
        return normalized.length() == 0
                || normalized.equals("incoming call")
                || normalized.equals("ongoing call")
                || normalized.equals("call in progress")
                || normalized.equals("phone")
                || normalized.equals("dialer");
    }

    private boolean shouldIgnoreNotification(StatusBarNotification sbn, Notification notification) {
        if ((notification.flags & Notification.FLAG_ONGOING_EVENT) != 0) return true;
        if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return true;
        if (notification.visibility == Notification.VISIBILITY_SECRET) return true;
        String category = notification.category;
        if (Notification.CATEGORY_TRANSPORT.equals(category)) return true;
        if (Notification.CATEGORY_PROGRESS.equals(category)) return true;
        if (Notification.CATEGORY_SERVICE.equals(category)) return true;
        if (Notification.CATEGORY_CALL.equals(category)) return true;
        return notification.extras != null && notification.extras.containsKey("android.mediaSession");
    }

    private Notification resolveReadableNotification(Notification notification) {
        if (notification == null || notification.visibility == Notification.VISIBILITY_SECRET) return null;
        if (notification.visibility != Notification.VISIBILITY_PRIVATE || !isDeviceLocked()) return notification;
        Notification publicVersion = notification.publicVersion;
        if (publicVersion == null
                || publicVersion == notification
                || publicVersion.visibility != Notification.VISIBILITY_PUBLIC) {
            return null;
        }
        return publicVersion;
    }

    private String buildLockedPrivateFallback() {
        return "New private notification";
    }

    private boolean isDeviceLocked() {
        try {
            KeyguardManager manager = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
            return manager == null || manager.isDeviceLocked();
        } catch (Exception e) {
            Log.w(TAG, "Could not determine device lock state; using private notification fallback", e);
            return true;
        }
    }

    private String buildReadableMessage(Notification notification) {
        Bundle extras = notification.extras;
        if (extras == null) return "";

        CharSequence title = extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence text = extras.getCharSequence(Notification.EXTRA_TEXT);
        CharSequence bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        CharSequence[] textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);

        String titleText = clean(title == null ? "" : title.toString());
        String bodyText = "";
        if (textLines != null && textLines.length > 0) {
            CharSequence latest = textLines[textLines.length - 1];
            if (latest != null) bodyText = clean(latest.toString());
        }
        if (bodyText.length() == 0 && bigText != null) bodyText = clean(bigText.toString());
        if (bodyText.length() == 0 && text != null) bodyText = clean(text.toString());

        String message;
        if (bodyText.length() == 0) message = titleText;
        else if (titleText.length() == 0) message = bodyText;
        else if (bodyText.toLowerCase(Locale.US).contains(titleText.toLowerCase(Locale.US))) message = bodyText;
        else message = titleText + " says " + bodyText;
        return limitLength(message);
    }

    private String clean(String value) {
        if (value == null) return "";
        String bounded = truncateRaw(value);
        String withoutControls = bounded.replaceAll(
                "[\\u0000-\\u001F\\u007F-\\u009F\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F]", " ");
        String withoutUrls = URL_PATTERN.matcher(withoutControls).replaceAll("link");
        return withoutUrls.replaceAll("\\s+", " ").trim();
    }


    private String truncateRaw(String value) {
        if (value.length() <= MAX_RAW_NOTIFICATION_CHARACTERS) return value;
        int end = MAX_RAW_NOTIFICATION_CHARACTERS;
        if (Character.isHighSurrogate(value.charAt(end - 1))
                && end < value.length()
                && Character.isLowSurrogate(value.charAt(end))) {
            end--;
        }
        return value.substring(0, end);
    }

    private String limitLength(String value) {
        if (value == null || value.length() <= MAX_SPOKEN_CHARACTERS) return value == null ? "" : value;
        int end = MAX_SPOKEN_CHARACTERS;
        if (end < value.length()
                && Character.isHighSurrogate(value.charAt(end - 1))
                && Character.isLowSurrogate(value.charAt(end))) {
            end--;
        }
        return value.substring(0, end).trim() + "…";
    }

    private boolean wasRecentlyRead(String fingerprint) {
        long now = SystemClock.elapsedRealtime();
        synchronized (recentNotifications) {
            Long previous = recentNotifications.get(fingerprint);
            if (previous != null && now - previous < DUPLICATE_COOLDOWN_MS) return true;
            recentNotifications.put(fingerprint, now);
            return false;
        }
    }

    private void scheduleLatestAnnouncement(String message) {
        if (message == null || message.length() == 0) return;
        synchronized (announcementLock) {
            pendingAnnouncement = message;
            if (pendingAnnouncementRunnable != null) {
                announcementHandler.removeCallbacks(pendingAnnouncementRunnable);
            }
            long now = SystemClock.elapsedRealtime();
            long earliestByRateLimit = Math.max(0L, MIN_ANNOUNCEMENT_INTERVAL_MS - (now - lastAnnouncementAt));
            long delayMs = Math.max(250L, earliestByRateLimit);
            pendingAnnouncementRunnable = this::deliverPendingAnnouncement;
            announcementHandler.postDelayed(pendingAnnouncementRunnable, delayMs);
        }
    }

    private void deliverPendingAnnouncement() {
        String message;
        synchronized (announcementLock) {
            message = pendingAnnouncement;
            pendingAnnouncement = null;
            pendingAnnouncementRunnable = null;
            lastAnnouncementAt = SystemClock.elapsedRealtime();
        }
        if (message == null || message.length() == 0 || getInstance() != this) return;
        if (!RidingForegroundService.canAnnounceNotifications()) {
            return;
        }
        RidingForegroundService.deliverNotificationFromListener(message);
    }

    private void cancelPendingAnnouncement() {
        synchronized (announcementLock) {
            if (pendingAnnouncementRunnable != null) {
                announcementHandler.removeCallbacks(pendingAnnouncementRunnable);
            }
            pendingAnnouncementRunnable = null;
            pendingAnnouncement = null;
        }
    }

    public static void cancelPendingAnnouncements() {
        MyNotificationListener listener = getInstance();
        if (listener != null) listener.cancelPendingAnnouncement();
    }

    private static void clearAnnouncementHistory() {
        synchronized (recentNotifications) {
            recentNotifications.clear();
        }
        MyNotificationListener listener = getInstance();
        if (listener != null) {
            synchronized (listener.announcementLock) {
                listener.lastAnnouncementAt = 0L;
            }
        }
    }

    public static void clearRuntimeStateForRideMode() {
        clearCurrentCallIdentity();
        clearAnnouncementHistory();
        cancelPendingAnnouncements();
    }

    public static String getCurrentCallIdentity() {
        if (!RidingForegroundService.isRiding()) {
            clearCurrentCallIdentity();
            return "";
        }
        synchronized (CALL_STATE_LOCK) {
            if (SystemClock.elapsedRealtime() - currentCallIdentityAt > CALL_IDENTITY_TTL_MS) return "";
            return currentCallIdentity == null ? "" : currentCallIdentity;
        }
    }

    public static boolean hasActiveCallNotification() {
        if (!RidingForegroundService.isRiding()) {
            clearCurrentCallIdentity();
            return false;
        }
        MyNotificationListener listener = getInstance();
        if (listener == null) {
            clearCurrentCallIdentity();
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        boolean refresh;
        synchronized (CALL_STATE_LOCK) {
            refresh = now - lastCallNotificationValidationAt
                    >= CALL_NOTIFICATION_VALIDATION_INTERVAL_MS;
        }
        if (refresh) listener.refreshCurrentCallNotificationFromActive();
        synchronized (CALL_STATE_LOCK) {
            return currentCallNotificationKey != null && currentCallNotificationKey.length() > 0;
        }
    }

    public static boolean hasIncomingCallNotification() {
        if (!hasActiveCallNotification()) return false;
        synchronized (CALL_STATE_LOCK) {
            return currentCallIncoming;
        }
    }

    public static boolean hasOngoingCallNotification() {
        if (!hasActiveCallNotification()) return false;
        synchronized (CALL_STATE_LOCK) {
            return currentCallOngoing;
        }
    }

    private static boolean hasAnswerAction(Notification notification) {
        if (notification == null || !Notification.CATEGORY_CALL.equals(notification.category)) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 31 && hasCallStyleAnswerIntent(notification)) return true;
        if (notification.actions == null) return false;
        for (Notification.Action action : notification.actions) {
            if (action != null && action.actionIntent != null && action.title != null
                    && RuntimePolicy.matchesAnswerActionTitle(action.title.toString())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isActionableCallNotification(Notification notification) {
        if (notification == null || !Notification.CATEGORY_CALL.equals(notification.category)) {
            return false;
        }
        boolean hasControl = hasAnswerAction(notification)
                || hasDeclineAction(notification)
                || hasEndAction(notification);
        boolean hasCallStyleControl = Build.VERSION.SDK_INT >= 31
                && (hasCallStyleIntent(notification, Notification.EXTRA_ANSWER_INTENT)
                || hasCallStyleIntent(notification, Notification.EXTRA_DECLINE_INTENT)
                || hasCallStyleIntent(notification, Notification.EXTRA_HANG_UP_INTENT));
        // Legacy VoIP notifications are accepted only while they are actually
        // ongoing or presenting an incoming-call full-screen intent. A missed
        // call notification with a generic action must never lock Ride mode.
        return RuntimePolicy.isActionableCallNotificationState(
                true,
                hasControl,
                hasCallStyleControl,
                (notification.flags & Notification.FLAG_ONGOING_EVENT) != 0,
                notification.fullScreenIntent != null);
    }

    private static boolean hasDeclineAction(Notification notification) {
        if (notification == null || !Notification.CATEGORY_CALL.equals(notification.category)) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 31 && hasCallStyleIntent(
                notification, Notification.EXTRA_DECLINE_INTENT)) return true;
        return hasTitledAction(notification, CALL_ACTION_DECLINE);
    }

    private static boolean hasEndAction(Notification notification) {
        if (notification == null || !Notification.CATEGORY_CALL.equals(notification.category)) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 31 && hasCallStyleIntent(
                notification, Notification.EXTRA_HANG_UP_INTENT)) return true;
        return hasTitledEndAction(notification);
    }

    private static boolean hasTitledAction(Notification notification, int requestedAction) {
        if (notification.actions == null) return false;
        for (Notification.Action action : notification.actions) {
            if (action == null || action.actionIntent == null || action.title == null) continue;
            if (matchesCallAction(action.title.toString(), requestedAction)) return true;
        }
        return false;
    }

    private static boolean hasTitledEndAction(Notification notification) {
        if (notification.actions == null) return false;
        for (Notification.Action action : notification.actions) {
            if (action != null && action.actionIntent != null && action.title != null
                    && RuntimePolicy.matchesEndActionTitle(action.title.toString())) {
                return true;
            }
        }
        return false;
    }

    @android.annotation.TargetApi(31)
    private static boolean hasCallStyleAnswerIntent(Notification notification) {
        return hasCallStyleIntent(notification, Notification.EXTRA_ANSWER_INTENT);
    }

    @android.annotation.TargetApi(31)
    private static boolean hasCallStyleIntent(Notification notification, String key) {
        return getCallStylePendingIntent(notification, key) != null;
    }

    @android.annotation.TargetApi(31)
    @SuppressWarnings("deprecation") // Typed Bundle access exists only on API 33+.
    private static PendingIntent getCallStylePendingIntent(Notification notification, String key) {
        if (notification == null || notification.extras == null || key == null) return null;
        try {
            return Build.VERSION.SDK_INT >= 33
                    ? notification.extras.getParcelable(key, PendingIntent.class)
                    : notification.extras.getParcelable(key);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not inspect CallStyle action", e);
            return null;
        }
    }

    public static boolean performCallAction(int requestedAction) {
        MyNotificationListener listener = getInstance();
        if (listener == null || !RidingForegroundService.isRiding()) return false;
        listener.refreshCurrentCallNotificationFromActive();
        StatusBarNotification[] active;
        try {
            active = listener.getActiveNotifications();
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not inspect active call notifications", e);
            return false;
        }
        if (active == null) return false;

        String preferredKey;
        synchronized (CALL_STATE_LOCK) {
            preferredKey = currentCallNotificationKey;
        }
        if (preferredKey == null || preferredKey.length() == 0) return false;
        for (StatusBarNotification sbn : active) {
            if (sbn != null && preferredKey.equals(sbn.getKey())) {
                // Fail closed: never execute a control from a different call
                // notification if the selected/current call action is stale.
                return performCallActionOnNotification(sbn, requestedAction);
            }
        }
        clearCurrentCallIdentity();
        return false;
    }

    private static boolean performCallActionOnNotification(
            StatusBarNotification sbn, int requestedAction) {
        if (sbn == null || sbn.getNotification() == null) return false;
        Notification notification = sbn.getNotification();
        if (!isActionableCallNotification(notification)) return false;
        if (Build.VERSION.SDK_INT >= 31
                && performCallStyleIntent(notification, requestedAction)) {
            return true;
        }
        if (notification.actions == null) return false;
        for (Notification.Action action : notification.actions) {
            if (action == null || action.actionIntent == null || action.title == null) continue;
            if (!matchesCallAction(action.title.toString(), requestedAction)) continue;
            try {
                action.actionIntent.send();
                return true;
            } catch (PendingIntent.CanceledException | RuntimeException e) {
                Log.w(TAG, "Call-notification action failed", e);
            }
        }
        return false;
    }

    @android.annotation.TargetApi(31)
    private static boolean performCallStyleIntent(Notification notification, int requestedAction) {
        if (notification == null || notification.extras == null) return false;
        String key;
        if (requestedAction == CALL_ACTION_ANSWER) {
            key = Notification.EXTRA_ANSWER_INTENT;
        } else if (requestedAction == CALL_ACTION_DECLINE) {
            key = Notification.EXTRA_DECLINE_INTENT;
        } else {
            return false;
        }
        try {
            PendingIntent intent = getCallStylePendingIntent(notification, key);
            if (intent == null) return false;
            intent.send();
            return true;
        } catch (PendingIntent.CanceledException | RuntimeException e) {
            Log.w(TAG, "CallStyle action failed", e);
            return false;
        }
    }

    private static boolean matchesCallAction(String rawTitle, int requestedAction) {
        if (requestedAction == CALL_ACTION_ANSWER) {
            return RuntimePolicy.matchesAnswerActionTitle(rawTitle);
        }
        if (requestedAction == CALL_ACTION_DECLINE) {
            return RuntimePolicy.matchesDeclineActionTitle(rawTitle);
        }
        return false;
    }

    @android.annotation.SuppressLint("MissingPermission")
    public static MediaController getActiveController() {
        MyNotificationListener listener = getInstance();
        if (listener == null) return null;
        try {
            MediaSessionManager manager =
                    (MediaSessionManager) listener.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (manager == null) return null;
            ComponentName component = new ComponentName(listener, MyNotificationListener.class);
            List<MediaController> controllers = manager.getActiveSessions(component);
            if (controllers == null || controllers.isEmpty()) return null;
            MediaController bestController = null;
            int bestScore = Integer.MIN_VALUE;
            for (MediaController controller : controllers) {
                if (controller == null) continue;
                PlaybackState state = controller.getPlaybackState();
                int score = playbackPriority(state == null ? PlaybackState.STATE_NONE : state.getState());
                if (bestController == null || score > bestScore) {
                    bestController = controller;
                    bestScore = score;
                }
            }
            return bestController;
        } catch (SecurityException e) {
            Log.w(TAG, "Media session access missing", e);
        } catch (Exception e) {
            Log.w(TAG, "Media session lookup failed", e);
        }
        return null;
    }

    private static int playbackPriority(int state) {
        switch (state) {
            case PlaybackState.STATE_PLAYING:
                return 100;
            case PlaybackState.STATE_BUFFERING:
                return 95;
            case PlaybackState.STATE_FAST_FORWARDING:
            case PlaybackState.STATE_REWINDING:
                return 90;
            case PlaybackState.STATE_CONNECTING:
                return 70;
            case PlaybackState.STATE_PAUSED:
                return 60;
            case PlaybackState.STATE_SKIPPING_TO_NEXT:
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS:
            case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM:
                return 50;
            case PlaybackState.STATE_STOPPED:
                return 20;
            default:
                return 0;
        }
    }
}
