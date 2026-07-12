# Physical-device release evidence

First run `android-release.yml` and obtain the signed production-candidate artifact. Use the exact `app-release.aab` from that artifact for Internal/Closed testing. Then create a JSON report from `physical-device-report.template.json`, publish the exact JSON at an immutable HTTPS URL, and provide its SHA-256 to `android-publish-approval.yml`.

The validator rejects the report unless it:

- matches versionCode 34, versionName 1.0.34 and the Git commit contained in the signed release attestation;
- identifies the exact signed AAB by SHA-256;
- was completed within the previous 14 days;
- contains physical devices on API 26, 29, 31, 33, 35 and 36;
- includes Samsung and Xiaomi/Redmi/Poco hardware;
- includes at least one passing Bluetooth route and one passing dual-SIM test;
- contains only `pass` or strictly allowed `not_applicable` results;
- passes install/upgrade, lifecycle, permissions, cellular and VoIP calling, lock/background/process-kill, provider failure, accessibility/RTL/rotation, predictive-back and one-hour soak tests.

Run locally using values extracted from the signed release metadata:

```bash
python3 scripts/validate_release_evidence.py \
  --report physical-device-report.json \
  --expected-version-code 34 \
  --expected-version-name 1.0.34 \
  --expected-git-commit "<signed-release-git-commit>" \
  --expected-artifact-sha256 "<signed-aab-sha256>"
```

Exact result keys required for every device:

```text
clean_install
upgrade_install
main_activity_launch
ride_mode_start_stop
microphone_permission_revoke_restore
notification_listener_enable_disable
incoming_cellular_call_announce
incoming_cellular_call_answer_decline
outgoing_call_confirmation
voip_callstyle_answer_decline
bluetooth_audio_route
dual_sim_selection
lock_screen_background
process_kill_recovery
recognition_provider_unavailable_offline
accessibility_rtl_rotation
predictive_back
one_hour_soak_battery_thermal
```

Only Bluetooth, dual-SIM and predictive-back may be `not_applicable`, and only when the device capability/API makes that result valid.

## Play Console evidence

After the exact candidate is available in Internal Testing and the raw Pre-launch report is exported, complete `play-release-evidence.template.json`. Its hashes, commit, version, publisher identity, privacy URL and upload certificate must match the signed attestation. The validator also requires zero blocking Pre-launch issues, crashes and ANRs, completed Data Safety, accepted microphone FGS declaration/video, verified privacy metadata and configured App Signing.

```bash
python3 scripts/validate_play_release_evidence.py \
  --report play-release-evidence.json \
  --expected-version-code 34 \
  --expected-version-name 1.0.34 \
  --expected-git-commit "<signed-release-git-commit>" \
  --expected-aab-sha256 "<signed-aab-sha256>" \
  --expected-prelaunch-sha256 "<raw-prelaunch-report-sha256>" \
  --expected-upload-certificate-sha256 "<upload-certificate-sha256>" \
  --expected-privacy-policy-url "<production-privacy-policy-url>" \
  --expected-legal-name "<publisher-legal-name>" \
  --expected-support-email "<publisher-support-email>"
```
