#!/usr/bin/env bash
# Cross-compile the JPEG XL JNI decoder for arm64 Android and install it into the app's jniLibs.
# Requirements: Rust with the aarch64-linux-android target, Android NDK 28.2.13676358.
set -euo pipefail
cd "$(dirname "$0")"

export RUSTUP_HOME="${RUSTUP_HOME:-$HOME/.rustup}"
export CARGO_HOME="${CARGO_HOME:-$HOME/.cargo}"
export PATH="$CARGO_HOME/bin:$PATH"

ANDROID_HOME="${ANDROID_HOME:-$HOME/AppData/Local/Android/Sdk}"
NDK_VERSION="${NDK_VERSION:-28.2.13676358}"
NDKBIN="$ANDROID_HOME/ndk/$NDK_VERSION/toolchains/llvm/prebuilt/windows-x86_64/bin"
if [ ! -d "$NDKBIN" ]; then
  NDKBIN="$ANDROID_HOME/ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-x86_64/bin"
fi
CLANG="$NDKBIN/aarch64-linux-android26-clang"
if [ -f "$CLANG.cmd" ]; then CLANG="$CLANG.cmd"; fi

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CLANG"
export CC_aarch64_linux_android="$CLANG"
export CXX_aarch64_linux_android="$NDKBIN/aarch64-linux-android26-clang++.cmd"
export AR_aarch64_linux_android="$NDKBIN/llvm-ar.exe"
export RANLIB_aarch64_linux_android="$NDKBIN/llvm-ranlib.exe"
# 16 KB ELF segment alignment (Android 15+ / Play requirement), deterministic build id.
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS='-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,--build-id=sha1'

cargo build --target aarch64-linux-android --release
DEST="../../app/src/main/jniLibs/arm64-v8a"
mkdir -p "$DEST"
cp target/aarch64-linux-android/release/libmamimi_jxl.so "$DEST/libmamimi_jxl.so"
ls -lh "$DEST/libmamimi_jxl.so"
