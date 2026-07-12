package com.ridingmode.app;

import android.Manifest;
import android.annotation.SuppressLint;
import androidx.annotation.RequiresApi;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.telephony.PhoneStateListener;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * Subscription-aware call-state monitor.
 *
 * Android's default TelephonyManager only represents the default subscription.
 * This monitor registers one callback per active subscription and emits one
 * aggregate device call state with OFFHOOK > RINGING > IDLE precedence.
 */
final class CallStateMonitor {
    interface Listener {
        void onCallStateChanged(int previousState, int state, int subscriptionId, String incomingNumberHint);
    }

    private static final String TAG = "CallStateMonitor";
    private static final int DEFAULT_SUBSCRIPTION_KEY = Integer.MIN_VALUE;

    private final Context context;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Executor mainExecutor = command -> mainHandler.post(command);
    private final Map<Integer, Integer> subscriptionStates = new HashMap<>();
    private final List<Registration> registrations = new ArrayList<>();
    private SubscriptionManager subscriptionManager;
    private SubscriptionManager.OnSubscriptionsChangedListener subscriptionsChangedListener;
    private Runnable subscriptionRefreshRunnable;
    private boolean subscriptionRefreshPending;

    private int aggregateState = TelephonyManager.CALL_STATE_IDLE;
    private boolean started;

