#!/bin/bash
# Builds from source: the speech engine of "Write down what I say", tinyasr (Rust, Apache 2.0, no dependencies) with the small bridge speech_jni.c,
# and the fast steps of Daylog's own two engines, search by meaning and photo to calories (cores/, Rust).
#   engine/build.sh            all of it, into engine/out
#   engine/build.sh web        only the files for the pages (a browser), no NDK needed
# Needs rustup (rust-toolchain.toml names the version and the targets) and, for Android, the NDK: ANDROID_NDK_HOME or NDK.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd); out=$here/out; api=24; what=${1:-all}
export CARGO_TARGET_DIR=$here/target CARGO_NET_OFFLINE=true
remap="--remap-path-prefix=$HOME=/home --remap-path-prefix=$here=/src"   # the last one that fits counts
mkdir -p "$out/web" "$out/cores"

wasm() {   # name, processor features
  ( cd "$here" && RUSTFLAGS="-C target-feature=$2 -C strip=symbols $remap" CARGO_TARGET_DIR=$here/target/$1 cargo build --locked --release -p tinyasr-web --target wasm32-unknown-unknown )
  cp "$here/target/$1/wasm32-unknown-unknown/release/tinyasr_web.wasm" "$out/web/$1.wasm"
}
wasm speech-engine +simd128
wasm speech-engine-relaxed +simd128,+relaxed-simd
core() {   # name, processor features, what is in it. The pages use the memory from 65536 up, so all of ours (a small stack) stays below
  ( cd "$here" && RUSTFLAGS="-C target-feature=$2 -C strip=symbols -C link-arg=-zstack-size=16384 -C link-arg=--initial-memory=65536 $remap" CARGO_TARGET_DIR=$here/target/$1 \
      cargo build --locked --release -p daylog-cores --features "$3" --target wasm32-unknown-unknown )
  cp "$here/target/$1/wasm32-unknown-unknown/release/daylog_cores.wasm" "$out/cores/$1.wasm"
}
core words +simd128 ''
core words-dot +simd128,+relaxed-simd ''
core eye +simd128 eye
core eye-dot +simd128,+relaxed-simd eye

if [ "$what" != web ]; then
  ndk=${NDK:-${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}}; [ -d "$ndk" ] || { echo "Set ANDROID_NDK_HOME to the folder of the Android NDK."; exit 1; }
  bin=$(echo "$ndk"/toolchains/llvm/prebuilt/*/bin)
  so() {   # folder of the ABI, Rust's name for it, clang's name for it, extra flags for Rust
    ( cd "$here" && RUSTFLAGS="${4:-} $remap" CARGO_PROFILE_RELEASE_LTO=thin cargo rustc --locked --release -p tinyasr --lib --crate-type staticlib --features c-api --target "$2" )
    mkdir -p "$out/jniLibs/$1"
    "$bin/$3$api-clang" -O2 -Wall -Wextra -Werror -fvisibility=hidden -fPIC -shared -ffile-prefix-map="$here"=/src -I"$here/tinyasr/include" \
      "$here/speech_jni.c" "$here/target/$2/release/libtinyasr.a" -o "$out/jniLibs/$1/libdaylogspeech.so" -lm -ldl -llog \
      -Wl,--no-undefined -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -Wl,--build-id=none -Wl,-s
    # it never asks for the network
    if "$bin/llvm-nm" -D --undefined-only "$out/jniLibs/$1/libdaylogspeech.so" | grep -wE 'socket|connect|getaddrinfo|sendto'; then exit 1; fi
  }
  so arm64-v8a aarch64-linux-android aarch64-linux-android
  so armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi '-C target-feature=+neon'
  so x86_64 x86_64-linux-android x86_64-linux-android
fi
( cd "$out" && find . -type f \( -name '*.so' -o -name '*.wasm' \) -exec ls -l {} + && { command -v sha256sum >/dev/null && find . -type f \( -name '*.so' -o -name '*.wasm' \) -exec sha256sum {} + || true; } )
