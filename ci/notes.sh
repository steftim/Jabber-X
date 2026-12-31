#!/bin/bash
# Опис релізу з комітів після попередньої версії: notes.sh v1.2.3 каталог_з_APK
set -euo pipefail
prev=$(git tag --merged "$1^" | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | sort -V | tail -1 || true)
# До першого релізу: усе після останнього коміту Telegram X, з якого почався JabberX
base=${prev:-ec7971cf}
echo '## Changes'
echo
git log --no-merges --reverse --format='- %s' "$base..$1"
echo
echo '## SHA-256'
echo
echo '```'
(cd "$2" && sha256sum -- *.apk)
echo '```'