    CallStateMonitor(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    boolean start() {
        stop();
        if (context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        started = true;
        registerSubscriptionChanges();
        boolean registeredAny = rebuildRegistrations();
        if (!registeredAny) {
            stop();
        }
        return registeredAny;
    }

    boolean refresh() {
        if (!started) return start();
        if (aggregateState != TelephonyManager.CALL_STATE_IDLE) return true;
        boolean registeredAny = rebuildRegistrations();
        if (!registeredAny) stop();
        return registeredAny;
    }

    void stop() {
        started = false;
        if (subscriptionRefreshRunnable != null) {
            mainHandler.removeCallbacks(subscriptionRefreshRunnable);
            subscriptionRefreshRunnable = null;
        }
        subscriptionRefreshPending = false;
        unregisterSubscriptionChanges();
        unregisterCallStateCallbacks();
        subscriptionStates.clear();
        aggregateState = TelephonyManager.CALL_STATE_IDLE;
    }

    private boolean rebuildRegistrations() {
        if (!started) return false;
        unregisterCallStateCallbacks();
        subscriptionStates.clear();
        List<Integer> subscriptionIds = getActiveSubscriptionIds();
        if (subscriptionIds.isEmpty()) subscriptionIds.add(DEFAULT_SUBSCRIPTION_KEY);
        boolean registeredAny = false;
        for (int subscriptionId : subscriptionIds) {
            registeredAny |= registerSubscription(subscriptionId);
        }
        return registeredAny;
    }

    private void unregisterCallStateCallbacks() {
        for (Registration registration : new ArrayList<>(registrations)) {
            registration.unregister();
        }
        registrations.clear();
    }

    @SuppressWarnings("deprecation")
    private void registerSubscriptionChanges() {
        subscriptionManager = context.getSystemService(SubscriptionManager.class);
        if (subscriptionManager == null) return;
        subscriptionsChangedListener = new SubscriptionManager.OnSubscriptionsChangedListener() {
            @Override
            public void onSubscriptionsChanged() {
                scheduleSubscriptionRefresh(500L);
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                subscriptionManager.addOnSubscriptionsChangedListener(
                        mainExecutor, subscriptionsChangedListener);
            } else {
                subscriptionManager.addOnSubscriptionsChangedListener(subscriptionsChangedListener);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Subscription-change listener unavailable", e);
            subscriptionsChangedListener = null;
        }
    }

    private void scheduleSubscriptionRefresh(long delayMs) {
        if (!started) return;
        subscriptionRefreshPending = true;
        if (subscriptionRefreshRunnable != null) {
            mainHandler.removeCallbacks(subscriptionRefreshRunnable);
        }
        subscriptionRefreshRunnable = () -> {
            subscriptionRefreshRunnable = null;
            if (!started) {
                subscriptionRefreshPending = false;
                return;
            }
            // Do not poll throughout an active call. Keep one pending refresh
            // and execute it once the aggregate call state returns to IDLE.
            if (aggregateState != TelephonyManager.CALL_STATE_IDLE) return;
            subscriptionRefreshPending = false;
            rebuildRegistrations();
        };
        mainHandler.postDelayed(subscriptionRefreshRunnable, Math.max(0L, delayMs));
    }

    private void unregisterSubscriptionChanges() {
        if (subscriptionManager != null && subscriptionsChangedListener != null) {
            try {
                subscriptionManager.removeOnSubscriptionsChangedListener(subscriptionsChangedListener);
            } catch (RuntimeException e) {
                Log.w(TAG, "Subscription-change listener cleanup failed", e);
            }
        }
        subscriptionsChangedListener = null;
        subscriptionManager = null;
    }

    int getAggregateState() {
        return aggregateState;
    }

    @SuppressLint("MissingPermission")
    private List<Integer> getActiveSubscriptionIds() {
        List<Integer> result = new ArrayList<>();
        try {
            SubscriptionManager manager = context.getSystemService(SubscriptionManager.class);
            if (manager == null) return result;
            List<SubscriptionInfo> infos = manager.getActiveSubscriptionInfoList();
            if (infos == null) return result;
            Set<Integer> seen = new HashSet<>();
            for (SubscriptionInfo info : infos) {
                if (info == null) continue;
                int id = info.getSubscriptionId();
                if (seen.add(id)) result.add(id);
            }
        } catch (SecurityException e) {
            Log.w(TAG, "Active subscriptions unavailable", e);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not enumerate active subscriptions", e);
        }
        return result;
    }

    @SuppressLint({"MissingPermission", "Deprecated"})
    @SuppressWarnings("deprecation") // PhoneStateListener is required only on API 26-30.
    private boolean registerSubscription(int subscriptionId) {
        TelephonyManager base = context.getSystemService(TelephonyManager.class);
        if (base == null) return false;
        TelephonyManager manager = subscriptionId == DEFAULT_SUBSCRIPTION_KEY
                ? base
                : base.createForSubscriptionId(subscriptionId);
        if (manager == null) return false;
        subscriptionStates.put(subscriptionId, TelephonyManager.CALL_STATE_IDLE);

        try {
            if (Build.VERSION.SDK_INT >= 31) {
                ModernCallback callback = new ModernCallback(subscriptionId);
                manager.registerTelephonyCallback(mainExecutor, callback);
                registrations.add(new ModernRegistration(manager, callback));
            } else {
                LegacyCallback callback = new LegacyCallback(subscriptionId);
                manager.listen(callback, PhoneStateListener.LISTEN_CALL_STATE);
                registrations.add(new LegacyRegistration(manager, callback));
            }
            return true;
        } catch (SecurityException e) {
            Log.w(TAG, "Call-state permission unavailable for subscription " + subscriptionId, e);
        } catch (RuntimeException e) {
            Log.w(TAG, "Call-state registration failed for subscription " + subscriptionId, e);
        }
        subscriptionStates.remove(subscriptionId);
        return false;
    }

    private void updateSubscriptionState(int subscriptionId, int state, String incomingNumberHint) {
        if (!started) return;
        if (state != TelephonyManager.CALL_STATE_IDLE
                && state != TelephonyManager.CALL_STATE_RINGING
                && state != TelephonyManager.CALL_STATE_OFFHOOK) {
            return;
        }
        subscriptionStates.put(subscriptionId, state);
        int previous = aggregateState;
        int next = aggregateCallState();
        aggregateState = next;
        if (next != previous && listener != null) {
            listener.onCallStateChanged(previous, next, subscriptionId, incomingNumberHint);
        }
        if (next == TelephonyManager.CALL_STATE_IDLE
                && subscriptionRefreshPending
                && subscriptionRefreshRunnable == null) {
            scheduleSubscriptionRefresh(500L);
        }
    }

    private int aggregateCallState() {
        boolean ringing = false;
        for (int state : subscriptionStates.values()) {
            if (state == TelephonyManager.CALL_STATE_OFFHOOK) {
                return TelephonyManager.CALL_STATE_OFFHOOK;
            }
            if (state == TelephonyManager.CALL_STATE_RINGING) ringing = true;
        }
        return ringing ? TelephonyManager.CALL_STATE_RINGING : TelephonyManager.CALL_STATE_IDLE;
    }

    private interface Registration {
        void unregister();
    }

    @RequiresApi(31)
    private final class ModernCallback extends TelephonyCallback
            implements TelephonyCallback.CallStateListener {
        private final int subscriptionId;

        ModernCallback(int subscriptionId) {
            this.subscriptionId = subscriptionId;
        }

        @Override
        public void onCallStateChanged(int state) {
            updateSubscriptionState(subscriptionId, state, null);
        }
    }

    @SuppressWarnings("deprecation")
    private final class LegacyCallback extends PhoneStateListener {
        private final int subscriptionId;

        LegacyCallback(int subscriptionId) {
            this.subscriptionId = subscriptionId;
        }

        @Override
        public void onCallStateChanged(int state, String phoneNumber) {
            updateSubscriptionState(subscriptionId, state, phoneNumber);
        }
    }

    @RequiresApi(31)
    private static final class ModernRegistration implements Registration {
        private final TelephonyManager manager;
        private final TelephonyCallback callback;

        ModernRegistration(TelephonyManager manager, TelephonyCallback callback) {
            this.manager = manager;
            this.callback = callback;
        }

        @Override
        public void unregister() {
            try {
                manager.unregisterTelephonyCallback(callback);
            } catch (RuntimeException e) {
                Log.w(TAG, "Modern call-state unregister failed", e);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static final class LegacyRegistration implements Registration {
        private final TelephonyManager manager;
        private final PhoneStateListener callback;

        LegacyRegistration(TelephonyManager manager, PhoneStateListener callback) {
            this.manager = manager;
            this.callback = callback;
        }

        @Override
        public void unregister() {
            try {
                manager.listen(callback, PhoneStateListener.LISTEN_NONE);
            } catch (RuntimeException e) {
                Log.w(TAG, "Legacy call-state unregister failed", e);
            }
        }
    }
}
