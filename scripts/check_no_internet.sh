#!/usr/bin/env bash
# Fails the build if the app could use the network. Checks source manifests and the built APK.
set -euo pipefail
cd "$(dirname "$0")/.."

if grep -R --include=AndroidManifest.xml -n "android.permission.INTERNET" app/src; then
  echo "FAIL: INTERNET permission declared in a source manifest"; exit 1
fi

apk=$(ls app/build/outputs/apk/release/*.apk 2>/dev/null | head -1 || true)
if [ -z "$apk" ]; then echo "FAIL: no release APK found"; exit 1; fi

aapt2=$(ls "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"/build-tools/*/aapt2 2>/dev/null | sort -V | tail -1 || true)
if [ -z "$aapt2" ]; then echo "FAIL: aapt2 not found"; exit 1; fi

"$aapt2" dump permissions "$apk" | tee /tmp/apk-permissions.txt
if grep -q "INTERNET" /tmp/apk-permissions.txt; then
  echo "FAIL: built APK requests INTERNET (a dependency may have added it)"; exit 1
fi
echo "OK: no INTERNET permission in sources or APK"
