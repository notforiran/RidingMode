package com.ridingmode.app;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.NetworkSecurityPolicy;
import android.os.Build;
import android.test.ActivityInstrumentationTestCase2;

import java.util.List;

@SuppressWarnings("deprecation")
public final class ProductionSmokeTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public ProductionSmokeTest() {
        super(MainActivity.class);
    }

    public void testMainActivityStarts() {
        Activity activity = getActivity();
        assertNotNull(activity);
        assertFalse(activity.isFinishing());
    }

    public void testManifestSecurityContract() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        PackageManager packageManager = context.getPackageManager();
        String packageName = context.getPackageName();

        ApplicationInfo applicationInfo = packageManager.getApplicationInfo(packageName, 0);
        assertEquals(RidingModeApplication.class.getName(), applicationInfo.className);
        assertEquals(0, applicationInfo.flags & ApplicationInfo.FLAG_ALLOW_BACKUP);
        assertEquals(PackageManager.PERMISSION_DENIED,
                packageManager.checkPermission(Manifest.permission.INTERNET, packageName));
        assertFalse(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted());

        ServiceInfo foregroundService = packageManager.getServiceInfo(
                new ComponentName(context, RidingForegroundService.class), 0);
        assertFalse(foregroundService.exported);
        if (Build.VERSION.SDK_INT >= 28) {
            assertTrue((foregroundService.foregroundServiceType
                    & ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0);
        }

        ServiceInfo notificationListener = packageManager.getServiceInfo(
                new ComponentName(context, MyNotificationListener.class), 0);
        assertTrue(notificationListener.exported);
        assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE",
                notificationListener.permission);
    }

    public void testEncryptedContactRoundTrip() {
        Context context = getInstrumentation().getTargetContext();
        assertTrue(UserPreferences.resetCustomContactStore(context));
        try {
            assertTrue(UserPreferences.upsertCustomContact(
                    context, "Production Test", "+15551234567"));
            List<UserPreferences.CustomContact> contacts =
                    UserPreferences.getCustomContacts(context);
            assertEquals(1, contacts.size());
            assertEquals("Production Test", contacts.get(0).name);
            assertEquals("+15551234567", contacts.get(0).number);
        } finally {
            assertTrue(UserPreferences.resetCustomContactStore(context));
        }
    }

    public void testEncryptedValueRejectsTampering() {
        String plaintext = "production-contact-payload";
        String encrypted = SecureValueStore.encrypt(plaintext);
        assertNotNull(encrypted);
        assertFalse(encrypted.contains(plaintext));
        assertEquals(plaintext, SecureValueStore.decrypt(encrypted));

        int bodyStart = encrypted.lastIndexOf(':') + 1;
        assertTrue(bodyStart > 0 && bodyStart < encrypted.length());
        char original = encrypted.charAt(bodyStart);
        char replacement = original == 'A' ? 'B' : 'A';
        String tampered = encrypted.substring(0, bodyStart)
                + replacement
                + encrypted.substring(bodyStart + 1);
        assertNull(SecureValueStore.decrypt(tampered));
    }
}
