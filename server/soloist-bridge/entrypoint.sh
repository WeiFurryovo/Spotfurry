#!/usr/bin/env bash
set -euo pipefail

MODE="${1:-serve}"
SOLOIST_BIN="${SOLOIST_BIN:-/data/bin/soloist}"
SOLOIST_DATA_DIR="${SOLOIST_DATA_DIR:-/data/soloist}"
SOLOIST_CACHE_DIR="${SOLOIST_CACHE_DIR:-/data/cache}"
SOLOIST_DEVICE_NAME="${SOLOIST_DEVICE_NAME:-Spotfurry Cloud}"
SOLOIST_WS_HOST="${SOLOIST_WS_HOST:-127.0.0.1}"
SOLOIST_WS_PORT="${SOLOIST_WS_PORT:-9090}"
SOLOIST_CACHE_SIZE_MB="${SOLOIST_CACHE_SIZE_MB:-256}"
EXPIRED_MARKER="${SOLOIST_EXPIRED_MARKER:-/tmp/soloist-expired}"
ZC_ENDPOINT_FILE="${SOLOIST_ZC_FILE:-/tmp/soloist-zc}"
XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/tmp/pulse-runtime}"
export XDG_RUNTIME_DIR

# When started as root (default), fix ownership on host bind mounts under /data
# and then drop privileges permanently to uid 10001 (soloist).
if [[ "$(id -u)" -eq 0 ]]; then
  mkdir -p "$(dirname "$SOLOIST_BIN")" "$SOLOIST_DATA_DIR" "$SOLOIST_CACHE_DIR" "$XDG_RUNTIME_DIR" /home/soloist/.config/pulse
  if [[ -d /data ]]; then
    chmod 755 /data
  fi
  chown -R soloist:soloist "$(dirname "$SOLOIST_BIN")" "$SOLOIST_DATA_DIR" "$SOLOIST_CACHE_DIR" "$XDG_RUNTIME_DIR" /home/soloist/.config/pulse
  chmod 700 "$XDG_RUNTIME_DIR" "$SOLOIST_DATA_DIR"
  export HOME=/home/soloist USER=soloist LOGNAME=soloist
  exec setpriv --reuid=soloist --regid=soloist --init-groups -- "$0" "$@"
fi

mkdir -p "$(dirname "$SOLOIST_BIN")" "$SOLOIST_DATA_DIR" "$SOLOIST_CACHE_DIR" "$XDG_RUNTIME_DIR" "${HOME}/.config/pulse"
chmod 700 "$XDG_RUNTIME_DIR" "$SOLOIST_DATA_DIR" 2>/dev/null || true

if [[ "$SOLOIST_CACHE_SIZE_MB" =~ ^[0-9]+$ ]]; then
  if (( SOLOIST_CACHE_SIZE_MB > 0 && SOLOIST_CACHE_SIZE_MB < 100 )); then
    echo "[entrypoint] SOLOIST_CACHE_SIZE_MB=$SOLOIST_CACHE_SIZE_MB is below Soloist minimum (100 MB); clamping to 100." >&2
    SOLOIST_CACHE_SIZE_MB=100
  fi
else
  echo "[entrypoint] Invalid SOLOIST_CACHE_SIZE_MB='$SOLOIST_CACHE_SIZE_MB'; defaulting to 256." >&2
  SOLOIST_CACHE_SIZE_MB=256
fi

PULSE_PID=""
SOLOIST_PID=""
SUPERVISOR_PID=""
BRIDGE_PID=""
CLEANED_UP=0

ensure_soloist_binary() {
  if [[ ! -x "$SOLOIST_BIN" ]]; then
    echo "[entrypoint] Soloist binary missing at $SOLOIST_BIN; fetching official build..."
    /app/update-soloist.sh
  fi
}

