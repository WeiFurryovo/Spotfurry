#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CRATE_DIR="$ROOT_DIR/rust/spotfurry_librespot"
JNILIBS_DIR="$ROOT_DIR/app/src/main/jniLibs"
API_LEVEL="${ANDROID_API_LEVEL:-26}"

if [[ -n "${ANDROID_NDK_HOME:-}" && -d "$ANDROID_NDK_HOME" ]]; then
  NDK_DIR="$ANDROID_NDK_HOME"
elif [[ -n "${ANDROID_HOME:-}" && -d "$ANDROID_HOME/ndk" ]]; then
  NDK_DIR="$(ls -d "$ANDROID_HOME/ndk"/* | sort -V | tail -n 1)"
elif [[ -n "${ANDROID_SDK_ROOT:-}" && -d "$ANDROID_SDK_ROOT/ndk" ]]; then
  NDK_DIR="$(ls -d "$ANDROID_SDK_ROOT/ndk"/* | sort -V | tail -n 1)"
else
  echo "Error: Android NDK not found. Set ANDROID_NDK_HOME or install NDK under ANDROID_HOME/ndk." >&2
  exit 1
fi

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
case "$HOST_OS" in
  linux) HOST_TAG="linux-x86_64" ;;
  darwin) HOST_TAG="darwin-x86_64" ;;
  *) echo "Unsupported host OS: $HOST_OS" >&2; exit 1 ;;
esac

TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG/bin"
if [[ ! -d "$TOOLCHAIN" ]]; then
  echo "Error: NDK LLVM toolchain not found at $TOOLCHAIN" >&2
  exit 1
fi

ABIS="${1:-armeabi-v7a,arm64-v8a}"

build_abi() {
  local abi="$1"
  local target=""
  local clang_prefix=""
  local env_target=""
  local extra_rustflags=""

  case "$abi" in
    armeabi-v7a)
      target="armv7-linux-androideabi"
      clang_prefix="armv7a-linux-androideabi${API_LEVEL}"
      env_target="armv7_linux_androideabi"
      ;;
    arm64-v8a)
      target="aarch64-linux-android"
      clang_prefix="aarch64-linux-android${API_LEVEL}"
      env_target="aarch64_linux_android"
      extra_rustflags="-C link-arg=-Wl,-z,max-page-size=16384"
      ;;
    *)
      echo "Unsupported ABI: $abi" >&2
      exit 1
      ;;
  esac

  local cc="$TOOLCHAIN/${clang_prefix}-clang"
  local ar="$TOOLCHAIN/llvm-ar"
  local upper_target
  upper_target="$(echo "$env_target" | tr '[:lower:]' '[:upper:]')"

  echo "==> Building libspotfurry_librespot.so for $abi ($target) using $NDK_DIR"
  env \
    "CC_${env_target}=$cc" \
    "AR_${env_target}=$ar" \
    "CARGO_TARGET_${upper_target}_LINKER=$cc" \
    "CARGO_TARGET_${upper_target}_AR=$ar" \
    "CARGO_TARGET_${upper_target}_RUSTFLAGS=$extra_rustflags" \
    cargo build --manifest-path "$CRATE_DIR/Cargo.toml" --release --target "$target"

  mkdir -p "$JNILIBS_DIR/$abi"
  cp "$CRATE_DIR/target/$target/release/libspotfurry_librespot.so" "$JNILIBS_DIR/$abi/libspotfurry_librespot.so"
  ls -lh "$JNILIBS_DIR/$abi/libspotfurry_librespot.so"
}

IFS=',' read -ra ABI_LIST <<< "$ABIS"
for abi in "${ABI_LIST[@]}"; do
  build_abi "$abi"
done
