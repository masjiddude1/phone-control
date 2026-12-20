#!/usr/bin/env bash
# Build, sign and publish a new version; phones pick it up within 30 minutes.
# Usage: tools/release.sh "what changed"
# Needs ANDROID_HOME, app/release.keystore (backup: private repo masjiddude1/phone-control-keys)
# and app/src/main/jniLibs/arm64-v8a/libcloudflared.so (Termux cloudflared, see tools/ci-release.yml.disabled).
set -euo pipefail
cd "$(dirname "$0")/.."
last=$(python3 -c "import json;print(json.load(open('updates/version.json'))['versionCode'])" 2>/dev/null || echo 3)
export VERSION_CODE=$(( last + 1 ))
gradle assembleRelease --no-daemon -q
mkdir -p updates
cp app/build/outputs/apk/release/app-release.apk updates/PhoneControl.apk
echo "{\"versionCode\": $VERSION_CODE, \"apk\": \"PhoneControl.apk\"}" > updates/version.json
git add -A && git commit -qm "v$VERSION_CODE: ${1:-update}" && git push -q
echo "Published v$VERSION_CODE"
