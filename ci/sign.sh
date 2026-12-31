#!/bin/bash
# Підписує APK: sign.sh вхідний.apk вихідний.apk
# SIGNING_KEYSTORE: сховище PKCS12 у base64, SIGNING_PASSWORD: пароль до нього.
set -euo pipefail
tools=$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -1)
ks=$(mktemp); trap 'rm -f "$ks"' EXIT
base64 -d <<< "$SIGNING_KEYSTORE" > "$ks"
"$tools/apksigner" sign --ks "$ks" --ks-type PKCS12 --ks-key-alias jabberx --ks-pass env:SIGNING_PASSWORD \
  --v4-signing-enabled false --out "$2" "$1"
"$tools/apksigner" verify --print-certs "$2"