ensure_api_key() {
  local clean_key="${SOLOIST_API_KEY:-}"
  clean_key="${clean_key//$'\r'/}"
  clean_key="${clean_key#"${clean_key%%[![:space:]]*}"}"
  clean_key="${clean_key%"${clean_key##*[![:space:]]}"}"
  if [[ -z "$clean_key" ]]; then
    return 0
  fi
  echo "[entrypoint] Ensuring Soloist API key is saved in $SOLOIST_DATA_DIR ..."
  local rc=0
  printf '%s\n' "$clean_key" | "$SOLOIST_BIN" setup-api-key --data-dir "$SOLOIST_DATA_DIR" || rc=$?
  if [[ "$rc" -eq 10 ]]; then
    echo "[entrypoint] Soloist build expired (exit code 10) while saving API key." >&2
    printf 'expired\n' > "$EXPIRED_MARKER"
    return 10
  elif [[ "$rc" -ne 0 ]]; then
    echo "[entrypoint] setup-api-key failed with exit code $rc." >&2
    return "$rc"
  fi
  return 0
}

start_pulseaudio() {
  echo "[entrypoint] Starting headless PulseAudio (null-sink: spotfurry)..."
  # Remove stale socket/pid files left by unclean restarts (container PID reuse).
  rm -rf "${XDG_RUNTIME_DIR}/pulse"
  pulseaudio \
    --daemonize=no \
    --disallow-exit \
    --exit-idle-time=-1 \
    --realtime=no \
    --high-priority=no \
    --log-target=stderr \
    --log-level=notice \
    --file=/app/default.pa \
    -n &
  PULSE_PID=$!

  for _ in $(seq 1 40); do
    if ! kill -0 "$PULSE_PID" 2>/dev/null; then
      echo "[entrypoint] PulseAudio exited unexpectedly during startup." >&2
      return 1
    fi
    if pactl info >/dev/null 2>&1; then
      echo "[entrypoint] PulseAudio ready (default sink: $(pactl get-default-sink 2>/dev/null || echo spotfurry))."
      return 0
    fi
    sleep 0.2
  done
  echo "[entrypoint] PulseAudio failed to become ready in time." >&2
  return 1
}

if [[ "$MODE" == "update" ]]; then
  exec /app/update-soloist.sh
fi

ensure_soloist_binary

if [[ "$MODE" == "pair" ]]; then
  rm -f "$EXPIRED_MARKER"
  API_KEY_RC=0
  ensure_api_key || API_KEY_RC=$?
  if [[ "$API_KEY_RC" -eq 10 ]]; then
    echo "[entrypoint] Soloist build expired (exit code 10). Run ./scripts/update-soloist.sh first." >&2
    exit 10
  elif [[ "$API_KEY_RC" -ne 0 ]]; then
    exit "$API_KEY_RC"
  fi

  cleanup_pair() {
    if [[ "$CLEANED_UP" -eq 1 ]]; then
      return 0
    fi
    CLEANED_UP=1
    if [[ -n "$SOLOIST_PID" ]]; then
      kill -TERM "$SOLOIST_PID" 2>/dev/null || true
    fi
    if [[ -n "$PULSE_PID" ]]; then
      kill -TERM "$PULSE_PID" 2>/dev/null || true
    fi
    if [[ -n "$SOLOIST_PID" ]]; then
      wait "$SOLOIST_PID" 2>/dev/null || true
    fi
    if [[ -n "$PULSE_PID" ]]; then
      wait "$PULSE_PID" 2>/dev/null || true
    fi
  }
  on_pair_signal() {
    local sig_rc="$1"
    trap '' INT TERM
    echo "[entrypoint] Received stop signal; shutting down pairing session..."
    cleanup_pair
    exit "$sig_rc"
  }
  trap 'on_pair_signal 130' INT
  trap 'on_pair_signal 143' TERM
  trap cleanup_pair EXIT

  start_pulseaudio
  echo "[entrypoint] ================================================================"
  echo "[entrypoint] Starting Spotify Soloist PAIRING mode as: $SOLOIST_DEVICE_NAME"
  echo "[entrypoint] Open the official Spotify app on the same LAN / ZeroTier network"
  echo "[entrypoint] and select \"$SOLOIST_DEVICE_NAME\" in the Connect device picker."
  echo "[entrypoint] ================================================================"
  set +e
  "$SOLOIST_BIN" \
    --device-name "$SOLOIST_DEVICE_NAME" \
    --data-dir "$SOLOIST_DATA_DIR" \
    --cache-dir "$SOLOIST_CACHE_DIR" \
    --pair \
    --verbose &
  SOLOIST_PID=$!
  wait "$SOLOIST_PID"
  PAIR_RC=$?
  SOLOIST_PID=""
  set -e
  cleanup_pair
  if [[ "$PAIR_RC" -eq 0 ]]; then
    echo "[entrypoint] Pairing succeeded! Session saved in $SOLOIST_DATA_DIR."
  elif [[ "$PAIR_RC" -eq 10 ]]; then
    echo "[entrypoint] Soloist build expired (exit code 10). Run ./scripts/update-soloist.sh first." >&2
  else
    echo "[entrypoint] Pairing exited with code $PAIR_RC." >&2
  fi
  exit "$PAIR_RC"
fi

if [[ "$MODE" != "serve" ]]; then
  exec "$@"
fi

CLEAN_TOKEN="${BRIDGE_TOKEN:-}"
CLEAN_TOKEN="${CLEAN_TOKEN//$'\r'/}"
if [[ -z "$CLEAN_TOKEN" || "${#CLEAN_TOKEN}" -lt 16 || "$CLEAN_TOKEN" == "replace-with-openssl-rand-hex-24" ]]; then
  echo "[entrypoint] ERROR: BRIDGE_TOKEN must be set (>= 16 chars, not placeholder). Generate one with: openssl rand -hex 24" >&2
  exit 1
fi
export BRIDGE_TOKEN="$CLEAN_TOKEN"

rm -f "$EXPIRED_MARKER" "$ZC_ENDPOINT_FILE" "$SOLOIST_DATA_DIR/ws.addr" "$SOLOIST_DATA_DIR/ws.port" "$SOLOIST_DATA_DIR/soloist.pid"

API_KEY_RC=0
ensure_api_key || API_KEY_RC=$?
if [[ "$API_KEY_RC" -ne 0 && "$API_KEY_RC" -ne 10 ]]; then
  exit "$API_KEY_RC"
fi

start_pulseaudio

is_soloist_paired() {
  [[ -s "$SOLOIST_DATA_DIR/cache/dbrts" && -d "$SOLOIST_DATA_DIR/settings" ]]
}

monitor_soloist_logs() {
  local filter_verbose="$1"
  local esc=$'\033'
  local line clean_line zc_port zc_path tmp_zc
  while IFS= read -r line || [[ -n "$line" ]]; do
    clean_line="${line//$'\r'/}"
    while [[ "$clean_line" =~ (${esc}\[[0-9\;]*[A-Za-z]) ]]; do
      clean_line="${clean_line//"${BASH_REMATCH[1]}"/}"
    done

    if [[ "$clean_line" =~ Started[[:space:]]+ZeroConf[[:space:]]+service[[:space:]]+on[[:space:]]+port[[:space:]]+([0-9]+)[[:space:]]+path[[:space:]]+(/[^[:space:]]+) ]]; then
      zc_port="${BASH_REMATCH[1]}"
      zc_path="${BASH_REMATCH[2]}"
      tmp_zc="${ZC_ENDPOINT_FILE}.tmp.${BASHPID:-$$}"
      printf '%s %s\n' "$zc_port" "$zc_path" > "$tmp_zc" && mv -f "$tmp_zc" "$ZC_ENDPOINT_FILE"
      echo "[soloist] ZeroConf pairing service ready on 127.0.0.1:${zc_port}${zc_path}"
      if [[ "$filter_verbose" == "1" ]]; then
        continue
      fi
    fi

    if [[ "$filter_verbose" == "1" ]]; then
      # Keep logs readable when --verbose was enabled solely to observe ZeroConf startup.
      if [[ "$clean_line" =~ ^[0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3}[[:space:]]+[IWEDV][[:space:]]+\[ ]]; then
        case "$clean_line" in
          *"soloist "*|*"client expires"*|*"api: websocket"*|*"ready, device_name="*|*"waiting for login"*|*" running"*|*"shutting down"*|*"zeroconf:"*|*"discovery_server:"*|*"No session to restore"*|*"Restoring session"*|*"logged in"*|*"Error:"*|*" E ["*|*" W ["*)
            printf '%s\n' "$clean_line"
            ;;
        esac
      else
        printf '%s\n' "$clean_line"
      fi
    else
      printf '%s\n' "$line"
    fi
  done
}

run_soloist_supervisor() {
  local child_pid=""
  local reader_pid=""
  local sleep_pid=""
  local log_fifo="/tmp/soloist-log.${BASHPID:-$$}.fifo"

  stop_supervisor() {
    trap '' INT TERM
    [[ -n "$sleep_pid" ]] && kill "$sleep_pid" 2>/dev/null || true
    if [[ -n "$child_pid" ]]; then
      kill -TERM "$child_pid" 2>/dev/null || true
      wait "$child_pid" 2>/dev/null || true
      child_pid=""
    fi
    if [[ -n "$reader_pid" ]]; then
      kill -TERM "$reader_pid" 2>/dev/null || true
      wait "$reader_pid" 2>/dev/null || true
      reader_pid=""
    fi
    rm -f "$log_fifo" "$ZC_ENDPOINT_FILE"
    exit 0
  }
  trap stop_supervisor INT TERM

  while true; do
    rm -f "$ZC_ENDPOINT_FILE" "$log_fifo"
    if [[ ! -x "$SOLOIST_BIN" ]]; then
      echo "[soloist] Binary missing; waiting 5s..."
      sleep 5 &
      sleep_pid=$!
      wait "$sleep_pid" 2>/dev/null || true
      sleep_pid=""
      continue
    fi

    local soloist_args=(
      --device-name "$SOLOIST_DEVICE_NAME"
      --data-dir "$SOLOIST_DATA_DIR"
      --cache-dir "$SOLOIST_CACHE_DIR"
      --cache-size "$SOLOIST_CACHE_SIZE_MB"
      --initial-volume 100
      --ws "${SOLOIST_WS_HOST}:${SOLOIST_WS_PORT}"
    )
    local filter_verbose="0"
    if [[ "${SOLOIST_VERBOSE:-0}" == "1" ]]; then
      soloist_args+=(--verbose)
    elif ! is_soloist_paired; then
      soloist_args+=(--verbose)
      filter_verbose="1"
    fi

    echo "[soloist] Launching $SOLOIST_BIN (device=$SOLOIST_DEVICE_NAME, ws=${SOLOIST_WS_HOST}:${SOLOIST_WS_PORT})..."
    mkfifo "$log_fifo"
    set +e
    monitor_soloist_logs "$filter_verbose" < "$log_fifo" &
    reader_pid=$!
    "$SOLOIST_BIN" "${soloist_args[@]}" >"$log_fifo" 2>&1 &
    child_pid=$!
    wait "$child_pid"
    RC=$?
    child_pid=""
    if [[ -n "$reader_pid" ]]; then
      wait "$reader_pid" 2>/dev/null || true
      reader_pid=""
    fi
    rm -f "$log_fifo" "$ZC_ENDPOINT_FILE"
    set -e

    if [[ "$RC" -eq 10 ]]; then
      echo "[soloist] Build expired (exit code 10)! Run ./scripts/update-soloist.sh to download a fresh build." >&2
      printf 'expired\n' > "$EXPIRED_MARKER"
      sleep 30 &
      sleep_pid=$!
      wait "$sleep_pid" 2>/dev/null || true
      sleep_pid=""
    else
      rm -f "$EXPIRED_MARKER"
      echo "[soloist] Exited with code $RC; restarting in 3s..." >&2
      sleep 3 &
      sleep_pid=$!
      wait "$sleep_pid" 2>/dev/null || true
      sleep_pid=""
    fi
  done
}

run_soloist_supervisor &
SUPERVISOR_PID=$!

cleanup() {
  if [[ "$CLEANED_UP" -eq 1 ]]; then
    return 0
  fi
  CLEANED_UP=1
  echo "[entrypoint] Shutting down..."
  [[ -n "$BRIDGE_PID" ]] && kill -TERM "$BRIDGE_PID" 2>/dev/null || true
  [[ -n "$SUPERVISOR_PID" ]] && kill -TERM "$SUPERVISOR_PID" 2>/dev/null || true
  [[ -n "$PULSE_PID" ]] && kill -TERM "$PULSE_PID" 2>/dev/null || true
  [[ -n "$BRIDGE_PID" ]] && wait "$BRIDGE_PID" 2>/dev/null || true
  [[ -n "$SUPERVISOR_PID" ]] && wait "$SUPERVISOR_PID" 2>/dev/null || true
  [[ -n "$PULSE_PID" ]] && wait "$PULSE_PID" 2>/dev/null || true
  rm -f "$ZC_ENDPOINT_FILE"
}
trap 'cleanup; exit 0' INT TERM
trap cleanup EXIT

python3 /app/bridge.py &
BRIDGE_PID=$!
BRIDGE_RC=0
wait "$BRIDGE_PID" || BRIDGE_RC=$?
exit "$BRIDGE_RC"
