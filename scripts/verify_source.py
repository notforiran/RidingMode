#!/usr/bin/env python3
from __future__ import annotations

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app"
RES = APP / "src/main/res"
JAVA = APP / "src/main/java"
MANIFEST = APP / "src/main/AndroidManifest.xml"
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
errors: list[str] = []


def fail(message: str) -> None:
    errors.append(message)


def read(path: Path) -> str:
    try:
        return path.read_text(encoding="utf-8")
    except Exception as exc:
        fail(f"Could not read {path.relative_to(ROOT)}: {exc}")
        return ""


# XML well-formedness.
xml_files = sorted([MANIFEST, *RES.rglob("*.xml")])
for path in xml_files:
    try:
        ET.parse(path)
    except Exception as exc:
        fail(f"Malformed XML in {path.relative_to(ROOT)}: {exc}")

# Build contract.
app_gradle = read(APP / "build.gradle")
root_gradle = read(ROOT / "build.gradle")
gradle_properties = read(ROOT / "gradle.properties")
required_build_fragments = {
    "compileSdk = 36": app_gradle,
    "buildToolsVersion = '35.0.0'": app_gradle,
    "targetSdk = 36": app_gradle,
    "minSdk = 26": app_gradle,
    "versionCode = 35": app_gradle,
    "versionName = '1.0.35'": app_gradle,
    "minifyEnabled = true": app_gradle,
    "shrinkResources = true": app_gradle,
    "abortOnError = true": app_gradle,
    "verifyProductionSigning": app_gradle,
    "verifyProductionMetadata": app_gradle,
    "bundleProduction": app_gradle,
    "RIDINGMODE_KEYSTORE_PATH": app_gradle,
    "RIDINGMODE_LEGAL_NAME": app_gradle,
    "RIDINGMODE_SUPPORT_EMAIL": app_gradle,
    "RIDINGMODE_PRIVACY_POLICY_URL": app_gradle,
    "warningsAsErrors = true": app_gradle,
    "testInstrumentationRunner 'android.test.InstrumentationTestRunner'": app_gradle,
    "animationsDisabled = true": app_gradle,
    "version '8.13.2'": root_gradle,
    "gradleVersion = '8.13'": root_gradle,
    "distributionSha256Sum": root_gradle,
    "android.useAndroidX=true": gradle_properties,
    "disable 'AndroidGradlePluginVersion'": app_gradle,
}
for fragment, text in required_build_fragments.items():
    if fragment not in text:
        fail(f"Missing required build setting: {fragment}")

if "@android.annotation.TargetApi" in read(JAVA / "com/ridingmode/app/MyNotificationListener.java"):
    fail("MyNotificationListener must use @RequiresApi instead of @TargetApi")
if "NewerGradleAvailable" in app_gradle:
    fail("Unknown lint issue id NewerGradleAvailable must not be configured")

