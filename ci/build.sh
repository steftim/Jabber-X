#!/bin/bash
# Збірка в чистому середовищі, з кореня репозиторію:
#   build.sh test                  тести ядра й перевірка, що воно не кличе методів, яких немає в Android 5;
#                                  компіляція застосунку без APK
#   build.sh apk-arm64 [v1.2.3]    непідписаний мінімізований APK у ci-out/ для Android 13 і новіших
#   build.sh apk-armv7 [v1.2.3]    те саме для Android 5 і новіших
set -euo pipefail
version=${2:-}
{
  echo "sdk.dir=$ANDROID_SDK_ROOT"
  echo "rust.dir=$RUSTUP_HOME"
  echo "app.experimental=false"
  if [ -n "${GITHUB_REPOSITORY:-}" ]; then
    echo "app.sources_url=https://github.com/$GITHUB_REPOSITORY"
    echo "app.download_url=https://github.com/$GITHUB_REPOSITORY/releases"
  fi
  if [ -n "$version" ]; then
    [[ $version =~ ^v([0-9]+)\.([0-9]{1,2})\.([0-9]{1,2})$ ]] || { echo "Очікую тег на кшталт v1.2.3: $version" >&2; exit 1; }
    # Код зростає з кожною версією і завжди більший за коди локальних збірок
    echo "app.version=$((2000 + 10#${BASH_REMATCH[1]} * 10000 + 10#${BASH_REMATCH[2]} * 100 + 10#${BASH_REMATCH[3]}))"
    echo "app.version_name=${version#v}"
  fi
} > local.properties
# У стандартного сервера GitHub 4 ядра і 16 ГБ пам'яті, а gradle.properties розраховано на більше
mkdir -p "$GRADLE_USER_HOME"
echo 'org.gradle.jvmargs=-Xmx6G -Dkotlin.daemon.jvm.options=-Xmx3G -Dfile.encoding=UTF-8' > "$GRADLE_USER_HOME/gradle.properties"
g() { ./gradlew --no-daemon --console=plain --max-workers=4 "$@"; }
apk() {
  g ":app:assemble$1Release" "-Pabi=$2" -PuseLegacyPackaging=true
  rm -rf ci-out; mkdir ci-out
  cp "app/build/outputs/apk/${1,}/release/"*.apk ci-out/
  cp "app/build/outputs/mapping/${1,}Release/mapping.txt" "ci-out/mapping-$2.txt"
  ls -l ci-out
}
case ${1:-} in
  test) g :tdlib:testLatestDebugUnitTest :tdlib:lintLollipopRelease :app:compileLatestDebugJavaWithJavac -Pabi=arm64 ;;
  apk-arm64) apk Latest arm64 ;;
  apk-armv7) apk Lollipop arm32 ;;
  *) echo "build.sh test|apk-arm64|apk-armv7 [тег]" >&2; exit 1 ;;
esac
