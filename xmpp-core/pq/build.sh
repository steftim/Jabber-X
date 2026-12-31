#!/bin/bash
# Збирає libjabberx_pq: build.sh КАТАЛОГ АРХІТЕКТУРА… (arm64-v8a armeabi-v7a x86_64 x86 host)
# NDK: каталог потрібної версії NDK; cargo і rustc беруться з PATH. Обидва задає BuildPqTask.
set -euo pipefail
cd "$(dirname "$0")"
out=$1; shift
ndk=$(echo "${NDK:?}"/toolchains/llvm/prebuilt/*/bin)
[ -d "$ndk" ] || { echo "Немає компілятора в $NDK" >&2; exit 1; }
one() {
  local abi=$1 target clang api=21 lib=libjabberx_pq.so dir="${CARGO_TARGET_DIR:-target}"
  case $abi in
    arm64-v8a) target=aarch64-linux-android clang=$target ;;
    armeabi-v7a) target=armv7-linux-androideabi clang=armv7a-linux-androideabi ;;
    x86_64) target=x86_64-linux-android clang=$target ;;
    x86) target=i686-linux-android clang=$target ;;
    host) target=$(rustc -vV | sed -n 's/^host: //p') clang=
      case $target in *-apple-*) lib=libjabberx_pq.dylib ;; *-windows-*) lib=jabberx_pq.dll ;; esac ;;
    *) echo "Невідома архітектура: $abi" >&2; return 1 ;;
  esac
  local -a set=("CARGO_TARGET_DIR=$dir/$abi")
  if [ -n "$clang" ]; then
    local name=${target//-/_}
    set+=("CC_$name=$ndk/$clang$api-clang" "AR_$name=$ndk/llvm-ar" "CARGO_TARGET_${name^^}_LINKER=$ndk/$clang$api-clang"
      # Сторінки по 16 КБ на нових пристроях
      "CARGO_TARGET_${name^^}_RUSTFLAGS=-Clink-arg=-Wl,-z,max-page-size=16384 -Clink-arg=-Wl,-z,common-page-size=16384")
  fi
  env "${set[@]}" cargo build --release --locked --quiet --target "$target"
  mkdir -p "$out/$abi"
  cmp -s "$dir/$abi/$target/release/$lib" "$out/$abi/$lib" || cp "$dir/$abi/$target/release/$lib" "$out/$abi/"
}
pids=()
for abi in "$@"; do one "$abi" & pids+=($!); done
for p in "${pids[@]}"; do wait "$p"; done