# Manifest security and component contract.
try:
    manifest_root = ET.parse(MANIFEST).getroot()
    app_node = manifest_root.find("application")
    if app_node is None:
        fail("Manifest has no application node")
    else:
        expected_app_attrs = {
            "allowBackup": "false",
            "usesCleartextTraffic": "false",
            "dataExtractionRules": "@xml/data_extraction_rules",
            "fullBackupContent": "@xml/backup_rules",
            "enableOnBackInvokedCallback": "false",
        }
        for attr, expected in expected_app_attrs.items():
            actual = app_node.get(ANDROID_NS + attr)
            if actual != expected:
                fail(f"Manifest application {attr} must be {expected}, got {actual!r}")
        if app_node.get(ANDROID_NS + "name") != ".RidingModeApplication":
            fail("Manifest must install RidingModeApplication for debug crash diagnostics")

        components = {}
        for tag in ("activity", "service", "receiver", "provider"):
            for node in app_node.findall(tag):
                name = node.get(ANDROID_NS + "name")
                if name:
                    components[name] = (tag, node)
        main = components.get(".MainActivity")
        if not main or main[1].get(ANDROID_NS + "exported") != "true":
            fail("MainActivity must be explicitly exported")
        foreground = components.get(".RidingForegroundService")
        if not foreground:
            fail("RidingForegroundService is missing")
        else:
            node = foreground[1]
            if node.get(ANDROID_NS + "exported") != "false":
                fail("RidingForegroundService must not be exported")
            if node.get(ANDROID_NS + "foregroundServiceType") != "microphone":
                fail("RidingForegroundService must declare microphone foreground service type")
        listener = components.get(".MyNotificationListener")
        if not listener:
            fail("MyNotificationListener is missing")
        else:
            node = listener[1]
            if node.get(ANDROID_NS + "permission") != "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE":
                fail("Notification listener must be protected by BIND_NOTIFICATION_LISTENER_SERVICE")
            if node.get(ANDROID_NS + "exported") != "true":
                fail("Notification listener must be explicitly exported for system binding")

    permissions = {
        node.get(ANDROID_NS + "name")
        for node in manifest_root.findall("uses-permission")
    }
    required_permissions = {
        "android.permission.RECORD_AUDIO",
        "android.permission.MODIFY_AUDIO_SETTINGS",
        "android.permission.FOREGROUND_SERVICE",
        "android.permission.FOREGROUND_SERVICE_MICROPHONE",
        "android.permission.POST_NOTIFICATIONS",
        "android.permission.CALL_PHONE",
        "android.permission.READ_PHONE_STATE",
        "android.permission.ANSWER_PHONE_CALLS",
    }
    missing = sorted(required_permissions - permissions)
    if missing:
        fail("Missing declared permissions: " + ", ".join(missing))
    forbidden_permissions = {
        "android.permission.READ_CALL_LOG",
        "android.permission.WRITE_CALL_LOG",
        "android.permission.READ_SMS",
        "android.permission.RECEIVE_SMS",
        "android.permission.SEND_SMS",
        "android.permission.INTERNET",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.READ_CONTACTS",
    }
    forbidden_present = sorted(forbidden_permissions & permissions)
    if forbidden_present:
        fail("Unexpected high-risk/network permissions: " + ", ".join(forbidden_present))
except Exception as exc:
    fail(f"Manifest contract inspection failed: {exc}")

# Build a resource symbol index.
resources: dict[str, set[str]] = {}
for child in RES.iterdir():
    if not child.is_dir():
        continue
    res_type = child.name.split("-", 1)[0]
    for path in child.iterdir():
        if path.is_file() and path.suffix != ".xml":
            resources.setdefault(res_type, set()).add(path.stem)
        elif path.is_file() and res_type not in {"values"}:
            resources.setdefault(res_type, set()).add(path.stem)

for values_dir in RES.glob("values*"):
    for path in values_dir.glob("*.xml"):
        try:
            root = ET.parse(path).getroot()
        except Exception:
            continue
        for node in root:
            name = node.get("name")
            if not name:
                continue
            tag = node.tag
            if tag == "item":
                tag = node.get("type", "")
            if tag:
                resources.setdefault(tag, set()).add(name)

for path in RES.rglob("*.xml"):
    text = read(path)
    for match in re.finditer(r"@\+id/([A-Za-z0-9_]+)", text):
        resources.setdefault("id", set()).add(match.group(1))

# Include resources generated by Gradle resValue declarations.
for res_type, name in re.findall(
        r"resValue\s+['\"]([A-Za-z0-9_]+)['\"]\s*,\s*['\"]([A-Za-z0-9_]+)['\"]",
        app_gradle):
    resources.setdefault(res_type, set()).add(name)

# Validate project resource references from XML and Java.
reference_sources = [*RES.rglob("*.xml"), *JAVA.rglob("*.java")]
for path in reference_sources:
    text = read(path)
    for res_type, name in re.findall(r"(?<!android:)@(?:\+)?([a-zA-Z0-9_]+)/([A-Za-z0-9_]+)", text):
        if name not in resources.get(res_type, set()):
            fail(f"Missing resource @{res_type}/{name} referenced by {path.relative_to(ROOT)}")
    if path.suffix == ".java":
        for res_type, name in re.findall(r"(?<!android\.)\bR\.([a-zA-Z0-9_]+)\.([A-Za-z0-9_]+)", text):
            if name not in resources.get(res_type, set()):
                fail(f"Missing resource R.{res_type}.{name} referenced by {path.relative_to(ROOT)}")

