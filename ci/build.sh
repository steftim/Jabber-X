#!/bin/bash
# Збірка в чистому середовищі, з кореня репозиторію:
#   build.sh test            тести ядра
#   build.sh apk [v1.2.3]    непідписаний мінімізований APK для arm64 у ci-out/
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
g() { ./gradlew --no-daemon --console=plain --max-workers=4 -Pabi=arm64 "$@"; }
case ${1:-} in
  test) g :tdlib:testLatestDebugUnitTest ;;
  apk)
    g :app:assembleLatestRelease -PuseLegacyPackaging=true
    rm -rf ci-out; mkdir ci-out
    cp app/build/outputs/apk/latest/release/*.apk app/build/outputs/mapping/latestRelease/mapping.txt ci-out/
    ls -l ci-out ;;
  *) echo "build.sh test|apk [тег]" >&2; exit 1 ;;
esac
