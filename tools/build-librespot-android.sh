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
PATCHED_LIBRESPOT_DIR="$CRATE_DIR/target/patched-librespot"
CARGO_LOCK_BACKUP=""

restore_cargo_lock() {
  if [[ -n "$CARGO_LOCK_BACKUP" && -f "$CARGO_LOCK_BACKUP" ]]; then
    cp "$CARGO_LOCK_BACKUP" "$CRATE_DIR/Cargo.lock"
    rm -f "$CARGO_LOCK_BACKUP"
  fi
}
trap restore_cargo_lock EXIT

prepare_patched_librespot() {
  cargo fetch --manifest-path "$CRATE_DIR/Cargo.toml"

  local cargo_home="${CARGO_HOME:-$HOME/.cargo}"
  local src_dir
  src_dir="$(find "$cargo_home/git/checkouts" -maxdepth 2 -type d -name '15e02e8' 2>/dev/null | head -n 1)"
  if [[ -z "$src_dir" || ! -f "$src_dir/core/src/session.rs" || ! -f "$src_dir/core/src/config.rs" ]]; then
    echo "Error: Could not locate cached librespot rev 15e02e8 under $cargo_home/git/checkouts" >&2
    exit 1
  fi

  mkdir -p "$CRATE_DIR/target"
  if [[ ! -f "$PATCHED_LIBRESPOT_DIR/core/src/session.rs" ]] \
    || [[ ! -f "$PATCHED_LIBRESPOT_DIR/core/src/config.rs" ]] \
    || ! grep -q "Spotfurry: skipping process::exit(1)" "$PATCHED_LIBRESPOT_DIR/core/src/session.rs" \
    || ! grep -q "Spotfurry: align Android with Desktop Linux Keymaster" "$PATCHED_LIBRESPOT_DIR/core/src/config.rs"; then
    rm -rf "$PATCHED_LIBRESPOT_DIR"
    mkdir -p "$PATCHED_LIBRESPOT_DIR"
    cp -R "$src_dir"/. "$PATCHED_LIBRESPOT_DIR"/
    rm -rf "$PATCHED_LIBRESPOT_DIR/.git"

    python3 - "$PATCHED_LIBRESPOT_DIR/core/src/session.rs" "$PATCHED_LIBRESPOT_DIR/core/src/config.rs" <<'PY'
import sys
from pathlib import Path

session_rs = Path(sys.argv[1])
text = session_rs.read_text(encoding="utf-8")
old = """    fn check_catalogue(attributes: &UserAttributes) {
        if let Some(account_type) = attributes.get("type") {
            if account_type != "premium" {
                error!("librespot does not support {account_type:?} accounts.");
                info!("Please support Spotify and your artists and sign up for a premium account.");

                // TODO: logout instead of exiting
                exit(1);
            }
        }
    }"""
new = """    fn check_catalogue(attributes: &UserAttributes) {
        if let Some(account_type) = attributes.get("type") {
            if account_type != "premium" {
                error!("librespot does not support {account_type:?} accounts.");
                // Spotfurry: skipping process::exit(1) so Android UI rejects non-Premium cleanly.
                warn!("Spotfurry: skipping process::exit(1) on {account_type:?} account.");
            }
        }
    }"""
if old not in text:
    raise SystemExit("Expected check_catalogue exit(1) block not found in librespot session.rs")
session_rs.write_text(text.replace(old, new, 1), encoding="utf-8")

config_rs = Path(sys.argv[2])
config_text = config_rs.read_text(encoding="utf-8")
old_os = 'pub const OS: &str = std::env::consts::OS;'
new_os = 'pub const OS: &str = "linux"; // Spotfurry: align Android with Desktop Linux Keymaster client_token & login5'
if old_os not in config_text:
    raise SystemExit("Expected pub const OS line not found in librespot config.rs")
config_rs.write_text(config_text.replace(old_os, new_os, 1), encoding="utf-8")
PY
  fi
}

prepare_patched_librespot

if [[ -f "$CRATE_DIR/Cargo.lock" ]]; then
  CARGO_LOCK_BACKUP="$(mktemp)"
  cp "$CRATE_DIR/Cargo.lock" "$CARGO_LOCK_BACKUP"
fi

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
    cargo build --manifest-path "$CRATE_DIR/Cargo.toml" \
      --config "patch.\"https://github.com/librespot-org/librespot.git\".librespot-core.path=\"$PATCHED_LIBRESPOT_DIR/core\"" \
      --config "patch.\"https://github.com/librespot-org/librespot.git\".librespot-protocol.path=\"$PATCHED_LIBRESPOT_DIR/protocol\"" \
      --config "patch.\"https://github.com/librespot-org/librespot.git\".librespot-audio.path=\"$PATCHED_LIBRESPOT_DIR/audio\"" \
      --config "patch.\"https://github.com/librespot-org/librespot.git\".librespot-metadata.path=\"$PATCHED_LIBRESPOT_DIR/metadata\"" \
      --config "patch.\"https://github.com/librespot-org/librespot.git\".librespot-playback.path=\"$PATCHED_LIBRESPOT_DIR/playback\"" \
      --release --target "$target"

  mkdir -p "$JNILIBS_DIR/$abi"
  cp "$CRATE_DIR/target/$target/release/libspotfurry_librespot.so" "$JNILIBS_DIR/$abi/libspotfurry_librespot.so"
  ls -lh "$JNILIBS_DIR/$abi/libspotfurry_librespot.so"
}

IFS=',' read -ra ABI_LIST <<< "$ABIS"
for abi in "${ABI_LIST[@]}"; do
  build_abi "$abi"
done