# Source-level safety checks.
source_files = [*JAVA.rglob("*.java"), APP / "build.gradle", ROOT / "build.gradle"]
secret_patterns = [
    re.compile(r"(?i)(?:api[_-]?key|client[_-]?secret|private[_-]?key)\s*[:=]\s*['\"][^'\"]{8,}"),
    re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----"),
]
for path in source_files:
    text = read(path)
    if path.suffix == ".java":
        # A single backslash before a regex Unicode property is an illegal
        # Java string escape. A single \s is legal in modern Java but becomes
        # a literal space, not the intended regex whitespace token.
        if re.search(r"(?<!\\)\\p\{", text):
            fail(f"Invalid Java regex-property escape in {path.relative_to(ROOT)}")
        if re.search(r"(?<!\\)\\s[+*?]", text):
            fail(f"Suspicious Java whitespace-regex escape in {path.relative_to(ROOT)}")
        if re.search(r"Log\.[a-zA-Z]+\([^,]+,\s*R\.string\.", text):
            fail(f"Android string resource ID passed directly to Log in {path.relative_to(ROOT)}")
        if re.search(r"Toast\.makeText\([^,]+,\s*\"", text):
            fail(f"Hardcoded Toast text in {path.relative_to(ROOT)}")
        if re.search(r"\.setText\(\"[^\"]+\"\)", text):
            fail(f"Hardcoded user-facing setText value in {path.relative_to(ROOT)}")
    if path.suffix == ".java":
        source_lines = text.splitlines()
        for index in range(1, len(source_lines)):
            current = source_lines[index].strip()
            previous = source_lines[index - 1].strip()
            if current.startswith("@") and current == previous:
                fail(
                    f"Duplicate adjacent annotation in {path.relative_to(ROOT)}:{index + 1}"
                )
    for pattern in secret_patterns:
        if pattern.search(text):
            fail(f"Possible hardcoded secret in {path.relative_to(ROOT)}")

for path in [*JAVA.rglob("*.java"), *RES.rglob("*.xml")]:
    text = read(path)
    for line_no, line in enumerate(text.splitlines(), 1):
        if "http://" in line and "schemas.android.com" not in line:
            fail(f"Cleartext URL in {path.relative_to(ROOT)}:{line_no}")

# CI actions must be immutable commit SHAs, and release must use signing gate.
for workflow in sorted((ROOT / ".github/workflows").glob("*.yml")):
    text = read(workflow)
    for line_no, line in enumerate(text.splitlines(), 1):
        match = re.search(r"\buses:\s*[^\s]+@([^\s#]+)", line)
        if match and not re.fullmatch(r"[0-9a-f]{40}", match.group(1)):
            fail(f"Unpinned GitHub Action in {workflow.relative_to(ROOT)}:{line_no}")
release_workflow = read(ROOT / ".github/workflows/android-release.yml")
for fragment in (
    "workflow_dispatch:",
    "environment: production",
    "persist-credentials: false",
    "cache-read-only: true",
    "RIDINGMODE_KEYSTORE_BASE64",
    "RIDINGMODE_LEGAL_NAME",
    "RIDINGMODE_SUPPORT_EMAIL",
    "RIDINGMODE_PRIVACY_POLICY_URL",
    "Verify publisher metadata and public privacy policy",
    "keytool -list",
    "--no-configuration-cache",
    ":app:bundleProduction",
    "app/build/outputs/mapping/release/mapping.txt",
    "jarsigner -verify -strict -verbose -certs",
    "ACTUAL_AAB_CERT_SHA256",
    "Signed AAB certificate does not match the protected upload certificate",
    "schema_version=3",
    "package_name=com.ridingmode.app",
    "upload_certificate_sha256=",
    "signed_aab_sha256=",
    "built_at_utc=",
    "release-metadata.txt.sha256",
    "release-attestation.jar",
    "-keystore \"$RIDINGMODE_KEYSTORE_PATH\"",
    "retention-days: 90",
    "bundletool-all-1.18.3.jar",
    "a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29",
    "if: always()",
    "Remove upload keystore",
):
    if fragment not in release_workflow:
        fail(f"Release workflow is missing: {fragment}")

