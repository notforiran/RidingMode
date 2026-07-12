package com.ridingmode.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.telephony.PhoneNumberUtils;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public final class UserPreferences {
    private static final String TAG = "UserPreferences";
    private static final String PREFS_NAME = "riding_mode_prefs";
    private static final String KEY_NOTIFICATIONS_ENABLED = "notifications_enabled";
    private static final String KEY_MUTED = "muted";
    private static final String KEY_CUSTOM_CONTACTS = "custom_contacts";
    private static final String KEY_NOTIFICATION_PERMISSION_PROMPTED = "notification_permission_prompted";
    private static final String KEY_NOTIFICATION_ACCESS_PROMPTED = "notification_access_prompted";
    private static final int MAX_CUSTOM_CONTACTS = 50;
    private static final int MAX_CONTACT_NAME_LENGTH = 80;
    private static final Object CONTACT_STORE_LOCK = new Object();

    private UserPreferences() { }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean areNotificationsEnabled(Context context) {
        return readBooleanPreference(context, KEY_NOTIFICATIONS_ENABLED, true);
    }

    public static void setNotificationsEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_NOTIFICATIONS_ENABLED, enabled).apply();
    }

    public static boolean isMuted(Context context) {
        return readBooleanPreference(context, KEY_MUTED, false);
    }

    public static void setMuted(Context context, boolean muted) {
        prefs(context).edit().putBoolean(KEY_MUTED, muted).apply();
    }

    public static boolean hasPromptedNotificationPermission(Context context) {
        return readBooleanPreference(context, KEY_NOTIFICATION_PERMISSION_PROMPTED, false);
    }

    public static void markNotificationPermissionPrompted(Context context) {
        prefs(context).edit().putBoolean(KEY_NOTIFICATION_PERMISSION_PROMPTED, true).apply();
    }

    public static boolean hasPromptedNotificationAccess(Context context) {
        return readBooleanPreference(context, KEY_NOTIFICATION_ACCESS_PROMPTED, false);
    }

    public static void markNotificationAccessPrompted(Context context) {
        prefs(context).edit().putBoolean(KEY_NOTIFICATION_ACCESS_PROMPTED, true).apply();
    }

    public static int getMaxCustomContacts() {
        return MAX_CUSTOM_CONTACTS;
    }

    public static boolean isValidContactName(String value) {
        String sanitized = sanitizeContactName(value);
        return sanitized.length() > 0
                && sanitized.length() <= MAX_CONTACT_NAME_LENGTH
                && normalizeName(sanitized).length() > 0;
    }

    public static String normalizePhoneNumber(String value) {
        if (value == null) return "";
        String normalized = PhoneNumberUtils.normalizeNumber(value);
        return normalized == null ? "" : normalized.trim();
    }

    public static boolean isValidPhoneNumber(String value) {
        return RuntimePolicy.isDialablePhoneNumber(normalizePhoneNumber(value));
    }

    public static List<CustomContact> getCustomContacts(Context context) {
        synchronized (CONTACT_STORE_LOCK) {
            ContactLoadResult result = loadCustomContacts(context);
            return result.success ? result.contacts : new ArrayList<>();
        }
    }

    public static boolean isCustomContactStoreReadable(Context context) {
        synchronized (CONTACT_STORE_LOCK) {
            return loadCustomContacts(context).success;
        }
    }

    @SuppressLint("ApplySharedPref") // Security-sensitive reset needs a committed success result.
    public static boolean resetCustomContactStore(Context context) {
        synchronized (CONTACT_STORE_LOCK) {
            boolean removed = prefs(context).edit().remove(KEY_CUSTOM_CONTACTS).commit();
            if (removed) SecureValueStore.resetKey();
            return removed;
        }
    }

    @SuppressLint("ApplySharedPref") // Plaintext migration must be durable before data is exposed.
    private static ContactLoadResult loadCustomContacts(Context context) {
        List<CustomContact> output = new ArrayList<>();
        SharedPreferences preferences = prefs(context);
        final String stored;
        try {
            stored = preferences.getString(KEY_CUSTOM_CONTACTS, null);
        } catch (ClassCastException e) {
            Log.w(TAG, "Priority contact preference has an invalid type; preserving stored data", e);
            return new ContactLoadResult(output, false);
        }
        String raw = stored == null ? "[]" : stored;

        if (SecureValueStore.isEncrypted(stored)) {
            raw = SecureValueStore.decrypt(stored);
            if (raw == null) {
                Log.w(TAG, "Encrypted priority contacts could not be decrypted; preserving stored data");
                return new ContactLoadResult(output, false);
            }
        }

        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length() && output.size() < MAX_CUSTOM_CONTACTS; i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                String name = sanitizeContactName(item.optString("name", ""));
                String number = normalizePhoneNumber(item.optString("number", ""));
                if (!isValidContactName(name) || !isValidPhoneNumber(number)) continue;
                output.add(new CustomContact(name, number));
            }
        } catch (Exception e) {
            Log.w(TAG, "Priority contact data is malformed; preserving stored data", e);
            return new ContactLoadResult(output, false);
        }

        if (stored != null && !SecureValueStore.isEncrypted(stored)) {
            String encrypted = SecureValueStore.encrypt(raw);
            if (encrypted == null || !preferences.edit().putString(KEY_CUSTOM_CONTACTS, encrypted).commit()) {
                Log.w(TAG, "Priority contact migration could not be committed; refusing plaintext use");
                return new ContactLoadResult(new ArrayList<>(), false);
            }
        }
        return new ContactLoadResult(output, true);
    }

    @SuppressLint("ApplySharedPref") // Callers require an atomic, synchronous persistence result.
    private static boolean persistCustomContactsLocked(Context context, List<CustomContact> contacts) {
        if (contacts == null || contacts.size() > MAX_CUSTOM_CONTACTS) return false;
        List<CustomContact> sanitizedContacts = new ArrayList<>();
        for (CustomContact contact : contacts) {
            if (contact == null) return false;
            String name = sanitizeContactName(contact.name);
            String number = normalizePhoneNumber(contact.number);
            if (!isValidContactName(name) || !isValidPhoneNumber(number)) return false;
            sanitizedContacts.add(new CustomContact(name, number));
        }
        String encoded = encodeContacts(sanitizedContacts);
        if (encoded == null) return false;
        String encrypted = SecureValueStore.encrypt(encoded);
        if (encrypted == null) return false;
        return prefs(context).edit().putString(KEY_CUSTOM_CONTACTS, encrypted).commit();
    }

    public static boolean upsertCustomContact(Context context, String name, String number) {
        synchronized (CONTACT_STORE_LOCK) {
            String sanitizedName = sanitizeContactName(name);
            String normalizedNumber = normalizePhoneNumber(number);
            if (!isValidContactName(sanitizedName) || !isValidPhoneNumber(normalizedNumber)) return false;

            ContactLoadResult loaded = loadCustomContacts(context);
            if (!loaded.success) return false;
            List<CustomContact> contacts = loaded.contacts;
            String normalizedName = normalizeName(sanitizedName);
            boolean replaced = false;
            for (int i = 0; i < contacts.size(); i++) {
                CustomContact current = contacts.get(i);
                if (normalizeName(current.name).equals(normalizedName)) {
                    contacts.set(i, new CustomContact(sanitizedName, normalizedNumber));
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                if (contacts.size() >= MAX_CUSTOM_CONTACTS) return false;
                contacts.add(0, new CustomContact(sanitizedName, normalizedNumber));
            }
            return persistCustomContactsLocked(context, contacts);
        }
    }

    public static boolean removeCustomContact(Context context, int index) {
        synchronized (CONTACT_STORE_LOCK) {
            ContactLoadResult loaded = loadCustomContacts(context);
            if (!loaded.success) return false;
            List<CustomContact> contacts = loaded.contacts;
            if (index < 0 || index >= contacts.size()) return false;
            contacts.remove(index);
            return persistCustomContactsLocked(context, contacts);
        }
    }

    public static String normalizeName(String value) {
        return RuntimePolicy.normalizeContactName(value);
    }

    private static boolean readBooleanPreference(Context context, String key, boolean defaultValue) {
        try {
            return prefs(context).getBoolean(key, defaultValue);
        } catch (ClassCastException e) {
            Log.w(TAG, "Boolean preference has an invalid type: " + key, e);
            return defaultValue;
        }
    }


    private static String sanitizeContactName(String value) {
        if (value == null) return "";
        return value.replaceAll("[\\p{Cntrl}\\p{Cf}]", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static String encodeContacts(List<CustomContact> contacts) {
        JSONArray array = new JSONArray();
        for (CustomContact contact : contacts) {
            JSONObject object = new JSONObject();
            try {
                object.put("name", contact.name);
                object.put("number", contact.number);
                array.put(object);
            } catch (Exception e) {
                Log.w(TAG, "Could not encode priority contact", e);
                return null;
            }
        }
        return array.toString();
    }

    private static final class ContactLoadResult {
        final List<CustomContact> contacts;
        final boolean success;

        ContactLoadResult(List<CustomContact> contacts, boolean success) {
            this.contacts = contacts;
            this.success = success;
        }
    }

    public static final class CustomContact {
        public final String name;
        public final String number;

        public CustomContact(String name, String number) {
            this.name = name == null ? "" : name.trim();
            this.number = number == null ? "" : number.trim();
        }
    }
}
