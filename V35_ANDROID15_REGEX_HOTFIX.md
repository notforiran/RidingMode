# RidingMode V35 — Android 15 regex initialization hotfix

The Samsung Android 15 startup crash was caused by the Java-only inline regex flag `U`
(`UNICODE_CHARACTER_CLASS`) in `RuntimePolicy`. Android's ICU-backed regex engine rejected
that flag during static class initialization, producing `ExceptionInInitializerError` before
Ride mode could finish starting.

The hotfix:

- removes every inline uppercase `U` regex flag;
- compiles multilingual security patterns with explicit `Pattern.CASE_INSENSITIVE |
  Pattern.UNICODE_CASE` flags supported by Android;
- fails closed for notification speech if a security regex is ever rejected by a platform
  engine, instead of crashing the foreground service;
- adds a source gate that rejects any future Android-incompatible inline `U` flag.

Regression validation:

- source verification passes;
- RuntimePolicy behavioral tests pass, including multilingual OTP and ordinary-number cases;
- runtime-flow and release-evidence tests pass.