# In-app privacy, contextual permissions, and privacy-preserving contact import.
main_activity = read(JAVA / "com/ridingmode/app/MainActivity.java")
foreground_service = read(JAVA / "com/ridingmode/app/RidingForegroundService.java")
main_layout = read(RES / "layout/activity_main.xml")
strings_xml = read(RES / "values/strings.xml")
for fragment, source_name, source_text in (
    ("showPrivacyPolicy()", "MainActivity.java", main_activity),
    ("privacy_policy_button", "activity_main.xml", main_layout),
    ("privacy_policy_in_app", "strings.xml", strings_xml),
    ("Intent.ACTION_PICK", "MainActivity.java", main_activity),
    ("ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE", "MainActivity.java", main_activity),
    ("btn_import_contact", "activity_main.xml", main_layout),
    ("btn_enable_call_controls", "activity_main.xml", main_layout),
    ("showCallPermissionsDisclosure", "MainActivity.java", main_activity),
    ("verifyProductionMetadata", "app/build.gradle", app_gradle),
):
    if fragment not in source_text:
        fail(f"Missing required production/privacy behavior in {source_name}: {fragment}")

if "Manifest.permission.READ_CONTACTS" in main_activity or "Manifest.permission.READ_CONTACTS" in foreground_service:
    fail("Broad READ_CONTACTS access must not be used in application source")

call_monitor = read(JAVA / "com/ridingmode/app/CallStateMonitor.java")
notification_listener = read(JAVA / "com/ridingmode/app/MyNotificationListener.java")
runtime_policy = read(JAVA / "com/ridingmode/app/RuntimePolicy.java")
for fragment, source_name, source_text in (
    ("ACTION_REFRESH_CALL_CONTROLS", "RidingForegroundService.java", foreground_service),
    ("refreshRunningCallControls", "MainActivity.java", main_activity),
    ("TelephonyCallback.CallStateListener", "CallStateMonitor.java", call_monitor),
    ("createForSubscriptionId", "CallStateMonitor.java", call_monitor),
    ("OnSubscriptionsChangedListener", "CallStateMonitor.java", call_monitor),
    ("canAnnounceNotifications", "RidingForegroundService.java", foreground_service),
    ("EXTRA_MAX_RESULTS, 1", "RidingForegroundService.java", foreground_service),
    ("CALL_CONFIRMATION_TIMEOUT_MS", "RidingForegroundService.java", foreground_service),
    ("SIM_SELECTION_TIMEOUT_MS", "RidingForegroundService.java", foreground_service),
    ("isEmergencyNumber", "RidingForegroundService.java", foreground_service),
    ("recognitionCircuitOpenUntil", "RidingForegroundService.java", foreground_service),
    ("performCallAction", "MyNotificationListener.java", notification_listener),
    ("EXTRA_CALL_PERSON", "MyNotificationListener.java", notification_listener),
    ("EXTRA_ANSWER_INTENT", "MyNotificationListener.java", notification_listener),
    ("EXTRA_DECLINE_INTENT", "MyNotificationListener.java", notification_listener),
    ("EXTRA_HANG_UP_INTENT", "MyNotificationListener.java", notification_listener),
    ("EXTRA_PEOPLE_LIST", "MyNotificationListener.java", notification_listener),
    ("hasActiveCallNotification", "MyNotificationListener.java", notification_listener),
    ("matchesAnswerActionTitle", "RuntimePolicy.java", runtime_policy),
    ("resumeMediaAfterCompletedCall", "RidingForegroundService.java", foreground_service),
    ("containsSensitiveCode", "RuntimePolicy.java", runtime_policy),
    ("isValidRecognitionConfidence", "RuntimePolicy.java", runtime_policy),
    ("isAllowedWithoutConfidence", "RuntimePolicy.java", runtime_policy),
    ("isActionableCallNotificationState", "RuntimePolicy.java", runtime_policy),
    ("isIncomingCallInteractionState", "RuntimePolicy.java", runtime_policy),
    ("shouldBlockVoiceDial", "RuntimePolicy.java", runtime_policy),
    ("phoneNumbersMatchStrictly", "RuntimePolicy.java", runtime_policy),
    ("shouldStopInactiveControlRefresh", "RuntimePolicy.java", runtime_policy),
    ("clearRuntimeStateForRideMode", "MyNotificationListener.java", notification_listener),
    ("CALL_NOTIFICATION_VALIDATION_INTERVAL_MS", "MyNotificationListener.java", notification_listener),
    ("isActionableCallNotification", "MyNotificationListener.java", notification_listener),
    ("hasOngoingCallNotification", "MyNotificationListener.java", notification_listener),
    ("hasIncomingCallNotification", "MyNotificationListener.java", notification_listener),
    ("callNotificationPriority", "RuntimePolicy.java", runtime_policy),
    ("CALL_STATE_LOCK", "MyNotificationListener.java", notification_listener),
    ("MAX_ENGINE_SESSION_MS", "RidingForegroundService.java", foreground_service),
    ("scheduleEngineSessionTimeout", "RidingForegroundService.java", foreground_service),
    ("engineSessionDeadlineElapsedRealtime", "RidingForegroundService.java", foreground_service),
    ("hasElapsedDeadline", "RuntimePolicy.java", runtime_policy),
):
    if fragment not in source_text:
        fail(f"Missing V35 safety behavior in {source_name}: {fragment}")

