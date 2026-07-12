package com.ridingmode.app;

import android.Manifest;
import android.app.Activity;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final String TAG = "RidingModeActivity";
    private static final int REQUEST_MICROPHONE_PERMISSION = 7001;
    private static final int REQUEST_NOTIFICATION_PERMISSION = 7002;
    private static final int REQUEST_CALL_PERMISSIONS = 7003;
    private static final int REQUEST_PICK_PHONE_NUMBER = 7004;
    private static final String PERMISSION_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS";
    private static final String STATE_PENDING_NOTIFICATION_SETTINGS = "pending_notification_settings";

    private Button engineButton;
    private Button contactsButton;
    private Button commandsButton;
    private Button importContactButton;
    private Button enableCallControlsButton;
    private TextView engineStatus;
    private TextView engineSymbol;
    private View contactsDrawer;
    private View commandsDrawer;
    private EditText inputContactName;
    private EditText inputContactNumber;
    private LinearLayout contactsListContainer;
    private TextView commandsText;
    private MediaPlayer mediaPlayer;
    private Runnable engineStopRunnable;
    private Runnable serviceTransitionTimeoutRunnable;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private boolean pendingStartAfterNotificationSettings;
    private boolean microphoneDisclosureShownThisSession;
    private boolean serviceStateReceiverRegistered;
    private boolean debugRecoveryMode;
    private int contactsDrawerAnimationGeneration;
    private int commandsDrawerAnimationGeneration;
    private final BroadcastReceiver serviceStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !RidingForegroundService.ACTION_STATE_CHANGED.equals(intent.getAction())) return;
            cancelServiceTransitionTimeout();
            setEngineOnVisuals(RidingForegroundService.isRiding());
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        String previousDebugCrash = DebugCrashStore.read(this);
        debugRecoveryMode = previousDebugCrash != null && !previousDebugCrash.trim().isEmpty();
        applyApprovedFullScreenDesignSafely();
        if (savedInstanceState != null) {
            pendingStartAfterNotificationSettings = savedInstanceState.getBoolean(STATE_PENDING_NOTIFICATION_SETTINGS, false);
        }

        engineButton = findViewById(R.id.engine_button);
        contactsButton = findViewById(R.id.contacts_button);
        commandsButton = findViewById(R.id.commands_button);
        importContactButton = findViewById(R.id.btn_import_contact);
        enableCallControlsButton = findViewById(R.id.btn_enable_call_controls);
        engineStatus = findViewById(R.id.engine_status);
        engineSymbol = findViewById(R.id.engine_symbol);
        contactsDrawer = findViewById(R.id.contacts_drawer);
        commandsDrawer = findViewById(R.id.commands_drawer);
        inputContactName = findViewById(R.id.input_contact_name);
        inputContactNumber = findViewById(R.id.input_contact_number);
        contactsListContainer = findViewById(R.id.contacts_list_container);
        commandsText = findViewById(R.id.commands_text);

        if (commandsText != null) commandsText.setText(R.string.commands_preview);
        if (inputContactName != null) inputContactName.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        if (inputContactNumber != null) inputContactNumber.setInputType(InputType.TYPE_CLASS_PHONE);

        View.OnClickListener engineClickListener = v -> {
            if (!RidingForegroundService.isRiding()) ensureReadyAndStart();
            else stopRidingMode();
        };
        if (engineButton != null) engineButton.setOnClickListener(engineClickListener);
        if (commandsButton != null) commandsButton.setOnClickListener(v -> toggleDrawer(commandsDrawer, true));
        if (contactsButton != null) contactsButton.setOnClickListener(v -> toggleDrawer(contactsDrawer, false));

        View closeCommands = findViewById(R.id.close_commands);
        View closeContacts = findViewById(R.id.close_contacts);
        View addContact = findViewById(R.id.btn_add_contact);
        View privacyPolicy = findViewById(R.id.privacy_policy_button);
        if (closeCommands != null) closeCommands.setOnClickListener(v -> hideDrawer(commandsDrawer, true));
        if (closeContacts != null) closeContacts.setOnClickListener(v -> hideDrawer(contactsDrawer, false));
        if (addContact != null) addContact.setOnClickListener(v -> savePriorityContact());
        if (importContactButton != null) importContactButton.setOnClickListener(v -> launchPhoneNumberPicker());
        if (enableCallControlsButton != null) enableCallControlsButton.setOnClickListener(v -> showCallPermissionsDisclosure());
        if (privacyPolicy != null) privacyPolicy.setOnClickListener(v -> showPrivacyPolicy());

        runStartupStep("service state", this::syncUiWithService);
        runStartupStep("contacts", this::refreshContactList);
        runStartupStep("call controls", this::updateCallControlsButton);
        if (debugRecoveryMode) {
            final String crashReport = previousDebugCrash;
            uiHandler.post(() -> showDebugCrashReport(crashReport));
        }
    }

    private void applyApprovedFullScreenDesignSafely() {
        try {
            applyApprovedFullScreenDesign();
        } catch (RuntimeException | LinkageError e) {
            // Full-screen chrome is cosmetic. A vendor-specific Window/Insets failure
            // must never prevent the main activity from opening.
            Log.w(TAG, "Full-screen configuration unavailable; continuing normally", e);
        }
    }

    @SuppressLint("Deprecated") // Legacy immersive flags remain required on API 26-29.
    @SuppressWarnings("deprecation")
    private void applyApprovedFullScreenDesign() {
        Window window = getWindow();
        if (window == null) return;

        // Android 15 enforces edge-to-edge for targetSdk 35+. Do not call the
        // deprecated system-bar color APIs there; only request transient bars.
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
            return;
        }

        window.setStatusBarColor(0xFF262B31);
        window.setNavigationBarColor(0xFF262B31);
        window.setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        window.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private void runStartupStep(String name, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException | LinkageError e) {
            // Non-critical platform integrations must fail closed without taking
            // down the launcher activity on vendor Android builds.
            Log.e(TAG, "Startup step failed: " + name, e);
        }
    }

    @Override
    @SuppressLint("UnspecifiedRegisterReceiverFlag") // API 26-32 branch is protected by a signature permission.
    protected void onStart() {
        super.onStart();
        if (!debugRecoveryMode) registerServiceStateReceiverSafely();
        runStartupStep("service state resume", this::syncUiWithService);
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private void registerServiceStateReceiverSafely() {
        if (serviceStateReceiverRegistered) return;
        IntentFilter filter = new IntentFilter(RidingForegroundService.ACTION_STATE_CHANGED);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(serviceStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(
                        serviceStateReceiver,
                        filter,
                        RidingForegroundService.INTERNAL_STATE_PERMISSION,
                        null);
            }
            serviceStateReceiverRegistered = true;
        } catch (RuntimeException | LinkageError e) {
            // UI state can still be synchronized directly; a dynamic receiver
            // registration failure is not fatal to the application.
            serviceStateReceiverRegistered = false;
            Log.e(TAG, "Could not register internal state receiver", e);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyApprovedFullScreenDesignSafely();
        runStartupStep("service state refresh", this::syncUiWithService);
        runStartupStep("contacts refresh", this::refreshContactList);
        runStartupStep("call controls refresh", this::updateCallControlsButton);
        if (RidingForegroundService.isRiding()) {
            runStartupStep("running call controls", this::refreshRunningCallControls);
        }
        if (pendingStartAfterNotificationSettings) {
            pendingStartAfterNotificationSettings = false;
            if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                if (!isNotificationServiceEnabled()) {
                    Toast.makeText(this, R.string.notification_access_off_fallback, Toast.LENGTH_LONG).show();
                }
                startRidingMode();
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putBoolean(STATE_PENDING_NOTIFICATION_SETTINGS, pendingStartAfterNotificationSettings);
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onStop() {
        if (serviceStateReceiverRegistered) {
            try {
                unregisterReceiver(serviceStateReceiver);
            } catch (RuntimeException e) {
                Log.w(TAG, "Internal state receiver was already unavailable", e);
            } finally {
                serviceStateReceiverRegistered = false;
            }
        }
        super.onStop();
    }

    private void ensureReadyAndStart() {
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            showMicrophoneDisclosure();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && !hasPermission(PERMISSION_POST_NOTIFICATIONS)
                && !UserPreferences.hasPromptedNotificationPermission(this)) {
            showNotificationPermissionDisclosure();
            return;
        }
        continueStartFlow();
    }


    private void showDebugCrashReport(String report) {
        if (!DebugCrashStore.isDebuggable(this) || report == null || isFinishing()) return;
        String visibleReport = report.length() > 12000 ? report.substring(0, 12000) : report;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.debug_crash_title)
                .setMessage(visibleReport)
                .setPositiveButton(R.string.copy_report, null)
                .setNeutralButton(R.string.retry_normal_startup, null)
                .setNegativeButton(R.string.close, null)
                .create();
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                ClipboardManager clipboard =
                        (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (clipboard != null) {
                    clipboard.setPrimaryClip(ClipData.newPlainText("RidingMode crash report", report));
                    Toast.makeText(this, R.string.report_copied, Toast.LENGTH_SHORT).show();
                }
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                DebugCrashStore.clear(this);
                debugRecoveryMode = false;
                dialog.dismiss();
                recreate();
            });
        });
        dialog.show();
    }

    private void showPrivacyPolicy() {
        String message = getString(
                R.string.privacy_policy_in_app,
                getString(R.string.privacy_developer_name),
                getString(R.string.privacy_support_email),
                getString(R.string.privacy_policy_url));
        new AlertDialog.Builder(this)
                .setTitle(R.string.privacy_policy_title)
                .setMessage(message)
                .setPositiveButton(R.string.close, null)
                .show();
    }

    private void showMicrophoneDisclosure() {
        if (microphoneDisclosureShownThisSession) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_MICROPHONE_PERMISSION);
            return;
        }
        microphoneDisclosureShownThisSession = true;
        new AlertDialog.Builder(this)
                .setTitle(R.string.microphone_disclosure_title)
                .setMessage(R.string.microphone_disclosure_message)
                .setPositiveButton(R.string.continue_action, (dialog, which) ->
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_MICROPHONE_PERMISSION))
                .setNegativeButton(R.string.not_now, null)
                .show();
    }

    private void showNotificationPermissionDisclosure() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.notification_permission_title)
                .setMessage(R.string.notification_permission_message)
                .setPositiveButton(R.string.continue_action, (dialog, which) -> {
                    UserPreferences.markNotificationPermissionPrompted(MainActivity.this);
                    requestPermissions(
                            new String[]{PERMISSION_POST_NOTIFICATIONS},
                            REQUEST_NOTIFICATION_PERMISSION);
                })
                .setNegativeButton(R.string.skip_action, (dialog, which) -> {
                    UserPreferences.markNotificationPermissionPrompted(MainActivity.this);
                    continueStartFlow();
                })
                .show();
    }

    private void showCallPermissionsDisclosure() {
        if (!isTelephonyAvailable()) {
            Toast.makeText(this, R.string.call_features_unavailable, Toast.LENGTH_LONG).show();
            return;
        }
        List<String> missing = getMissingCallPermissions();
        if (missing.isEmpty()) {
            Toast.makeText(this, R.string.call_controls_already_enabled, Toast.LENGTH_SHORT).show();
            updateCallControlsButton();
            return;
        }
        final String[] permissions = missing.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle(R.string.call_permissions_title)
                .setMessage(R.string.call_permissions_message)
                .setPositiveButton(R.string.continue_action, (dialog, which) ->
                        requestPermissions(permissions, REQUEST_CALL_PERMISSIONS))
                .setNegativeButton(R.string.not_now, null)
                .show();
    }

    private List<String> getMissingCallPermissions() {
        List<String> permissions = new ArrayList<>();
        if (!isTelephonyAvailable()) return permissions;
        addIfMissing(permissions, Manifest.permission.CALL_PHONE);
        addIfMissing(permissions, Manifest.permission.READ_PHONE_STATE);
        addIfMissing(permissions, Manifest.permission.ANSWER_PHONE_CALLS);
        return permissions;
    }

    private boolean isTelephonyAvailable() {
        return getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEPHONY);
    }

    private void addIfMissing(List<String> permissions, String permission) {
        if (!hasPermission(permission)) permissions.add(permission);
    }

    private void updateCallControlsButton() {
        if (enableCallControlsButton == null) return;
        if (!isTelephonyAvailable()) {
            enableCallControlsButton.setEnabled(false);
            enableCallControlsButton.setText(R.string.call_features_unavailable_short);
            enableCallControlsButton.setContentDescription(getString(R.string.call_features_unavailable));
            return;
        }
        boolean enabled = getMissingCallPermissions().isEmpty();
        enableCallControlsButton.setEnabled(true);
        enableCallControlsButton.setText(enabled
                ? R.string.call_controls_enabled
                : R.string.enable_call_controls);
        enableCallControlsButton.setContentDescription(getString(enabled
                ? R.string.call_controls_enabled_description
                : R.string.enable_call_controls_description));
    }

    private boolean hasPermission(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void continueStartFlow() {
        if (!isNotificationServiceEnabled() && !UserPreferences.hasPromptedNotificationAccess(this)) {
            showNotificationAccessDisclosure();
            return;
        }
        startRidingMode();
    }

    private void showNotificationAccessDisclosure() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.notification_access_title)
                .setMessage(R.string.notification_access_message)
                .setCancelable(false)
                .setPositiveButton(R.string.open_settings, (dialog, which) -> {
                    UserPreferences.markNotificationAccessPrompted(MainActivity.this);
                    pendingStartAfterNotificationSettings = true;
                    if (openNotificationSettingsSafely()) return;
                    pendingStartAfterNotificationSettings = false;
                    startRidingMode();
                })
                .setNegativeButton(R.string.not_now, (dialog, which) -> {
                    UserPreferences.markNotificationAccessPrompted(MainActivity.this);
                    startRidingMode();
                })
                .show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MICROPHONE_PERMISSION) {
            if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
                if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                    showMicrophonePermissionSettingsDialog();
                } else {
                    Toast.makeText(this, R.string.microphone_permission_required, Toast.LENGTH_LONG).show();
                }
                return;
            }
            ensureReadyAndStart();
            return;
        }
        if (requestCode == REQUEST_NOTIFICATION_PERMISSION) {
            UserPreferences.markNotificationPermissionPrompted(this);
            if (!hasPermission(PERMISSION_POST_NOTIFICATIONS)) {
                Toast.makeText(this, R.string.notification_permission_denied, Toast.LENGTH_LONG).show();
            }
            continueStartFlow();
            return;
        }
        if (requestCode == REQUEST_CALL_PERMISSIONS) {
            updateCallControlsButton();
            if (getMissingCallPermissions().isEmpty()) {
                refreshRunningCallControls();
                Toast.makeText(this, R.string.call_controls_enabled_confirmation, Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, R.string.call_permissions_denied, Toast.LENGTH_LONG).show();
            }
        }
    }

    private void showMicrophonePermissionSettingsDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.microphone_permission_blocked_title)
                .setMessage(R.string.microphone_permission_blocked_message)
                .setPositiveButton(R.string.open_settings, (dialog, which) -> openAppSettingsSafely())
                .setNegativeButton(R.string.not_now, null)
                .show();
    }

    private void launchPhoneNumberPicker() {
        Intent intent = new Intent(Intent.ACTION_PICK);
        intent.setType(ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            // Direct launch is authoritative. resolveActivity() can return null on
            // Android 11+ when package visibility is restricted even though a
            // compatible system picker is available.
            startActivityForResult(intent, REQUEST_PICK_PHONE_NUMBER);
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "Phone-number picker not found", e);
            Toast.makeText(this, R.string.contact_picker_unavailable, Toast.LENGTH_LONG).show();
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not open phone-number picker", e);
            Toast.makeText(this, R.string.contact_picker_unavailable, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK_PHONE_NUMBER || resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null || !"content".equalsIgnoreCase(uri.getScheme())) {
            Toast.makeText(this, R.string.contact_import_failed, Toast.LENGTH_LONG).show();
            return;
        }
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(
                    uri,
                    new String[]{
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER
                    },
                    null,
                    null,
                    null);
            if (cursor == null || !cursor.moveToFirst()) {
                Toast.makeText(this, R.string.contact_import_failed, Toast.LENGTH_LONG).show();
                return;
            }
            int nameIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
            int numberIndex = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
            if (nameIndex < 0 || numberIndex < 0) {
                Toast.makeText(this, R.string.contact_import_failed, Toast.LENGTH_LONG).show();
                return;
            }
            String name = cursor.getString(nameIndex);
            String number = cursor.getString(numberIndex);
            if (!UserPreferences.isValidContactName(name) || !UserPreferences.isValidPhoneNumber(number)) {
                Toast.makeText(this, R.string.contact_import_invalid, Toast.LENGTH_LONG).show();
                return;
            }
            List<UserPreferences.CustomContact> existingContacts =
                    UserPreferences.getCustomContacts(this);
            String normalizedName = UserPreferences.normalizeName(name);
            boolean replacesExisting = false;
            for (UserPreferences.CustomContact contact : existingContacts) {
                if (UserPreferences.normalizeName(contact.name).equals(normalizedName)) {
                    replacesExisting = true;
                    break;
                }
            }
            if (!replacesExisting
                    && existingContacts.size() >= UserPreferences.getMaxCustomContacts()) {
                Toast.makeText(this, R.string.contact_limit_reached, Toast.LENGTH_LONG).show();
                return;
            }
            if (!UserPreferences.upsertCustomContact(this, name, number)) {
                if (!UserPreferences.isCustomContactStoreReadable(this)) {
                    showContactStoreRecoveryDialog();
                } else {
                    Toast.makeText(this, R.string.contact_secure_save_failed, Toast.LENGTH_LONG).show();
                }
                return;
            }
            if (inputContactName != null && inputContactName.getText() != null) inputContactName.getText().clear();
            if (inputContactNumber != null && inputContactNumber.getText() != null) inputContactNumber.getText().clear();
            refreshContactList();
            Toast.makeText(this, R.string.contact_imported, Toast.LENGTH_SHORT).show();
        } catch (SecurityException e) {
            Log.w(TAG, "Temporary contact access was unavailable", e);
            Toast.makeText(this, R.string.contact_import_failed, Toast.LENGTH_LONG).show();
        } catch (RuntimeException e) {
            Log.w(TAG, "Contact import failed", e);
            Toast.makeText(this, R.string.contact_import_failed, Toast.LENGTH_LONG).show();
        } finally {
            if (cursor != null) cursor.close();
        }
    }

    private void openAppSettingsSafely() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.fromParts("package", getPackageName(), null));
            startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "Application settings screen not found", e);
            Toast.makeText(this, R.string.app_settings_unavailable, Toast.LENGTH_LONG).show();
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not open application settings", e);
            Toast.makeText(this, R.string.app_settings_unavailable, Toast.LENGTH_LONG).show();
        }
    }

    private boolean openNotificationSettingsSafely() {
        try {
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            return true;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "Notification access settings not found", e);
            Toast.makeText(this, R.string.notification_access_settings_missing, Toast.LENGTH_LONG).show();
            return false;
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not open notification access settings", e);
            Toast.makeText(this, R.string.notification_access_settings_unavailable, Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private boolean isNotificationServiceEnabled() {
        try {
            String flat = Settings.Secure.getString(
                    getContentResolver(), "enabled_notification_listeners");
            if (flat == null || flat.trim().isEmpty()) return false;
            ComponentName expected = new ComponentName(this, MyNotificationListener.class);
            for (String item : flat.split(":")) {
                ComponentName enabled = ComponentName.unflattenFromString(item);
                if (expected.equals(enabled)) return true;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read notification-listener state", e);
        }
        return false;
    }

    private void refreshRunningCallControls() {
        if (!RidingForegroundService.isRiding()) return;
        Intent intent = new Intent(this, RidingForegroundService.class);
        intent.setAction(RidingForegroundService.ACTION_REFRESH_CALL_CONTROLS);
        try {
            startService(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not refresh call controls", e);
        }
    }

    private void startRidingMode() {
        setEngineTransitionVisuals(true);
        Intent intent = new Intent(this, RidingForegroundService.class);
        intent.setAction(RidingForegroundService.ACTION_START);
        try {
            startForegroundService(intent);
            scheduleServiceTransitionTimeout();
            playEngineSound();
        } catch (RuntimeException e) {
            Log.e(TAG, getString(R.string.ride_mode_start_failed), e);
            setEngineOnVisuals(false);
            Toast.makeText(this, R.string.ride_mode_start_failed, Toast.LENGTH_LONG).show();
        }
    }

    private void stopRidingMode() {
        setEngineTransitionVisuals(false);
        Intent intent = new Intent(this, RidingForegroundService.class);
        intent.setAction(RidingForegroundService.ACTION_STOP);
        try {
            startService(intent);
            scheduleServiceTransitionTimeout();
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not request Ride mode stop", e);
            syncUiWithService();
        }
    }

    private void syncUiWithService() {
        cancelServiceTransitionTimeout();
        setEngineOnVisuals(RidingForegroundService.isRiding());
    }

    private void scheduleServiceTransitionTimeout() {
        cancelServiceTransitionTimeout();
        serviceTransitionTimeoutRunnable = this::syncUiWithService;
        uiHandler.postDelayed(serviceTransitionTimeoutRunnable, 6000L);
    }

    private void cancelServiceTransitionTimeout() {
        if (serviceTransitionTimeoutRunnable != null) {
            uiHandler.removeCallbacks(serviceTransitionTimeoutRunnable);
            serviceTransitionTimeoutRunnable = null;
        }
    }

    private void setEngineTransitionVisuals(boolean starting) {
        int color = starting ? 0xFF6BFFAF : 0xFFFF5F75;
        if (engineButton != null) {
            engineButton.setBackgroundResource(starting ? R.drawable.bg_engine_button_on : R.drawable.bg_engine_button_off);
            engineButton.setContentDescription(getString(starting ? R.string.engine_starting_description : R.string.engine_stopping_description));
        }
        if (engineStatus != null) {
            engineStatus.setText(starting ? R.string.engine_starting : R.string.engine_stopping);
            engineStatus.setTextColor(color);
        }
        if (engineSymbol != null) engineSymbol.setTextColor(color);
        setEngineControlsEnabled(false);
    }

    private void setEngineOnVisuals(boolean isOn) {
        int color = isOn ? 0xFF6BFFAF : 0xFFFF5F75;
        if (engineButton != null) {
            engineButton.setBackgroundResource(isOn ? R.drawable.bg_engine_button_on : R.drawable.bg_engine_button_off);
            engineButton.setContentDescription(getString(isOn ? R.string.engine_stop_description : R.string.engine_start_description));
        }
        if (engineStatus != null) {
            engineStatus.setText(isOn ? R.string.engine_on : R.string.engine_off);
            engineStatus.setTextColor(color);
        }
        if (engineSymbol != null) engineSymbol.setTextColor(color);
        setEngineControlsEnabled(true);
    }

    private void setEngineControlsEnabled(boolean enabled) {
        if (engineButton != null) engineButton.setEnabled(enabled);
    }

    private void playEngineSound() {
        if (UserPreferences.isMuted(this)) return;
        try {
            if (engineStopRunnable != null) {
                uiHandler.removeCallbacks(engineStopRunnable);
                engineStopRunnable = null;
            }
            if (mediaPlayer != null) {
                mediaPlayer.release();
                mediaPlayer = null;
            }
            MediaPlayer player = MediaPlayer.create(this, R.raw.engine_start);
            mediaPlayer = player;
            if (player != null) {
                player.setOnCompletionListener(this::releaseEnginePlayer);
                player.setOnErrorListener((mp, what, extra) -> {
                    releaseEnginePlayer(mp);
                    return true;
                });
                player.start();
                engineStopRunnable = () -> releaseEnginePlayer(player);
                uiHandler.postDelayed(engineStopRunnable, 1800L);
            }
        } catch (Exception ignored) { }
    }

    private void releaseEnginePlayer(MediaPlayer player) {
        if (player == null || mediaPlayer != player) return;
        if (engineStopRunnable != null) {
            uiHandler.removeCallbacks(engineStopRunnable);
            engineStopRunnable = null;
        }
        try {
            if (player.isPlaying()) player.stop();
        } catch (Exception ignored) { }
        try { player.release(); } catch (Exception ignored) { }
        mediaPlayer = null;
    }

    private void toggleDrawer(View drawer, boolean fromRight) {
        if (drawer == null) return;
        if (drawer.getVisibility() == View.VISIBLE) hideDrawer(drawer, fromRight);
        else showDrawer(drawer, fromRight);
    }

    private void showDrawer(View drawer, boolean fromRight) {
        if (drawer == null) return;
        hideDrawer(fromRight ? contactsDrawer : commandsDrawer, !fromRight);
        incrementDrawerAnimationGeneration(drawer);
        drawer.animate().cancel();
        drawer.setVisibility(View.VISIBLE);
        if (drawer == contactsDrawer) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        drawer.animate().translationX(0f).setDuration(220).start();
    }

    private void hideDrawer(View drawer, boolean fromRight) {
        if (drawer == null || drawer.getVisibility() != View.VISIBLE) return;
        final int generation = incrementDrawerAnimationGeneration(drawer);
        drawer.animate().cancel();
        float target = fromRight ? drawer.getWidth() : -drawer.getWidth();
        if (target == 0f) target = fromRight ? 320f : -320f;
        drawer.animate().translationX(target).setDuration(200).withEndAction(() -> {
            if (!isCurrentDrawerAnimationGeneration(drawer, generation)) return;
            drawer.setVisibility(View.GONE);
            if (drawer == contactsDrawer) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }).start();
    }

    private int incrementDrawerAnimationGeneration(View drawer) {
        if (drawer == contactsDrawer) return ++contactsDrawerAnimationGeneration;
        return ++commandsDrawerAnimationGeneration;
    }

    private boolean isCurrentDrawerAnimationGeneration(View drawer, int generation) {
        return drawer == contactsDrawer
                ? generation == contactsDrawerAnimationGeneration
                : generation == commandsDrawerAnimationGeneration;
    }

    private void savePriorityContact() {
        if (inputContactName == null || inputContactNumber == null) return;
        String name = inputContactName.getText() == null ? "" : inputContactName.getText().toString().trim();
        String number = inputContactNumber.getText() == null ? "" : inputContactNumber.getText().toString().trim();
        if (name.length() == 0 || number.length() == 0) {
            Toast.makeText(this, R.string.contact_fields_required, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!UserPreferences.isValidContactName(name)) {
            Toast.makeText(this, R.string.contact_name_invalid, Toast.LENGTH_SHORT).show();
            return;
        }
        String normalizedNumber = UserPreferences.normalizePhoneNumber(number);
        if (!UserPreferences.isValidPhoneNumber(normalizedNumber)) {
            Toast.makeText(this, R.string.phone_number_invalid, Toast.LENGTH_SHORT).show();
            return;
        }
        List<UserPreferences.CustomContact> existingContacts = UserPreferences.getCustomContacts(this);
        String normalizedName = UserPreferences.normalizeName(name);
        boolean replacesExisting = false;
        for (UserPreferences.CustomContact contact : existingContacts) {
            if (UserPreferences.normalizeName(contact.name).equals(normalizedName)) {
                replacesExisting = true;
                break;
            }
        }
        if (!replacesExisting && existingContacts.size() >= UserPreferences.getMaxCustomContacts()) {
            Toast.makeText(this, R.string.contact_limit_reached, Toast.LENGTH_LONG).show();
            return;
        }
        if (!UserPreferences.upsertCustomContact(this, name, normalizedNumber)) {
            if (!UserPreferences.isCustomContactStoreReadable(this)) {
                showContactStoreRecoveryDialog();
            } else {
                Toast.makeText(this, R.string.contact_secure_save_failed, Toast.LENGTH_LONG).show();
            }
            return;
        }
        if (inputContactName.getText() != null) inputContactName.getText().clear();
        if (inputContactNumber.getText() != null) inputContactNumber.getText().clear();
        refreshContactList();
        Toast.makeText(this, R.string.contact_saved, Toast.LENGTH_SHORT).show();
    }

    private void refreshContactList() {
        if (contactsListContainer == null) return;
        contactsListContainer.removeAllViews();
        if (!UserPreferences.isCustomContactStoreReadable(this)) {
            showContactStoreUnavailableState();
            return;
        }
        List<UserPreferences.CustomContact> contacts = UserPreferences.getCustomContacts(this);
        if (contacts.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.no_priority_contacts);
            empty.setTextColor(0xFFA6ADB7);
            empty.setTextSize(13f);
            contactsListContainer.addView(empty);
            return;
        }
        for (int i = 0; i < contacts.size(); i++) {
            final int index = i;
            UserPreferences.CustomContact contact = contacts.get(i);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(12), dp(12), dp(12));
            LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowParams.bottomMargin = dp(10);
            row.setLayoutParams(rowParams);
            row.setBackgroundResource(R.drawable.bg_panel);

            LinearLayout textWrap = new LinearLayout(this);
            textWrap.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textWrapParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            textWrap.setLayoutParams(textWrapParams);

            TextView name = new TextView(this);
            name.setText(contact.name);
            name.setTextColor(0xFFF7F8FA);
            name.setTextSize(16f);
            name.setTypeface(null, android.graphics.Typeface.BOLD);

            TextView number = new TextView(this);
            number.setText(contact.number);
            number.setTextColor(0xFFCBD0D7);
            number.setTextSize(13f);

            textWrap.addView(name);
            textWrap.addView(number);

            Button remove = new Button(this);
            remove.setText(R.string.remove_contact);
            remove.setContentDescription(getString(R.string.remove_contact_description, contact.name));
            remove.setTextSize(12f);
            remove.setMinHeight(dp(48));
            remove.setMinWidth(dp(72));
            remove.setTextColor(0xFFF7F8FA);
            remove.setBackgroundResource(R.drawable.bg_small_button);
            remove.setOnClickListener(v -> {
                if (UserPreferences.removeCustomContact(MainActivity.this, index)) {
                    refreshContactList();
                } else if (!UserPreferences.isCustomContactStoreReadable(MainActivity.this)) {
                    showContactStoreRecoveryDialog();
                } else {
                    Toast.makeText(MainActivity.this, R.string.contact_secure_remove_failed, Toast.LENGTH_LONG).show();
                }
            });

            row.addView(textWrap);
            row.addView(remove);
            contactsListContainer.addView(row);
        }
    }

    private void showContactStoreUnavailableState() {
        if (contactsListContainer == null) return;
        TextView message = new TextView(this);
        message.setText(R.string.contact_store_unavailable);
        message.setTextColor(0xFFFFB4BE);
        message.setTextSize(13f);
        contactsListContainer.addView(message);

        Button reset = new Button(this);
        reset.setText(R.string.reset_local_contacts);
        reset.setAllCaps(false);
        reset.setTextColor(0xFFF7F8FA);
        reset.setBackgroundResource(R.drawable.bg_small_button);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        params.topMargin = dp(12);
        reset.setLayoutParams(params);
        reset.setOnClickListener(v -> showContactStoreRecoveryDialog());
        contactsListContainer.addView(reset);
    }

    private void showContactStoreRecoveryDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.reset_local_contacts_title)
                .setMessage(R.string.reset_local_contacts_message)
                .setPositiveButton(R.string.reset_action, (dialog, which) -> {
                    if (UserPreferences.resetCustomContactStore(MainActivity.this)) {
                        refreshContactList();
                        Toast.makeText(MainActivity.this, R.string.local_contacts_reset, Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(MainActivity.this, R.string.local_contacts_reset_failed, Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton(R.string.cancel_action, null)
                .show();
    }



    private boolean closeOpenDrawer() {
        if (commandsDrawer != null && commandsDrawer.getVisibility() == View.VISIBLE) {
            hideDrawer(commandsDrawer, true);
            return true;
        }
        if (contactsDrawer != null && contactsDrawer.getVisibility() == View.VISIBLE) {
            hideDrawer(contactsDrawer, false);
            return true;
        }
        return false;
    }

    @Override
    @SuppressLint({"Deprecated", "GestureBackNavigation"})
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // Predictive-back is intentionally opted out for this single-activity
        // full-screen UI; the framework dispatches back through this method.
        if (closeOpenDrawer()) return;
        super.onBackPressed();
    }

    private int dp(int value) {
        float density = getResources().getDisplayMetrics().density;
        return Math.round(value * density);
    }

    @Override
    protected void onDestroy() {
        cancelServiceTransitionTimeout();
        if (engineStopRunnable != null) {
            uiHandler.removeCallbacks(engineStopRunnable);
            engineStopRunnable = null;
        }
        if (mediaPlayer != null) releaseEnginePlayer(mediaPlayer);
        super.onDestroy();
    }
}
