#!/usr/bin/env python3
"""Regression tests for the production physical-device evidence validator."""

from __future__ import annotations

import datetime as dt
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))

from validate_release_evidence import REQUIRED_TESTS, reject_duplicate_keys, validate_report  # noqa: E402

EXPECTED_COMMIT = "0" * 40
EXPECTED_ARTIFACT = "1" * 64
NOW = dt.datetime(2026, 7, 12, 12, 0, 0, tzinfo=dt.timezone.utc)


def base_results(api_level: int, dual_sim: bool, bluetooth: bool) -> dict[str, str]:
    results = {test_id: "pass" for test_id in REQUIRED_TESTS}
    results["dual_sim_selection"] = "pass" if dual_sim else "not_applicable"
    results["bluetooth_audio_route"] = "pass" if bluetooth else "not_applicable"
    results["predictive_back"] = "pass" if api_level >= 33 else "not_applicable"
    return results


def valid_report() -> dict:
    matrix = [
        (26, "Samsung", False, True),
        (29, "Xiaomi", True, True),
        (31, "Google", False, True),
        (33, "Samsung", True, True),
        (35, "Poco", False, True),
        (36, "Google", True, True),
    ]
    devices = []
    for index, (api, manufacturer, dual_sim, bluetooth) in enumerate(matrix):
        devices.append({
            "id": f"device-{index}",
            "manufacturer": manufacturer,
            "model": f"Model {index}",
            "apiLevel": api,
            "dualSim": dual_sim,
            "bluetooth": bluetooth,
            "results": base_results(api, dual_sim, bluetooth),
        })
    return {
        "schemaVersion": 1,
        "completedAtUtc": "2026-07-12T10:00:00Z",
        "app": {
            "versionCode": 35,
            "versionName": "1.0.35",
            "gitCommit": EXPECTED_COMMIT,
            "testedArtifactSha256": EXPECTED_ARTIFACT,
        },
        "tester": {"name": "Release Tester", "organization": "RidingMode QA"},
        "devices": devices,
    }


def validate(report: dict) -> None:
    validate_report(
        report,
        35,
        "1.0.35",
        EXPECTED_COMMIT,
        EXPECTED_ARTIFACT,
        now=NOW,
    )


def expect_failure(report: dict, expected_message: str) -> None:
    try:
        validate(report)
    except SystemExit as exc:
        if expected_message not in str(exc):
            raise AssertionError(f"Expected {expected_message!r}, got {exc!r}") from exc
        return
    raise AssertionError(f"Expected validation failure containing {expected_message!r}")


def main() -> None:
    validate(valid_report())

    too_few_devices = valid_report()
    too_few_devices["devices"] = too_few_devices["devices"][:-1]
    expect_failure(too_few_devices, "devices must contain 6..30")

    missing_api = valid_report()
    missing_api["devices"][-1]["apiLevel"] = 35
    expect_failure(missing_api, "missing required API levels: [36]")

    wrong_commit = valid_report()
    wrong_commit["app"]["gitCommit"] = "2" * 40
    expect_failure(wrong_commit, "does not match the signed release commit")

    wrong_artifact = valid_report()
    wrong_artifact["app"]["testedArtifactSha256"] = "2" * 64
    expect_failure(wrong_artifact, "does not match the signed release AAB")

    stale_report = valid_report()
    stale_report["completedAtUtc"] = "2026-06-01T10:00:00Z"
    expect_failure(stale_report, "older than 14 days")

    future_report = valid_report()
    future_report["completedAtUtc"] = "2026-07-12T12:06:00Z"
    expect_failure(future_report, "is in the future")

    bad_predictive_back = valid_report()
    bad_predictive_back["devices"][-1]["results"]["predictive_back"] = "not_applicable"
    expect_failure(bad_predictive_back, "must pass predictive-back")

    unknown_test = valid_report()
    unknown_test["devices"][0]["results"]["invented_test"] = "pass"
    expect_failure(unknown_test, "contains unknown tests")

    try:
        reject_duplicate_keys([("app", {}), ("app", {})])
    except SystemExit as exc:
        if "duplicate JSON key" not in str(exc):
            raise
    else:
        raise AssertionError("Duplicate JSON keys must be rejected")

    no_xiaomi = valid_report()
    for device in no_xiaomi["devices"]:
        if device["manufacturer"].lower() in {"xiaomi", "poco"}:
            device["manufacturer"] = "Google"
    expect_failure(no_xiaomi, "Xiaomi/Redmi/Poco")

    print("ReleaseEvidenceValidatorTest: PASS")


if __name__ == "__main__":
    main()