# V35 regression guards for lifecycle, call safety, recognizer bounds, and privacy.
if "CALL_NOTIFICATION_TTL_MS" in notification_listener:
    fail("Call notification state must not expire on a fixed TTL")
if 'speakSystem("Calling ' in foreground_service:
    fail("Post-dial TTS must not be played into the call audio path")
if "resolveActivity(getPackageManager())" in main_activity:
    fail("Contact picker must not use a package-visibility-sensitive resolveActivity preflight")
if 'android.intent.action.PICK' not in read(MANIFEST) or 'vnd.android.cursor.dir/phone_v2' not in read(MANIFEST):
    fail("Manifest contact-picker visibility query is missing")
if "CALL_ACTION_END" in notification_listener or "private void endCall(" in foreground_service:
    fail("Unsupported connected-call voice hang-up command path must not exist")
if any(label in strings_xml for label in ('Finish call', 'End call', 'Hang up')):
    fail("Unsupported connected-call voice commands must not be advertised")
if "Answer call" not in strings_xml or "Decline call" not in strings_xml:
    fail("Exact incoming-call commands must be advertised")
if "Voice listening pauses after a call connects" not in strings_xml:
    fail("Connected-call microphone limitation must be disclosed")
if "isActionableCallNotification(sourceNotification)" not in notification_listener:
    fail("Posted CATEGORY_CALL notifications must require actionable call controls")
if "isActionableCallNotification(notification)" not in notification_listener:
    fail("Active call notification refresh must reject stale/non-actionable notifications")
if "selectedPriority" not in notification_listener or "callNotificationPriority" not in notification_listener:
    fail("Incoming call notifications must outrank ongoing call notifications")
if "WeakReference<RidingForegroundService>" not in foreground_service         or "private static volatile RidingForegroundService activeInstance" in foreground_service:
    fail("Foreground service must not be retained by a strong static reference")
if "WeakReference<MyNotificationListener>" not in notification_listener         or "private static volatile MyNotificationListener instance" in notification_listener:
    fail("Notification listener must not be retained by a strong static reference")
if 'setText("' in main_activity:
    fail("Hard-coded Java UI text remains; use resources or clear Editable content directly")
if "postDelayed(this, 2000L)" in call_monitor:
    fail("Active-call SIM subscription polling loop must not exist")
