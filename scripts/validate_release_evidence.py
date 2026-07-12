#!/usr/bin/env python3
"""Validate immutable physical-device release evidence for RidingMode."""

from __future__ import annotations

import argparse
import datetime as dt
import json
import re
from pathlib import Path
from typing import Any

REQUIRED_TESTS = {
    "clean_install",
    "upgrade_install",
    "main_activity_launch",
    "ride_mode_start_stop",
    "microphone_permission_revoke_restore",
    "notification_listener_enable_disable",
    "incoming_cellular_call_announce",
    "incoming_cellular_call_answer_decline",
    "outgoing_call_confirmation",
    "voip_callstyle_answer_decline",
    "bluetooth_audio_route",
    "dual_sim_selection",
    "lock_screen_background",
    "process_kill_recovery",
    "recognition_provider_unavailable_offline",
    "accessibility_rtl_rotation",
    "predictive_back",
    "one_hour_soak_battery_thermal",
}

REQUIRED_API_LEVELS = {26, 29, 31, 33, 35, 36}
ALLOWED_RESULTS = {"pass", "not_applicable"}
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
COMMIT_RE = re.compile(r"^[0-9a-f]{40}$")
DEFAULT_MAX_AGE_DAYS = 14


def fail(message: str) -> None:
    raise SystemExit(f"Release evidence validation failed: {message}")


