#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
: "${NETWORKCHECK_KEYSTORE:?Provide the private NetworkCheck keystore path}"
: "${NETWORKCHECK_SIGNING_PASSWORD_FILE:?Provide the password file path}"

build_tools="$ANDROID_HOME/build-tools/35.0.0"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
output="app/build/outputs/networkcheck-release"
mkdir -p "$output"
"$build_tools/zipalign" -P 16 -f 4 app/build/outputs/apk/release/app-release-unsigned.apk "$work/aligned.apk"
"$build_tools/apksigner" sign --ks "$NETWORKCHECK_KEYSTORE" --ks-key-alias networkcheck \
    --ks-pass "file:$NETWORKCHECK_SIGNING_PASSWORD_FILE" --out "$work/NetworkCheck.apk" "$work/aligned.apk"
"$build_tools/apksigner" verify "$work/NetworkCheck.apk"
"$build_tools/zipalign" -c -P 16 4 "$work/NetworkCheck.apk"
mv "$work/NetworkCheck.apk" "$output/NetworkCheck.apk"
(cd "$output" && sha256sum NetworkCheck.apk > SHA256SUMS)
