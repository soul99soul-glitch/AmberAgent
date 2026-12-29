#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
src=${1:?Pass a local checkout of https://github.com/dkaraush/tinyasr}
revision=8bdecc4d2bdd3eb53f3c7961372f8b102ea86dd0
mkdir -p build
work=$(mktemp -d "$root/build/tinyasr.XXXXXX")
trap 'rm -rf "$work"' EXIT
export GIT_NO_LAZY_FETCH=1 GIT_ALLOW_PROTOCOL=file
git -C "$src" ls-tree -r --name-only "$revision" -- Cargo.toml src | while read -r file; do
    mkdir -p "$work/$(dirname "$file")"
    git -C "$src" show "$revision:$file" > "$work/$file"
done
# Smaller acoustic pieces inside each 5-minute window reduce peak working memory.
patch -d "$work" -p1 < native/tinyasr/file-window.patch
target=aarch64-linux-android
ndk=${ANDROID_NDK_HOME:-"${ANDROID_HOME:?}/ndk/27.0.12077973"}
bin="$ndk/toolchains/llvm/prebuilt/$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64/bin"
export CARGO_TARGET_DIR="$work/target"
export RUSTFLAGS="--remap-path-prefix=$work=/tinyasr"
cargo build --offline --manifest-path "$work/Cargo.toml" --release --target "$target"
rustc native/tinyasr/main.rs --edition 2024 --target "$target" --remap-path-prefix="$work=/tinyasr" \
  --extern "tinyasr=$work/target/$target/release/libtinyasr.rlib" \
  -C opt-level=3 -C panic=abort -C strip=symbols -C linker="$bin/aarch64-linux-android26-clang" \
  -C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384 -o "$work/tinyasr"
"$bin/llvm-readelf" -lW "$work/tinyasr" | awk '
  /Requesting program interpreter: \/system\/bin\/linker64/ { interp=1 }
  $1=="LOAD" { print; loads++; if ($NF!="0x4000") bad=1 }
  END { if (!loads || bad || !interp) exit 1 }'
install -m 644 "$work/tinyasr" app/src/main/jniLibs/arm64-v8a/libtinyasr.so
