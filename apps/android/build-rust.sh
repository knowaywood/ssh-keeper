#!/usr/bin/env bash
set -euo pipefail
app="$(cd "$(dirname "$0")" && pwd)"
out="$(cd "$app/../.." && pwd)/target/android"
export CARGO_TARGET_DIR="$app/src-tauri/target"
export WRY_ANDROID_PACKAGE=io.sshkeeper.mobile WRY_ANDROID_LIBRARY=ssh_keeper_mobile
export WRY_ANDROID_KOTLIN_FILES_OUT_DIR="$out/kotlin"
mkdir -p "$WRY_ANDROID_KOTLIN_FILES_OUT_DIR"
bin="$NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
cd "${CARGO_WORKING_DIR:-$app/src-tauri}"
abi="${KEEPER_ANDROID_ABI:-arm64-v8a}"
case "$abi" in
  arm64-v8a) arch=aarch64 ;;
  x86_64) arch=x86_64 ;;
  *) echo "Unsupported Android ABI: $abi" >&2; exit 1 ;;
esac
compiler="$bin/$arch-linux-android30-clang"
export "CC_${arch}_linux_android=$compiler" "AR_${arch}_linux_android=$bin/llvm-ar"
export "CARGO_TARGET_${arch^^}_LINUX_ANDROID_LINKER=$compiler"
export "CARGO_TARGET_${arch^^}_LINUX_ANDROID_RUSTFLAGS=-C link-arg=-Wl,-z,max-page-size=16384"
cargo build --release --target "$arch-linux-android" --manifest-path "$app/src-tauri/Cargo.toml" --features tauri/custom-protocol
mkdir -p "$out/jniLibs/$abi"
cp "$app/src-tauri/target/$arch-linux-android/release/libssh_keeper_mobile.so" "$out/jniLibs/$abi/"
