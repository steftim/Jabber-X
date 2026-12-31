#!/bin/bash
# Завантажує підмодулі та об'єкти LFS. Запускати з кореня репозиторію.
set -euo pipefail
git submodule update --init --depth 1 --jobs 12
# З tdlib потрібні готові бібліотеки OpenSSL і версії джерел. Підмодулі самого OpenSSL
# (boringssl, набори для фазингу тощо) великі й у збірці не беруть участі.
git submodule foreach --quiet '
  if [ "$sm_path" = tdlib ]; then git submodule update --init --depth 1 --jobs 2
  else git submodule update --init --recursive --depth 1 --jobs 12; fi'
git submodule foreach --recursive --quiet 'git lfs pull'
if git submodule status --recursive | grep -E '^[-+]' | grep -v ' tdlib/source/'; then echo "Підмодулі не готові" >&2; exit 1; fi
test -e tdlib/source/td/.git && test -e tdlib/source/openssl/.git
echo SOURCE_OK
