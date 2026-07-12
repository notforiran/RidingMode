#!/usr/bin/env python3
"""Validate Play Console evidence for the exact signed RidingMode candidate."""
from __future__ import annotations

import argparse
import datetime as dt
import ipaddress
import json
import re
from pathlib import Path
from urllib.parse import urlparse

SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
COMMIT_RE = re.compile(r"^[0-9a-f]{40}$")
EMAIL_RE = re.compile(r"^[^\s@]+@[^\s@]+\.[^\s@]+$")
DEFAULT_MAX_AGE_DAYS = 14


def fail(message: str) -> None:
    raise SystemExit(message)


def reject_duplicate_keys(pairs: list[tuple[str, object]]) -> dict:
    result = {}
    for key, value in pairs:
        if key in result:
            fail(f"duplicate JSON key: {key}")
        result[key] = value
    return result


def require_https(value: object, field: str) -> str:
    if not isinstance(value, str) or not value.strip():
        fail(f"{field} must be a non-empty HTTPS URL")
    parsed = urlparse(value.strip())
    if (parsed.scheme != "https" or not parsed.hostname or parsed.username
            or parsed.password or parsed.fragment):
        fail(f"{field} must be a public HTTPS URL without credentials or fragments")
    host = parsed.hostname.lower().rstrip(".")
    reserved = (host == "localhost" or host.endswith(".localhost")
                or host.endswith(".test") or host.endswith(".invalid")
                or host.endswith(".example") or host in {"example.com", "example.org", "example.net"}
                or host.endswith(".example.com") or host.endswith(".example.org")
                or host.endswith(".example.net"))
    if reserved:
        fail(f"{field} must not use a reserved or placeholder host")
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        address = None
    if address is not None and not address.is_global:
        fail(f"{field} must not use a private, loopback, link-local or reserved IP address")
    return value.strip()


def require_exact(value: object, expected: object, field: str) -> None:
    if value != expected:
        fail(f"{field} does not match the signed release candidate")


def parse_utc(value: object, field: str) -> dt.datetime:
    if not isinstance(value, str):
        fail(f"{field} must be an ISO-8601 UTC timestamp")
    try:
        parsed = dt.datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError as exc:
        fail(f"{field} is invalid: {exc}")
    if parsed.tzinfo is None or parsed.utcoffset() != dt.timedelta(0):
        fail(f"{field} must use UTC")
    return parsed


