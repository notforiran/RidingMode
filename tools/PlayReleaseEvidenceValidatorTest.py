#!/usr/bin/env python3
from __future__ import annotations

import copy
import datetime as dt
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
from validate_play_release_evidence import reject_duplicate_keys, validate_play_report  # noqa: E402

NOW = dt.datetime(2026, 7, 12, 12, 0, tzinfo=dt.timezone.utc)
COMMIT = "1" * 40
AAB = "2" * 64
PRELAUNCH = "3" * 64
UPLOAD = "4" * 64
PRIVACY = "https://ridingmode.app/privacy"
LEGAL = "RidingMode Publisher"
EMAIL = "support@ridingmode.app"


def valid() -> dict:
    return {
        "schemaVersion": 1,
        "completedAtUtc": "2026-07-12T11:00:00Z",
        "app": {"packageName": "com.ridingmode.app", "versionCode": 35,
                "versionName": "1.0.35", "gitCommit": COMMIT,
                "signedAabSha256": AAB},
        "prelaunchReport": {"sha256": PRELAUNCH, "status": "passed",
                            "blockingIssues": 0, "crashCount": 0, "anrCount": 0},
        "internalTesting": {"status": "available", "versionCode": 35},
        "dataSafety": {"status": "completed"},
        "microphoneForegroundService": {
            "status": "accepted",
            "demonstrationVideoUrl": "https://ridingmode.app/fgs-video"},
        "privacyPolicy": {"status": "verified", "url": PRIVACY,
                          "legalName": LEGAL, "supportEmail": EMAIL},
        "appSigning": {"status": "configured", "uploadCertificateSha256": UPLOAD,
                       "appSigningCertificateSha256": "5" * 64},
    }


def check(report: dict) -> None:
    validate_play_report(report, expected_version_code=35,
        expected_version_name="1.0.35", expected_git_commit=COMMIT,
        expected_aab_sha256=AAB, expected_prelaunch_sha256=PRELAUNCH,
        expected_upload_certificate_sha256=UPLOAD,
        expected_privacy_policy_url=PRIVACY, expected_legal_name=LEGAL,
        expected_support_email=EMAIL, now=NOW)


def reject(field_mutator, expected: str) -> None:
    report = copy.deepcopy(valid())
    field_mutator(report)
    try:
        check(report)
    except SystemExit as exc:
        if expected not in str(exc):
            raise AssertionError(f"Expected {expected!r}, got {exc!r}") from exc
        return
    raise AssertionError(f"Expected failure containing {expected!r}")


def main() -> None:
    check(valid())
    reject(lambda r: r["app"].update(versionCode=34), "app.versionCode")
    reject(lambda r: r["prelaunchReport"].update(blockingIssues=1),
           "prelaunchReport.blockingIssues")
    reject(lambda r: r["prelaunchReport"].update(status="pending"),
           "prelaunchReport.status")
    reject(lambda r: r["microphoneForegroundService"].update(status="submitted"),
           "microphoneForegroundService.status")
    reject(lambda r: r["privacyPolicy"].update(url="http://ridingmode.app/privacy"),
           "privacyPolicy.url")
    reject(lambda r: r["appSigning"].update(uploadCertificateSha256="6" * 64),
           "appSigning.uploadCertificateSha256")
    reject(lambda r: r["microphoneForegroundService"].update(
        demonstrationVideoUrl="https://evidence.example/video"),
        "reserved or placeholder host")
    try:
        reject_duplicate_keys([("app", {}), ("app", {})])
    except SystemExit as exc:
        if "duplicate JSON key" not in str(exc):
            raise
    else:
        raise AssertionError("Duplicate JSON keys must be rejected")
    reject(lambda r: r.update(completedAtUtc="2026-06-01T00:00:00Z"),
           "older than 14 days")
    print("PlayReleaseEvidenceValidatorTest: PASS")


if __name__ == "__main__":
    main()
