#!/bin/bash
# Створює ключ підпису релізів. Запускати на своєму комп'ютері, у звичайному терміналі:
#   ci/new-key.sh [каталог]     потрібен Docker
# Каталог має бути поза репозиторієм. Збережіть його копію: без ключа не випустити оновлень.
set -euo pipefail
dir=${1:-$HOME/jabberx-release-key}
[ ! -e "$dir" ] || { echo "Уже існує: $dir" >&2; exit 1; }
read -rsp 'Пароль до ключа (від 12 символів): ' SIGNING_PASSWORD; echo
read -rsp 'Ще раз: ' again; echo
[ "$SIGNING_PASSWORD" = "$again" ] || { echo 'Паролі різні' >&2; exit 1; }
[ ${#SIGNING_PASSWORD} -ge 12 ] || { echo 'Закороткий пароль' >&2; exit 1; }
export SIGNING_PASSWORD
umask 077
mkdir -p "$dir"
docker run --rm -i -e SIGNING_PASSWORD "${IMAGE:-jabberx-build}" bash -c '
  keytool -genkeypair -keystore /tmp/k.p12 -storetype PKCS12 -storepass:env SIGNING_PASSWORD \
    -alias jabberx -keyalg RSA -keysize 4096 -validity 18250 -dname CN=JabberX >&2 && cat /tmp/k.p12' > "$dir/jabberx-release.p12" \
  || { rm -rf "$dir"; exit 1; }
base64 -w0 "$dir/jabberx-release.p12" > "$dir/SIGNING_KEYSTORE.txt"
echo "Готово: $dir"
echo "Секрет SIGNING_KEYSTORE: вміст файлу SIGNING_KEYSTORE.txt"
echo "Секрет SIGNING_PASSWORD: щойно введений пароль"
