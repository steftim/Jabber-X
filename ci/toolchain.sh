#!/bin/bash
# Встановлює SDK, NDK (лише основний) і Rust. Запускати з кореня репозиторію.
set -euo pipefail
p() { sed -n "s/^version\.$1=//p" version.properties; }
scripts/setup-rust.sh & RUST=$!
SM="$ANDROID_SDK_ROOT/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$SM" ]; then
  mkdir -p "$ANDROID_SDK_ROOT/cmdline-tools"
  T=$(mktemp -d)
  wget -q -O "$T/t.zip" "https://dl.google.com/android/repository/commandlinetools-linux-$(p cmdline_tools)_latest.zip"
  unzip -q "$T/t.zip" -d "$T"
  mv "$T/cmdline-tools" "$ANDROID_SDK_ROOT/cmdline-tools/latest"
fi
set +o pipefail
yes | "$SM" --licenses > /dev/null
yes | "$SM" --install "platform-tools" "platforms;$(p sdk_package)" "build-tools;$(p build_tools)" \
  "ndk;$(p ndk_primary)" "cmake;$(p cmake)" | grep -v '%' || true
set -o pipefail
for d in "ndk/$(p ndk_primary)" "build-tools/$(p build_tools)" "cmake/$(p cmake)" "platforms/$(p sdk_package)"; do
  test -d "$ANDROID_SDK_ROOT/$d" || { echo "НЕМАЄ: $d" >&2; exit 1; }
done
wait $RUST
echo TOOLCHAIN_OK