if "subscriptionRefreshPending" not in call_monitor:
    fail("Deferred event-driven SIM subscription refresh is missing")

call_state_method = re.search(
    r"private void onAggregateCallStateChanged\([^)]*\) \{(?P<body>.*?)\n    \}",
    foreground_service,
    re.S)
if not call_state_method:
    fail("Could not inspect onAggregateCallStateChanged")
else:
    offhook_match = re.search(
        r"if \(state == TelephonyManager\.CALL_STATE_OFFHOOK\) \{(?P<body>.*?)\n        \}",
        call_state_method.group("body"),
        re.S)
    if not offhook_match:
        fail("Could not inspect OFFHOOK behavior")
    else:
        offhook_body = offhook_match.group("body")
        if "stopListening()" not in offhook_body:
            fail("OFFHOOK must stop speech recognition")
        if "scheduleListeningRestart" in offhook_body:
            fail("OFFHOOK must not restart speech recognition")

start_listening_method = re.search(
    r"private void startListening\(\) \{(?P<body>.*?)\n    \}",
    foreground_service,
    re.S)
if not start_listening_method:
    fail("Could not inspect startListening")
else:
    start_listening_body = start_listening_method.group("body")
    if "isConnectedCallActive() || outgoingCallPending" not in start_listening_body:
        fail("Speech recognition must be blocked during connected and pending calls")
    if "reserveRecognitionSession" not in start_listening_body:
        fail("Speech recognition rate limiting is missing")

place_call_method = re.search(
    r"private void placeCall\([^)]*\) \{(?P<body>.*?)\n    \}",
    foreground_service,
    re.S)
if not place_call_method:
    fail("Could not inspect placeCall")
else:
    place_call_body = place_call_method.group("body")
    pending_index = place_call_body.find("outgoingCallPending = true")
    dial_index = place_call_body.find("telecomManager.placeCall")
    if pending_index < 0 or dial_index < 0 or pending_index > dial_index:
        fail("Outgoing-call pending state must be published before Telecom.placeCall")

service_start_method = re.search(
    r"private void startForegroundMode\(\) \{(?P<body>.*?)\n    \}",
    foreground_service,
    re.S)
if not service_start_method:
    fail("Could not inspect startForegroundMode")
else:
    service_start_body = service_start_method.group("body")
    active_index = service_start_body.find("updateRidingState(true)")
    listener_index = service_start_body.find("registerPhoneListener()")
    if active_index < 0 or listener_index < 0 or active_index > listener_index:
        fail("Service must become active before call-state callback registration")

if 'normalizedCommand.equals("go ahead")' in runtime_policy:
    fail("Unsupported call-confirmation phrase must not be accepted")

start_method = re.search(
    r"private void ensureReadyAndStart\(\) \{(?P<body>.*?)\n    \}",
    main_activity,
    re.S)
if not start_method:
    fail("Could not inspect ensureReadyAndStart")
else:
    for forbidden in ("CALL_PHONE", "READ_PHONE_STATE", "ANSWER_PHONE_CALLS"):
        if forbidden in start_method.group("body"):
            fail(f"Engine startup must not request contextual call permission: {forbidden}")

# Committed Wrapper bootstrap JAR and downloaded Gradle distribution are independently pinned.
wrapper_jar = ROOT / "gradle/wrapper/gradle-wrapper.jar"
wrapper_props = read(ROOT / "gradle/wrapper/gradle-wrapper.properties")
if wrapper_jar.is_file():
    import hashlib
    wrapper_sha = hashlib.sha256(wrapper_jar.read_bytes()).hexdigest()
    if wrapper_sha != "2db75c40782f5e8ba1fc278a5574bab070adccb2d21ca5a6e5ed840888448046":
        fail(f"Unexpected Gradle Wrapper JAR SHA-256: {wrapper_sha}")
for fragment in (
    "distributionUrl=https\\://services.gradle.org/distributions/gradle-8.13-bin.zip",
    "distributionSha256Sum=20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78",
):
    if fragment not in wrapper_props:
        fail(f"Gradle Wrapper properties are missing: {fragment}")

