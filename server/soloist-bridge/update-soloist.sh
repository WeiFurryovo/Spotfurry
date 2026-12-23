#!/usr/bin/env bash
set -euo pipefail

# Downloads the official Spotify Soloist Linux binary directly from Spotify's
# published CDN (Spotify forbids redistributing the binary).
# Reference: https://developer.spotify.com/personal/documentation/soloist/reference/downloads-and-updates

SOLOIST_BIN="${SOLOIST_BIN:-/data/bin/soloist}"
EXPIRED_MARKER="${SOLOIST_EXPIRED_MARKER:-/tmp/soloist-expired}"
ARCH="$(uname -m)"

case "$ARCH" in
  x86_64|amd64)
    URL="https://soloist-builds.spotifycdn.com/soloist_release_x86_64.tar.gz"
    ;;
  aarch64|arm64)
    URL="https://soloist-builds.spotifycdn.com/soloist_release_arm64.tar.gz"
    ;;
  armv7l|armhf)
    URL="https://soloist-builds.spotifycdn.com/soloist_release_arm32.tar.gz"
    ;;
  *)
    echo "[update-soloist] Unsupported architecture: $ARCH" >&2
    exit 1
    ;;
esac

mkdir -p "$(dirname "$SOLOIST_BIN")"
TMP_DIR="$(mktemp -d)"
STAGING=""
cleanup() {
  rm -rf "$TMP_DIR"
  if [[ -n "$STAGING" && -e "$STAGING" ]]; then
    rm -f "$STAGING"
  fi
}
trap cleanup EXIT

echo "[update-soloist] Downloading official Spotify Soloist ($ARCH) from $URL ..."
# --http1.1 avoids occasional HTTP/2 PROTOCOL_ERROR mid-stream aborts on Spotify CDN.
curl --http1.1 --fail --location --retry 3 --retry-delay 2 \
  --connect-timeout 15 --max-time 180 \
  -o "$TMP_DIR/soloist.tar.gz" "$URL"

tar -xzf "$TMP_DIR/soloist.tar.gz" -C "$TMP_DIR"

EXTRACTED="$(find "$TMP_DIR" -maxdepth 3 -type f -name 'soloist' | head -n 1)"
if [[ -z "$EXTRACTED" ]]; then
  echo "[update-soloist] Could not locate 'soloist' binary inside downloaded archive." >&2
  exit 1
fi

STAGING="${SOLOIST_BIN}.new.$$"
cp "$EXTRACTED" "$STAGING"
chmod 755 "$STAGING"

# Validate executable before replacing the live binary.
VERSION_OUT="$("$STAGING" --version)"
mv -f "$STAGING" "$SOLOIST_BIN"
STAGING=""

rm -f "$EXPIRED_MARKER"
echo "[update-soloist] Installed: $SOLOIST_BIN"
echo "$VERSION_OUT"