def validate_play_report(
    report: dict,
    *,
    expected_version_code: int,
    expected_version_name: str,
    expected_git_commit: str,
    expected_aab_sha256: str,
    expected_prelaunch_sha256: str,
    expected_upload_certificate_sha256: str,
    expected_privacy_policy_url: str,
    expected_legal_name: str,
    expected_support_email: str,
    now: dt.datetime | None = None,
    max_age_days: int = DEFAULT_MAX_AGE_DAYS,
) -> None:
    if report.get("schemaVersion") != 1:
        fail("schemaVersion must be 1")
    completed = parse_utc(report.get("completedAtUtc"), "completedAtUtc")
    current = now or dt.datetime.now(dt.timezone.utc)
    if completed > current + dt.timedelta(minutes=5):
        fail("completedAtUtc is in the future")
    if completed < current - dt.timedelta(days=max_age_days):
        fail(f"Play release evidence is older than {max_age_days} days")

    app = report.get("app")
    if not isinstance(app, dict):
        fail("app must be an object")
    require_exact(app.get("packageName"), "com.ridingmode.app", "app.packageName")
    require_exact(app.get("versionCode"), expected_version_code, "app.versionCode")
    require_exact(app.get("versionName"), expected_version_name, "app.versionName")
    require_exact(app.get("gitCommit"), expected_git_commit, "app.gitCommit")
    require_exact(app.get("signedAabSha256"), expected_aab_sha256, "app.signedAabSha256")
    if not COMMIT_RE.fullmatch(str(app.get("gitCommit", ""))):
        fail("app.gitCommit must be a lowercase 40-character commit hash")
    if not SHA256_RE.fullmatch(str(app.get("signedAabSha256", ""))):
        fail("app.signedAabSha256 must be a lowercase SHA-256")

    prelaunch = report.get("prelaunchReport")
    if not isinstance(prelaunch, dict):
        fail("prelaunchReport must be an object")
    require_exact(prelaunch.get("sha256"), expected_prelaunch_sha256,
                  "prelaunchReport.sha256")
    require_exact(prelaunch.get("status"), "passed", "prelaunchReport.status")
    for field in ("blockingIssues", "crashCount", "anrCount"):
        require_exact(prelaunch.get(field), 0, f"prelaunchReport.{field}")

    internal = report.get("internalTesting")
    if not isinstance(internal, dict):
        fail("internalTesting must be an object")
    require_exact(internal.get("status"), "available", "internalTesting.status")
    require_exact(internal.get("versionCode"), expected_version_code,
                  "internalTesting.versionCode")

    data_safety = report.get("dataSafety")
    if not isinstance(data_safety, dict):
        fail("dataSafety must be an object")
    require_exact(data_safety.get("status"), "completed", "dataSafety.status")

    microphone = report.get("microphoneForegroundService")
    if not isinstance(microphone, dict):
        fail("microphoneForegroundService must be an object")
    require_exact(microphone.get("status"), "accepted",
                  "microphoneForegroundService.status")
    require_https(microphone.get("demonstrationVideoUrl"),
                  "microphoneForegroundService.demonstrationVideoUrl")

    privacy = report.get("privacyPolicy")
    if not isinstance(privacy, dict):
        fail("privacyPolicy must be an object")
    require_exact(privacy.get("status"), "verified", "privacyPolicy.status")
    require_exact(privacy.get("url"), expected_privacy_policy_url, "privacyPolicy.url")
    require_exact(privacy.get("legalName"), expected_legal_name, "privacyPolicy.legalName")
    require_exact(privacy.get("supportEmail"), expected_support_email,
                  "privacyPolicy.supportEmail")
    require_https(privacy.get("url"), "privacyPolicy.url")
    if not EMAIL_RE.fullmatch(str(privacy.get("supportEmail", ""))):
        fail("privacyPolicy.supportEmail must be valid")

    signing = report.get("appSigning")
    if not isinstance(signing, dict):
        fail("appSigning must be an object")
    require_exact(signing.get("status"), "configured", "appSigning.status")
    require_exact(signing.get("uploadCertificateSha256"),
                  expected_upload_certificate_sha256,
                  "appSigning.uploadCertificateSha256")
    app_signing_sha = signing.get("appSigningCertificateSha256")
    if not isinstance(app_signing_sha, str) or not SHA256_RE.fullmatch(app_signing_sha):
        fail("appSigning.appSigningCertificateSha256 must be a lowercase SHA-256")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--expected-version-code", type=int, required=True)
    parser.add_argument("--expected-version-name", required=True)
    parser.add_argument("--expected-git-commit", required=True)
    parser.add_argument("--expected-aab-sha256", required=True)
    parser.add_argument("--expected-prelaunch-sha256", required=True)
    parser.add_argument("--expected-upload-certificate-sha256", required=True)
    parser.add_argument("--expected-privacy-policy-url", required=True)
    parser.add_argument("--expected-legal-name", required=True)
    parser.add_argument("--expected-support-email", required=True)
    parser.add_argument("--max-age-days", type=int, default=DEFAULT_MAX_AGE_DAYS)
    args = parser.parse_args()
    try:
        report = json.loads(args.report.read_text(encoding="utf-8"), object_pairs_hook=reject_duplicate_keys)
    except (OSError, UnicodeError, json.JSONDecodeError) as exc:
        fail(f"could not read Play release evidence: {exc}")
    if not isinstance(report, dict):
        fail("Play release evidence root must be an object")
    validate_play_report(
        report,
        expected_version_code=args.expected_version_code,
        expected_version_name=args.expected_version_name,
        expected_git_commit=args.expected_git_commit,
        expected_aab_sha256=args.expected_aab_sha256,
        expected_prelaunch_sha256=args.expected_prelaunch_sha256,
        expected_upload_certificate_sha256=args.expected_upload_certificate_sha256,
        expected_privacy_policy_url=args.expected_privacy_policy_url,
        expected_legal_name=args.expected_legal_name,
        expected_support_email=args.expected_support_email,
        max_age_days=args.max_age_days,
    )
    print("Play release evidence: PASS")


if __name__ == "__main__":
    main()
