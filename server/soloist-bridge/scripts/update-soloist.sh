#!/usr/bin/env bash
set -euo pipefail

# Host helper: refreshes the official Spotify Soloist binary inside ./data/bin/soloist
# (official builds expire 90 days after build date) and restarts soloist-bridge.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BRIDGE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"

cd "$BRIDGE_DIR"

if [[ ! -f ".env" ]]; then
  echo "[update-soloist] Missing $BRIDGE_DIR/.env. Copy .env.example to .env first." >&2
  exit 1
fi

if ! docker compose version >/dev/null 2>&1; then
  echo "[update-soloist] 'docker compose' (v2) is required on this host." >&2
  exit 1
fi

echo "[update-soloist] Updating official Spotify Soloist binary in ./data/bin/soloist ..."
docker compose run --rm --no-deps soloist-bridge update && docker compose restart soloist-bridge