# Internal state broadcasts must be signature protected.
manifest_text = read(MANIFEST)
for fragment in (
    "com.ridingmode.app.permission.INTERNAL_STATE",
    'android:protectionLevel="signature"',
):
    if fragment not in manifest_text:
        fail(f"Manifest is missing internal broadcast protection: {fragment}")

# Release documentation must describe the exact current version.
for path_name, required_fragment in (
    ("PRIVACY_POLICY.md", "version 1.0.35"),
    ("README_BUILD.md", "versionCode: `35`"),
    ("PLAY_STORE_RELEASE_CHECKLIST.md", "versionCode 35"),
    ("V35_ANDROID15_STARTUP_AUDIT.md", "V35"),
):
    if required_fragment not in read(ROOT / path_name):
        fail(f"Release documentation is stale: {path_name} missing {required_fragment}")

for document_name in (
        "PRIVACY_POLICY.md",
        "DATA_SAFETY_NOTES.md",
        "PLAY_CONSOLE_SUBMISSION.md",
        "PLAY_STORE_RELEASE_CHECKLIST.md"):
    document = read(ROOT / document_name)
    for placeholder in ("[REPLACE", "[REQUIRED]", "TODO_PUBLISHER"):
        if placeholder in document:
            fail(f"Release documentation contains unresolved placeholder {placeholder}: {document_name}")

# Required privacy/runtime policy files.
for relative in (
    "app/src/main/java/com/ridingmode/app/RuntimePolicy.java",
    "tools/RuntimePolicyTest.java",
    "tools/RuntimeFlowSourceTest.py",
    "app/src/androidTest/java/com/ridingmode/app/ProductionSmokeTest.java",
    ".github/workflows/android-build.yml",
    ".github/workflows/android-release.yml",
    ".github/workflows/android-publish-approval.yml",
    "gradlew",
    "gradlew.bat",
    "gradle/wrapper/gradle-wrapper.jar",
    "gradle/wrapper/gradle-wrapper.properties",
    "app/src/main/res/xml/backup_rules.xml",
    "app/src/main/res/xml/data_extraction_rules.xml",
    "PRIVACY_POLICY.md",
    "DATA_SAFETY_NOTES.md",
    "PLAY_STORE_RELEASE_CHECKLIST.md",
    "PLAY_CONSOLE_SUBMISSION.md",
    "V35_ANDROID15_STARTUP_AUDIT.md",
    "scripts/validate_release_evidence.py",
    "release-evidence/physical-device-report.template.json",
    "release-evidence/README.md",
    "tools/ReleaseEvidenceValidatorTest.py",
    "scripts/validate_play_release_evidence.py",
    "release-evidence/play-release-evidence.template.json",
    "tools/PlayReleaseEvidenceValidatorTest.py",
):
    if not (ROOT / relative).is_file():
        fail(f"Missing required file: {relative}")

# V35 automated and external release gates must be committed and fail closed.
build_workflow = read(ROOT / ".github/workflows/android-build.yml")
release_workflow = read(ROOT / ".github/workflows/android-release.yml")
publish_workflow = read(ROOT / ".github/workflows/android-publish-approval.yml")
smoke_test = read(ROOT / "app/src/androidTest/java/com/ridingmode/app/ProductionSmokeTest.java")
main_activity_current = read(ROOT / "app/src/main/java/com/ridingmode/app/MainActivity.java")
for fragment in (
    "platforms;android-36",
    "build-tools;35.0.0",
    "system-images;android-${{ matrix.api-level }};google_apis;x86_64",
    ":app:connectedDebugAndroidTest",
    "python3 tools/ReleaseEvidenceValidatorTest.py",
    "python3 tools/PlayReleaseEvidenceValidatorTest.py",
    "api-level: [35]",
):
    if fragment not in build_workflow:
        fail(f"Build workflow is missing V35 Android 15 emulator gate: {fragment}")
