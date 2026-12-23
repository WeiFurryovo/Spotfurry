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
  if [[ -z "$src_dir" \
    || ! -f "$src_dir/core/src/session.rs" \
    || ! -f "$src_dir/core/src/config.rs" \
    || ! -f "$src_dir/core/src/audio_key.rs" \
    || ! -f "$src_dir/playback/src/player.rs" ]]; then
    echo "Error: Could not locate cached librespot rev 15e02e8 under $cargo_home/git/checkouts" >&2
    exit 1
  fi

  mkdir -p "$CRATE_DIR/target"
  if [[ ! -f "$PATCHED_LIBRESPOT_DIR/core/src/session.rs" ]] \
    || [[ ! -f "$PATCHED_LIBRESPOT_DIR/core/src/config.rs" ]] \
    || [[ ! -f "$PATCHED_LIBRESPOT_DIR/core/src/audio_key.rs" ]] \
    || [[ ! -f "$PATCHED_LIBRESPOT_DIR/playback/src/player.rs" ]] \
    || ! grep -q "Spotfurry: skipping process::exit(1)" "$PATCHED_LIBRESPOT_DIR/core/src/session.rs" \
    || ! grep -q "Spotfurry: align Android with Desktop Linux Keymaster" "$PATCHED_LIBRESPOT_DIR/core/src/config.rs" \
    || ! grep -q "Spotfurry: raise AP audio key timeout to 5000ms" "$PATCHED_LIBRESPOT_DIR/core/src/audio_key.rs" \
    || ! grep -q "Spotfurry: fail fast on encrypted tracks when audio key is unavailable" "$PATCHED_LIBRESPOT_DIR/playback/src/player.rs"; then
    rm -rf "$PATCHED_LIBRESPOT_DIR"
    mkdir -p "$PATCHED_LIBRESPOT_DIR"
    cp -R "$src_dir"/. "$PATCHED_LIBRESPOT_DIR"/
    rm -rf "$PATCHED_LIBRESPOT_DIR/.git"

    python3 - \
      "$PATCHED_LIBRESPOT_DIR/core/src/session.rs" \
      "$PATCHED_LIBRESPOT_DIR/core/src/config.rs" \
      "$PATCHED_LIBRESPOT_DIR/core/src/audio_key.rs" \
      "$PATCHED_LIBRESPOT_DIR/playback/src/player.rs" <<'PY'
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

audio_key_rs = Path(sys.argv[3])
audio_key_text = audio_key_rs.read_text(encoding="utf-8")
old_aes_err = """            PacketType::AesKeyError => {
                error!(
                    "error audio key {:x} {:x}",
                    data.as_ref()[0],
                    data.as_ref()[1]
                );
                sender
                    .send(Err(AudioKeyError::AesKey.into()))
                    .map_err(|_| AudioKeyError::Channel)?
            }"""
new_aes_err = """            PacketType::AesKeyError => {
                let code0 = data.as_ref().first().copied().unwrap_or(0);
                let code1 = data.as_ref().get(1).copied().unwrap_or(0);
                error!("error audio key {:x} {:x}", code0, code1);
                let err = if code0 == 0 && code1 == 2 {
                    Error::resource_exhausted(AudioKeyError::AesKey)
                } else {
                    AudioKeyError::AesKey.into()
                };
                sender
                    .send(Err(err))
                    .map_err(|_| AudioKeyError::Channel)?
            }"""
if old_aes_err not in audio_key_text:
    raise SystemExit("Expected AesKeyError arm not found in librespot audio_key.rs")
audio_key_text = audio_key_text.replace(old_aes_err, new_aes_err, 1)

old_request = """    pub async fn request(&self, track: SpotifyId, file: FileId) -> Result<AudioKey, Error> {
        let (tx, rx) = oneshot::channel();

        let seq = self.lock(move |inner| {
            let seq = inner.sequence.get();
            inner.pending.insert(seq, tx);
            seq
        });

        self.send_key_request(seq, track, file)?;
        const KEY_RESPONSE_TIMEOUT: Duration = Duration::from_millis(1500);
        match tokio::time::timeout(KEY_RESPONSE_TIMEOUT, rx).await {
            Err(_) => {
                error!("Audio key response timeout");
                Err(AudioKeyError::Timeout.into())
            }
            Ok(k) => k?,
        }
    }"""
