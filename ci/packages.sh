#!/bin/bash
# Пакети для збірки в ubuntu:26.04. Той самий набір в образі Docker і в GitHub Actions.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get update -q
apt-get install -y -q --no-install-recommends \
      git git-lfs ca-certificates curl wget unzip zip xz-utils sed make perl python3 \
      gnupg ncurses-bin openjdk-25-jdk-headless nasm rustup gcc g++ libc6-dev clang \
      autoconf automake libtool pkg-config file cmake protobuf-compiler libclang-dev
git lfs install --system
git config --system --add safe.directory '*'
rm -rf /var/lib/apt/lists/*