def reject_duplicate_keys(pairs: list[tuple[str, object]]) -> dict:
    result = {}
    for key, value in pairs:
        if key in result:
            fail(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def require_string(value: Any, field: str, minimum: int = 1, maximum: int = 200) -> str:
    if not isinstance(value, str):
        fail(f"{field} must be a string")
    normalized = value.strip()
    if not minimum <= len(normalized) <= maximum:
        fail(f"{field} length must be {minimum}..{maximum}")
    return normalized


def parse_utc_timestamp(value: Any, now: dt.datetime, max_age_days: int) -> str:
    text = require_string(value, "completedAtUtc", 20, 40)
    try:
        parsed = dt.datetime.fromisoformat(text.replace("Z", "+00:00"))
    except ValueError as exc:
        fail(f"completedAtUtc is not ISO-8601: {exc}")
    if parsed.tzinfo is None or parsed.utcoffset() != dt.timedelta(0):
        fail("completedAtUtc must use UTC")
    if parsed > now + dt.timedelta(minutes=5):
        fail("completedAtUtc is in the future")
    if parsed < now - dt.timedelta(days=max_age_days):
        fail(f"completedAtUtc is older than {max_age_days} days")
    return text


def validate_report(
        report: dict[str, Any],
        expected_version_code: int,
        expected_version_name: str,
        expected_git_commit: str,
        expected_artifact_sha256: str,
        *,
        now: dt.datetime | None = None,
        max_age_days: int = DEFAULT_MAX_AGE_DAYS) -> None:
    if max_age_days < 1 or max_age_days > 90:
        fail("max_age_days must be from 1 through 90")
    current_time = now or dt.datetime.now(dt.timezone.utc)
    if current_time.tzinfo is None or current_time.utcoffset() != dt.timedelta(0):
        fail("validator current time must use UTC")

    expected_commit = expected_git_commit.strip().lower()
    expected_artifact = expected_artifact_sha256.strip().lower()
    if not COMMIT_RE.fullmatch(expected_commit):
        fail("expected Git commit must be a full lowercase SHA")
    if not SHA256_RE.fullmatch(expected_artifact):
        fail("expected artifact SHA-256 is invalid")

    if report.get("schemaVersion") != 1:
        fail("schemaVersion must equal 1")
    parse_utc_timestamp(report.get("completedAtUtc"), current_time, max_age_days)

    app = report.get("app")
    if not isinstance(app, dict):
        fail("app must be an object")
    if app.get("versionCode") != expected_version_code:
        fail("app.versionCode does not match the source release")
    if app.get("versionName") != expected_version_name:
        fail("app.versionName does not match the source release")
    commit = require_string(app.get("gitCommit"), "app.gitCommit", 40, 40).lower()
    if not COMMIT_RE.fullmatch(commit):
        fail("app.gitCommit must be a full lowercase Git SHA")
    if commit != expected_commit:
        fail("app.gitCommit does not match the signed release commit")
    build_sha = require_string(
        app.get("testedArtifactSha256"), "app.testedArtifactSha256", 64, 64).lower()
    if not SHA256_RE.fullmatch(build_sha):
        fail("app.testedArtifactSha256 must be a lowercase SHA-256")
    if build_sha != expected_artifact:
        fail("app.testedArtifactSha256 does not match the signed release AAB")

    tester = report.get("tester")
    if not isinstance(tester, dict):
        fail("tester must be an object")
    require_string(tester.get("name"), "tester.name", 2, 120)
    require_string(tester.get("organization"), "tester.organization", 2, 160)

    devices = report.get("devices")
    if not isinstance(devices, list) or len(devices) < 6 or len(devices) > 30:
        fail("devices must contain 6..30 physical-device results")

    seen_ids: set[str] = set()
    covered_apis: set[int] = set()
    manufacturers: set[str] = set()
    bluetooth_pass = False
    dual_sim_pass = False

    for index, device in enumerate(devices):
        prefix = f"devices[{index}]"
        if not isinstance(device, dict):
            fail(f"{prefix} must be an object")
        device_id = require_string(device.get("id"), f"{prefix}.id", 2, 100)
        if device_id in seen_ids:
            fail(f"duplicate device id: {device_id}")
        seen_ids.add(device_id)
        manufacturer = require_string(
            device.get("manufacturer"), f"{prefix}.manufacturer", 2, 80).lower()
        manufacturers.add(manufacturer)
        require_string(device.get("model"), f"{prefix}.model", 1, 120)
        api_level = device.get("apiLevel")
        if not isinstance(api_level, int) or not 26 <= api_level <= 36:
            fail(f"{prefix}.apiLevel must be an integer from 26 through 36")
        covered_apis.add(api_level)
        dual_sim = device.get("dualSim")
        bluetooth = device.get("bluetooth")
        if not isinstance(dual_sim, bool) or not isinstance(bluetooth, bool):
            fail(f"{prefix}.dualSim and bluetooth must be booleans")

        results = device.get("results")
        if not isinstance(results, dict):
            fail(f"{prefix}.results must be an object")
        missing = REQUIRED_TESTS.difference(results)
        extra = set(results).difference(REQUIRED_TESTS)
        if missing:
            fail(f"{prefix}.results missing tests: {', '.join(sorted(missing))}")
        if extra:
            fail(f"{prefix}.results contains unknown tests: {', '.join(sorted(extra))}")
        for test_id, result in results.items():
            if result not in ALLOWED_RESULTS:
                fail(f"{prefix}.results.{test_id} must be pass or not_applicable")
            if test_id not in {"bluetooth_audio_route", "dual_sim_selection", "predictive_back"} \
                    and result != "pass":
                fail(f"{prefix}.results.{test_id} must pass on every device")
        if bluetooth:
            if results["bluetooth_audio_route"] != "pass":
                fail(f"{prefix} has Bluetooth but its Bluetooth test did not pass")
            bluetooth_pass = True
        elif results["bluetooth_audio_route"] != "not_applicable":
            fail(f"{prefix} without Bluetooth must mark Bluetooth test not_applicable")
        if dual_sim:
            if results["dual_sim_selection"] != "pass":
                fail(f"{prefix} is dual-SIM but its dual-SIM test did not pass")
            dual_sim_pass = True
        elif results["dual_sim_selection"] != "not_applicable":
            fail(f"{prefix} without dual-SIM must mark dual-SIM test not_applicable")
        if api_level >= 33:
            if results["predictive_back"] != "pass":
                fail(f"{prefix} must pass predictive-back testing on API 33+")
        elif results["predictive_back"] != "not_applicable":
            fail(f"{prefix} below API 33 must mark predictive_back not_applicable")

    missing_apis = REQUIRED_API_LEVELS.difference(covered_apis)
    if missing_apis:
        fail(f"device matrix is missing required API levels: {sorted(missing_apis)}")
    if not any("samsung" in name for name in manufacturers):
        fail("device matrix must include a Samsung physical device")
    if not any(name in {"xiaomi", "redmi", "poco"} or "xiaomi" in name
               for name in manufacturers):
        fail("device matrix must include a Xiaomi/Redmi/Poco physical device")
    if not bluetooth_pass:
        fail("at least one physical Bluetooth audio test must pass")
    if not dual_sim_pass:
        fail("at least one physical dual-SIM test must pass")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--report", required=True, type=Path)
    parser.add_argument("--expected-version-code", required=True, type=int)
    parser.add_argument("--expected-version-name", required=True)
    parser.add_argument("--expected-git-commit", required=True)
    parser.add_argument("--expected-artifact-sha256", required=True)
    parser.add_argument("--max-age-days", type=int, default=DEFAULT_MAX_AGE_DAYS)
    args = parser.parse_args()

    try:
        report = json.loads(args.report.read_text(encoding="utf-8"), object_pairs_hook=reject_duplicate_keys)
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        fail(f"could not read JSON report: {exc}")
    if not isinstance(report, dict):
        fail("report root must be an object")
    validate_report(
        report,
        args.expected_version_code,
        args.expected_version_name,
        args.expected_git_commit,
        args.expected_artifact_sha256,
        max_age_days=args.max_age_days,
    )
    print("Physical-device release evidence: PASS")


if __name__ == "__main__":
    main()