new_request = """    pub async fn request(&self, track: SpotifyId, file: FileId) -> Result<AudioKey, Error> {
        // Spotfurry: raise AP audio key timeout to 5000ms and retry once on transient rate-limit (0 2).
        const KEY_RESPONSE_TIMEOUT: Duration = Duration::from_millis(5000);
        const RATE_LIMIT_BACKOFF: Duration = Duration::from_millis(600);
        const MAX_RATE_LIMIT_RETRIES: u8 = 1;

        let mut attempt: u8 = 0;
        loop {
            let (tx, rx) = oneshot::channel();

            let seq = self.lock(move |inner| {
                let seq = inner.sequence.get();
                inner.pending.insert(seq, tx);
                seq
            });

            if let Err(err) = self.send_key_request(seq, track, file) {
                self.lock(|inner| {
                    inner.pending.remove(&seq);
                });
                return Err(err);
            }

            match tokio::time::timeout(KEY_RESPONSE_TIMEOUT, rx).await {
                Err(_) => {
                    self.lock(|inner| {
                        inner.pending.remove(&seq);
                    });
                    error!("Audio key response timeout");
                    return Err(AudioKeyError::Timeout.into());
                }
                Ok(k) => match k? {
                    Ok(key) => return Ok(key),
                    Err(err) => {
                        if err.kind == crate::error::ErrorKind::ResourceExhausted
                            && attempt < MAX_RATE_LIMIT_RETRIES
                        {
                            attempt += 1;
                            warn!("Audio key rate-limited (0 2), retrying once after 600ms");
                            tokio::time::sleep(RATE_LIMIT_BACKOFF).await;
                            continue;
                        }
                        return Err(err);
                    }
                },
            }
        }
    }"""
if old_request not in audio_key_text:
    raise SystemExit("Expected request() block not found in librespot audio_key.rs")
audio_key_rs.write_text(audio_key_text.replace(old_request, new_request, 1), encoding="utf-8")

player_rs = Path(sys.argv[4])
player_text = player_rs.read_text(encoding="utf-8")
old_player = """            let encrypted_file = match encrypted_file.await {
                Ok(encrypted_file) => encrypted_file,
                Err(e) => {
                    error!("Unable to load encrypted file: {e:?}");
                    return None;
                }
            };

            let is_cached = encrypted_file.is_cached();

            let stream_loader_controller = encrypted_file.get_stream_loader_controller().ok()?;

            // Not all audio files are encrypted. If we can't get a key, try loading the track
            // without decryption. If the file was encrypted after all, the decoder will fail
            // parsing and bail out, so we should be safe from outputting ear-piercing noise.
            let key = match self.session.audio_key().request(track_id, file_id).await {
                Ok(key) => Some(key),
                Err(e) => {
                    warn!("Unable to load key, continuing without decryption: {e}");
                    None
                }
            };"""
new_player = """            let mut encrypted_file = match encrypted_file.await {
                Ok(encrypted_file) => encrypted_file,
                Err(e) => {
                    error!("Unable to load encrypted file: {e:?}");
                    return None;
                }
            };

            let is_cached = encrypted_file.is_cached();

            let stream_loader_controller = encrypted_file.get_stream_loader_controller().ok()?;
            let file_size = stream_loader_controller.len() as u64;

            // Not all audio files are encrypted. If we can't get a key, verify whether the file
            // begins with a known plaintext container header before attempting to decode it.
            // Spotfurry: fail fast on encrypted tracks when audio key is unavailable (PR #1869).
            let key = match self.session.audio_key().request(track_id, file_id).await {
                Ok(key) => Some(key),
                Err(e) => {
                    let mut is_plaintext = false;
                    let mut magic = [0u8; 4];
                    if file_size >= 4
                        && encrypted_file.seek(SeekFrom::Start(0)).is_ok()
                        && encrypted_file.read_exact(&mut magic).is_ok()
                        && (magic == *b"OggS" || magic.starts_with(b"ID3") || magic == *b"fLaC")
                    {
                        is_plaintext = true;
                    }
                    if !is_plaintext
                        && file_size > SPOTIFY_OGG_HEADER_END
                        && encrypted_file
                            .seek(SeekFrom::Start(SPOTIFY_OGG_HEADER_END))
                            .is_ok()
                        && encrypted_file.read_exact(&mut magic).is_ok()
                        && (magic == *b"OggS" || magic.starts_with(b"ID3") || magic == *b"fLaC")
                    {
                        is_plaintext = true;
                    }
                    let _ = encrypted_file.seek(SeekFrom::Start(0));

                    if !is_plaintext {
                        error!("Audio key unavailable for encrypted track: {e}");
                        stream_loader_controller.close();
                        return None;
                    }
                    warn!("Unable to load key, continuing without decryption: {e}");
                    None
                }
            };"""
if old_player not in player_text:
    raise SystemExit("Expected audio_key request block not found in librespot player.rs")
player_rs.write_text(player_text.replace(old_player, new_player, 1), encoding="utf-8")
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