for fragment in (
    "needs: emulator-smoke",
    "release-attestation.jar",
    "schema_version=3",
    "package_name=com.ridingmode.app",
    "built_at_utc=",
    "jarsigner -verify -strict -verbose -certs",
    ":app:bundleProduction",
):
    if fragment not in release_workflow:
        fail(f"Release workflow is missing signed-candidate gate: {fragment}")
for forbidden in (
    "device_matrix_validated",
    "device_test_report_url",
    "device_test_report_sha256",
    "play_declarations_ready",
):
    if forbidden in release_workflow:
        fail(f"Signed-candidate workflow must not require pre-candidate evidence: {forbidden}")
for fragment in (
    "signed_release_attestation_url",
    "signed_release_attestation_sha256",
    "physical_device_report_url",
    "physical_device_report_sha256",
    "play_prelaunch_report_url",
    "play_prelaunch_report_sha256",
    "play_release_evidence_url",
    "play_release_evidence_sha256",
    "RIDINGMODE_UPLOAD_CERT_SHA256",
    "jarsigner -verify -strict -verbose -certs",
    "release-attestation.certificate.pem",
    "keytool -printcert -rfc -jarfile",
    "-storetype PKCS12",
    "ridingmode-attestation-truststore.p12",
    "Signed release metadata keys do not match the V35 contract",
    "validate_release_evidence.py",
    "validate_play_release_evidence.py",
    '"signed_aab_sha256"',
    "APPROVED_FOR_PUBLIC_PUBLISH",
):
    if fragment not in publish_workflow:
        fail(f"Publish-approval workflow is missing mandatory evidence: {fragment}")
for forbidden in (
    "data_safety_confirmed",
    "microphone_fgs_confirmed",
    "privacy_and_listing_confirmed",
):
    if forbidden in publish_workflow:
        fail(f"Publish approval must use structured Play evidence, not manual booleans: {forbidden}")
if publish_workflow.count('echo "version_name=1.0.35"') != 1:
    fail("Publish approval must emit version_name exactly once")

debug_application = read(JAVA / "com/ridingmode/app/RidingModeApplication.java")
for fragment, source_text in (
    ("DebugCrashStore.install", debug_application),
    ("showDebugCrashReport", main_activity_current),
    ("debugRecoveryMode", main_activity_current),
):
    if fragment not in source_text:
        fail(f"Debug-only on-device crash diagnostics are missing: {fragment}")

for fragment in (
    "testMainActivityStarts",
    "testManifestSecurityContract",
    "testEncryptedContactRoundTrip",
    "testEncryptedValueRejectsTampering",
):
    if fragment not in smoke_test:
        fail(f"Instrumentation smoke suite is missing: {fragment}")
for forbidden_fragment in (
    "registerBackNavigationCallback",
    "unregisterBackNavigationCallback",
    "OnBackInvokedDispatcher",
    "requestWindowFeature",
):
    if forbidden_fragment in main_activity_current:
        fail(f"Launcher startup must not use fragile navigation/window API: {forbidden_fragment}")
for required_fragment in (
    "applyApprovedFullScreenDesignSafely",
    "registerServiceStateReceiverSafely",
    "runStartupStep",
    "Context.RECEIVER_NOT_EXPORTED",
):
    if required_fragment not in main_activity_current:
        fail(f"Launcher startup hardening is missing: {required_fragment}")

user_preferences = read(JAVA / "com/ridingmode/app/UserPreferences.java")
secure_value_store = read(JAVA / "com/ridingmode/app/SecureValueStore.java")
if "CONTACT_STORE_LOCK" not in user_preferences or "persistCustomContactsLocked" not in user_preferences:
    fail("Priority contact read-modify-write operations must be serialized")
if "KEY_LOCK" not in secure_value_store or "synchronized (KEY_LOCK)" not in secure_value_store:
    fail("Android Keystore key lifecycle must be serialized")

if errors:
    print("Source verification: FAILED", file=sys.stderr)
    for error in errors:
        print(f"- {error}", file=sys.stderr)
    sys.exit(1)

print(f"Source verification: PASS ({len(xml_files)} XML files, {sum(len(v) for v in resources.values())} resources)")
