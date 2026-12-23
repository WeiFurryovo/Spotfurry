#!/usr/bin/env bash
set -euo pipefail

# Host helper: reads server/soloist-bridge/.env and prints the Spotfurry Wear OS
# pairing fields plus a one-line spotfurry-soloist://pair?... snippet.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BRIDGE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ENV_FILE="${1:-$BRIDGE_DIR/.env}"

if [[ ! -f "$ENV_FILE" ]]; then
  echo "[print-watch-config] 找不到配置文件: $ENV_FILE" >&2
  echo "请先在 $BRIDGE_DIR 执行: cp .env.example .env 并填写 BRIDGE_DOMAIN、SOLOIST_API_KEY、BRIDGE_TOKEN" >&2
  exit 1
fi

read_env_value() {
  local target_key="$1"
  local value=""
  local line key raw
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line//$'\r'/}"
    # Skip leading whitespace
    line="${line#"${line%%[![:space:]]*}"}"
    [[ -z "$line" || "$line" == \#* ]] && continue
    if [[ "$line" == export[[:space:]]* ]]; then
      line="${line#export}"
      line="${line#"${line%%[![:space:]]*}"}"
    fi
    [[ "$line" != *=* ]] && continue
    key="${line%%=*}"
    key="${key%"${key##*[![:space:]]}"}"
    if [[ "$key" == "$target_key" ]]; then
      raw="${line#*=}"
      raw="${raw#"${raw%%[![:space:]]*}"}"
      raw="${raw%"${raw##*[![:space:]]}"}"
      if [[ ${#raw} -ge 2 ]]; then
        if [[ "${raw:0:1}" == '"' && "${raw: -1}" == '"' ]]; then
          raw="${raw:1:${#raw}-2}"
        elif [[ "${raw:0:1}" == "'" && "${raw: -1}" == "'" ]]; then
          raw="${raw:1:${#raw}-2}"
        fi
      fi
      value="$raw"
    fi
  done < "$ENV_FILE"
  printf '%s' "$value"
}

url_encode() {
  local input="$1"
  if command -v python3 >/dev/null 2>&1; then
    python3 -c 'import sys, urllib.parse; sys.stdout.write(urllib.parse.quote(sys.argv[1], safe=""))' "$input"
    return 0
  fi
  local LC_ALL=C
  local i char hex
  for (( i = 0; i < ${#input}; i++ )); do
    char="${input:i:1}"
    case "$char" in
      [a-zA-Z0-9.~_-]) printf '%s' "$char" ;;
      *)
        printf -v hex '%02X' "'$char"
        printf '%%%s' "$hex"
        ;;
    esac
  done
}

BRIDGE_DOMAIN="$(read_env_value "BRIDGE_DOMAIN")"
BRIDGE_TOKEN="$(read_env_value "BRIDGE_TOKEN")"

if [[ -z "$BRIDGE_DOMAIN" || "$BRIDGE_DOMAIN" == "music.example.com" ]]; then
  echo "[print-watch-config] BRIDGE_DOMAIN 尚未配置（当前值: '${BRIDGE_DOMAIN}'）。" >&2
  echo "请编辑 $ENV_FILE 并填写真实域名（例如 music.yourdomain.com）。" >&2
  exit 1
fi

if [[ -z "$BRIDGE_TOKEN" || ${#BRIDGE_TOKEN} -lt 16 || "$BRIDGE_TOKEN" == "replace-with-openssl-rand-hex-24" ]]; then
  echo "[print-watch-config] BRIDGE_TOKEN 无效或仍为占位符（至少 16 位）。" >&2
  echo "请先运行 openssl rand -hex 24 生成随机 Token 并写入 $ENV_FILE。" >&2
  exit 1
fi

if [[ "$BRIDGE_DOMAIN" == http://* || "$BRIDGE_DOMAIN" == https://* ]]; then
  BASE_URL="${BRIDGE_DOMAIN%/}"
else
  BASE_URL="https://${BRIDGE_DOMAIN%/}"
fi

ENCODED_URL="$(url_encode "$BASE_URL")"
ENCODED_TOKEN="$(url_encode "$BRIDGE_TOKEN")"
PAIR_URI="spotfurry-soloist://pair?url=${ENCODED_URL}&token=${ENCODED_TOKEN}"

cat <<EOF
========================================================================
Spotfurry 云端 Soloist 手表配对信息（请勿泄露给他人）
========================================================================
服务器地址 (URL):   ${BASE_URL}
Bridge Token:       ${BRIDGE_TOKEN}

一键粘贴配对串（在手表二维码打开的手机网页中直接整行粘贴）:
${PAIR_URI}
========================================================================
使用步骤:
1. 在 TicWatch Pro 3 打开 Spotfurry -> 音乐库 -> 云端 Soloist 播放
2. 手机与手表连同一 Wi-Fi，扫码打开局域网配对页面
3. 复制上面那一行 spotfurry-soloist://pair?... 粘贴提交即可
EOF
