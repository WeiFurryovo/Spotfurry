#!/usr/bin/env bash
set -euo pipefail

# Host helper: manages detached Spotify Soloist Connect pairing (spotfurry-soloist-pair)
# so closing Baota (BT-Panel) mobile web terminal or switching phone apps never kills
# the pairing container via SIGHUP.
#
# Usage: ./scripts/pair-bg.sh [start|status|logs|stop]

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BRIDGE_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ENV_FILE="$BRIDGE_DIR/.env"
CONTAINER_NAME="spotfurry-soloist-pair"
WAIT_TIMEOUT_SEC="${PAIR_WAIT_TIMEOUT_SEC:-25}"
ACTION="${1:-start}"

cd "$BRIDGE_DIR"

usage() {
  cat <<EOF
用法: ./scripts/pair-bg.sh [start|status|logs|stop]

子命令:
  start   （默认）停止 soloist-bridge，以后台模式启动一次性配对容器并等待 ZeroConf 就绪
  status  查看后台配对容器状态、实时 ZeroConf 端口与最近日志
  logs    实时跟踪配对容器日志（Ctrl+C 仅退出日志视图，不会停止配对）
  stop    优雅停止并移除后台配对容器
EOF
}

require_docker() {
  if ! command -v docker >/dev/null 2>&1; then
    echo "[pair-bg] 未找到 docker 命令，请先安装 Docker。" >&2
    exit 1
  fi
  if ! docker compose version >/dev/null 2>&1; then
    echo "[pair-bg] 需要 Docker Compose v2（docker compose version 不可用）。" >&2
    exit 1
  fi
}

read_env_value() {
  local target_key="$1"
  local value=""
  local line key raw
  [[ -f "$ENV_FILE" ]] || return 0
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line//$'\r'/}"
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

container_exists() {
  docker inspect "$CONTAINER_NAME" >/dev/null 2>&1
}

container_state() {
  docker inspect -f '{{.State.Status}}' "$CONTAINER_NAME" 2>/dev/null || printf 'missing'
}

container_exit_code() {
  docker inspect -f '{{.State.ExitCode}}' "$CONTAINER_NAME" 2>/dev/null || printf ''
}

extract_zeroconf_port() {
  docker logs "$CONTAINER_NAME" 2>&1 \
    | sed -nE 's/.*Started ZeroConf service on port ([0-9]+) path \/zc.*/\1/p' \
    | tail -n 1
}

is_public_ipv4() {
  local ip="$1"
  [[ "$ip" =~ ^([0-9]{1,3}\.){3}[0-9]{1,3}$ ]] || return 1
  case "$ip" in
    10.*|127.*|0.*|169.254.*|192.168.*) return 1 ;;
    172.1[6-9].*|172.2[0-9].*|172.3[0-1].*) return 1 ;;
    100.6[4-9].*|100.[7-9][0-9].*|100.1[0-1][0-9].*|100.12[0-7].*) return 1 ;;
  esac
  return 0
}

detect_ssh_host() {
  local src_ip=""
  if command -v ip >/dev/null 2>&1; then
    src_ip="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for (i = 1; i <= NF; i++) if ($i == "src") { print $(i + 1); exit }}' || true)"
    if [[ -n "$src_ip" ]] && is_public_ipv4 "$src_ip"; then
      printf '%s' "$src_ip"
      return 0
    fi
  fi
  local domain
  domain="$(read_env_value "BRIDGE_DOMAIN")"
  domain="${domain#https://}"
  domain="${domain#http://}"
  domain="${domain%%/*}"
  if [[ -n "$domain" && "$domain" != "music.example.com" ]]; then
    printf '%s' "$domain"
    return 0
  fi
  printf '%s' "<你的VPS公网IP>"
}

ZT_IFACE=""
ZT_IP=""
detect_zerotier() {
  ZT_IFACE=""
  ZT_IP=""
  if ! command -v ip >/dev/null 2>&1; then
    return 0
  fi
  local line iface cidr
  while IFS= read -r line; do
    iface="$(awk '{print $2}' <<<"$line")"
    cidr="$(awk '{print $4}' <<<"$line")"
    if [[ "$iface" == zt* && -n "$cidr" ]]; then
      ZT_IFACE="$iface"
      ZT_IP="${cidr%%/*}"
      break
    fi
  done < <(ip -o -4 addr show 2>/dev/null || true)

  if [[ -z "$ZT_IFACE" ]]; then
    ZT_IFACE="$(ip -o link show 2>/dev/null | awk -F': ' '$2 ~ /^zt/ {sub(/@.*/, "", $2); print $2; exit}' || true)"
  fi
}

check_mdns_port() {
  if ! command -v ss >/dev/null 2>&1; then
    return 0
  fi
  local listeners
  listeners="$(ss -ulpn 2>/dev/null | awk 'NR > 1 && ($4 ~ /:5353$/ || $5 ~ /:5353$/)' | grep -v '"soloist"' || true)"
  if [[ -z "$listeners" ]]; then
    return 0
  fi
  if printf '%s\n' "$listeners" | grep -qi 'avahi'; then
    echo "[pair-bg] 警告: 检测到 avahi-daemon 正在占用 UDP 5353（mDNS）。" >&2
    echo "          Soloist 直绑 UDP 5353 且不走 Avahi（spotify/soloist#1），可能导致 ZeroTier/局域网无法发现设备。" >&2
    echo "          如使用 ZeroTier 桌面端直连配对，可先临时停止: sudo systemctl stop avahi-daemon avahi-daemon.socket" >&2
    echo "          （若使用下方的 SSH 端口转发 + 本机 mDNS 广播方案，不受 VPS 5353 冲突影响。）" >&2
  else
    echo "[pair-bg] 提示: 检测到已有进程监听 UDP 5353（mDNS），如 ZeroTier 直连搜不到设备请排查：" >&2
    printf '%s\n' "$listeners" | sed 's/^/          /' >&2
  fi
}

check_zerotier_firewall() {
  if [[ -z "$ZT_IFACE" ]]; then
    return 0
  fi
  local checked=0

  if command -v ufw >/dev/null 2>&1; then
    local ufw_out
    ufw_out="$(ufw status 2>/dev/null || true)"
    if printf '%s\n' "$ufw_out" | grep -qi '^Status: active'; then
      checked=1
      if ! printf '%s\n' "$ufw_out" | grep -Eq "on (zt\+|${ZT_IFACE})[[:space:]]+ALLOW"; then
        echo "[pair-bg] 警告: 检测到 ufw 已启用，但未放行 ZeroTier 虚拟网卡 (${ZT_IFACE} / zt+)。" >&2
        echo "          ZeroTier 直连配对需放行 UDP 5353 与随机 TCP /zc 端口，请执行：" >&2
        echo "            sudo ufw allow in on zt+" >&2
        echo "          （配对完成后撤销: sudo ufw delete allow in on zt+）" >&2
      fi
    fi
  fi

  if [[ "$checked" -eq 0 ]] && command -v firewall-cmd >/dev/null 2>&1; then
    if firewall-cmd --state >/dev/null 2>&1; then
      checked=1
      local fw_ok=0
      if firewall-cmd --zone=trusted --query-interface="$ZT_IFACE" >/dev/null 2>&1; then
        fw_ok=1
      elif firewall-cmd --direct --get-all-rules 2>/dev/null | grep -Eq -- "-i (zt\+|${ZT_IFACE}) .*-j ACCEPT"; then
        fw_ok=1
      fi
      if [[ "$fw_ok" -eq 0 ]]; then
        echo "[pair-bg] 警告: 检测到 firewalld 正在运行，但 ${ZT_IFACE} 尚未加入 trusted 区域。" >&2
        echo "          ZeroTier 直连配对请执行：" >&2
        echo "            sudo firewall-cmd --zone=trusted --add-interface=${ZT_IFACE} --permanent && sudo firewall-cmd --reload" >&2
        echo "          （配对完成后撤销: sudo firewall-cmd --zone=trusted --remove-interface=${ZT_IFACE} --permanent && sudo firewall-cmd --reload）" >&2
      fi
    fi
  fi

  if [[ "$checked" -eq 0 ]] && command -v iptables >/dev/null 2>&1; then
    local ipt_rules
    ipt_rules="$(iptables -S INPUT 2>/dev/null || true)"
    if [[ -n "$ipt_rules" ]]; then
      checked=1
      if printf '%s\n' "$ipt_rules" | grep -Eq -- '-P INPUT (DROP|REJECT)|-j (DROP|REJECT)'; then
        if ! printf '%s\n' "$ipt_rules" | grep -Eq -- "-i (zt\+|${ZT_IFACE}) .*-j ACCEPT"; then
          echo "[pair-bg] 警告: 检测到 iptables INPUT 链存在拦截策略，但未放行 ZeroTier 网卡 (${ZT_IFACE} / zt+)。" >&2
          echo "          ZeroTier 直连配对请执行：" >&2
          echo "            sudo iptables -I INPUT 1 -i zt+ -j ACCEPT" >&2
          echo "            sudo ip6tables -I INPUT 1 -i zt+ -j ACCEPT" >&2
          echo "          （配对完成后撤销: sudo iptables -D INPUT -i zt+ -j ACCEPT && sudo ip6tables -D INPUT -i zt+ -j ACCEPT）" >&2
        fi
      fi
    fi
  fi

  if [[ "$checked" -eq 0 && "$(id -u)" -ne 0 ]]; then
    echo "[pair-bg] 提示: 当前非 root 用户，无法自动检查防火墙规则；若用 ZeroTier 直连，请确认已放行 ${ZT_IFACE}/zt+ 入站。" >&2
  fi
}

print_pair_success() {
  cat <<EOF

========================================================================
✅ 配对成功！(Pairing succeeded!)
会话凭据已保存到: ${BRIDGE_DIR}/data/soloist
========================================================================
下一步：启动常驻桥接服务
  - 使用内置 Caddy 自动 HTTPS:
      cd ${BRIDGE_DIR} && docker compose up -d
  - 使用宝塔 / 已有 Nginx 反代（仅启动 bridge）:
      cd ${BRIDGE_DIR} && docker compose up -d soloist-bridge
EOF
}

cmd_start() {
  require_docker

  if [[ ! -f "$ENV_FILE" ]]; then
    echo "[pair-bg] 找不到配置文件: $ENV_FILE" >&2
    echo "请先在 $BRIDGE_DIR 执行: cp .env.example .env 并填写 SOLOIST_API_KEY 等配置。" >&2
    exit 1
  fi

  local api_key device_name ssh_host
  api_key="$(read_env_value "SOLOIST_API_KEY")"
  if [[ -z "$api_key" || "$api_key" == "你的个人_Soloist_API_Key" ]]; then
    echo "[pair-bg] $ENV_FILE 中的 SOLOIST_API_KEY 为空或仍为占位符。" >&2
    echo "请先填入你申请的个人 Spotify Soloist API Key 后再运行。" >&2
    exit 1
  fi

  device_name="$(read_env_value "SOLOIST_DEVICE_NAME")"
  if [[ -z "$device_name" ]]; then
    device_name="Spotfurry Cloud"
  fi
  local escaped_device_name="${device_name//\"/\\\"}"

  echo "[pair-bg] 停止 soloist-bridge（避免占用 /data/soloist/.lock）..."
  docker compose stop soloist-bridge >/dev/null 2>&1 || true

  check_mdns_port
  detect_zerotier
  if [[ -n "$ZT_IFACE" ]]; then
    if [[ -n "$ZT_IP" ]]; then
      echo "[pair-bg] 检测到 ZeroTier 网卡: ${ZT_IFACE} (${ZT_IP})"
    else
      echo "[pair-bg] 检测到 ZeroTier 网卡 ${ZT_IFACE}，但尚未分配 IPv4（请在 ZeroTier Central 勾选 Auth）。" >&2
    fi
    check_zerotier_firewall
  fi

  echo "[pair-bg] 以后台模式启动一次性配对容器 (${CONTAINER_NAME})..."
  docker compose --profile pair up -d --force-recreate soloist-pair

  echo "[pair-bg] 等待 Soloist ZeroConf 服务就绪（最长 ${WAIT_TIMEOUT_SEC}s）..."
  local zc_port=""
  local elapsed=0
  local state="" rc=""
  while true; do
    state="$(container_state)"
    if [[ "$state" == "exited" || "$state" == "dead" ]]; then
      rc="$(container_exit_code)"
      if [[ "$rc" == "0" ]]; then
        print_pair_success
        return 0
      elif [[ "$rc" == "10" ]]; then
        echo "[pair-bg] ❌ Soloist 90 天构建已过期（退出码 10），请先运行: ./scripts/update-soloist.sh" >&2
        docker logs --tail 20 "$CONTAINER_NAME" 2>&1 || true
        return 10
      else
        echo "[pair-bg] ❌ 配对容器启动后异常退出（状态: ${state}, 退出码: ${rc:-unknown}）。最近日志：" >&2
        docker logs --tail 25 "$CONTAINER_NAME" 2>&1 || true
        return "${rc:-1}"
      fi
    fi

    zc_port="$(extract_zeroconf_port || true)"
    if [[ -n "$zc_port" ]]; then
      break
    fi
    if (( elapsed >= WAIT_TIMEOUT_SEC )); then
      break
    fi
    sleep 1
    elapsed=$((elapsed + 1))
  done

  ssh_host="$(detect_ssh_host)"
  local port_display="${zc_port:-<PORT>}"

  echo ""
  echo "========================================================================"
  echo "Spotfurry 云端 Soloist 后台配对已就绪"
  echo "========================================================================"
  echo "设备名称:      ${device_name}"
  echo "容器名称:      ${CONTAINER_NAME}（已后台运行）"
  if [[ -n "$zc_port" ]]; then
    echo "ZeroConf 端口: ${zc_port}  (路径: /zc)"
  else
    echo "ZeroConf 端口: 尚未在 ${WAIT_TIMEOUT_SEC}s 内检测到（可能仍在首次下载 Soloist 二进制）"
    echo "               请稍后执行 ./scripts/pair-bg.sh status 或 ./scripts/pair-bg.sh logs 查看实时端口"
  fi
  echo ""
  echo "🛡️  安心提示: 容器已在 Docker 后台独立运行，现在关闭宝塔面板、"
  echo "    断开 SSH 或在手机上切换到 Spotify App 都【不会】中断配对！"
  echo "    （注：首次启动日志中若见 hosts.bnk 无法打开的红字报错，属正常现象可忽略。）"

  if [[ -n "$ZT_IP" ]]; then
    echo ""
    echo "------------------------------------------------------------------------"
    echo "【ZeroTier 桌面端直连】Windows / macOS 电脑 + 官方 Spotify 桌面端"
    echo "------------------------------------------------------------------------"
    echo "• 连通性测试（连着 ZeroTier 的电脑或手机浏览器打开，返回 JSON status 101 即端口通畅）："
    echo "    http://${ZT_IP}:${port_display}/zc?action=getInfo"
    echo "• Windows/macOS ZeroTier 使用真 L2 虚拟网卡，打开官方 Spotify 桌面端先播一首歌，"
    echo "  再在 Connect 设备列表点选 \"${device_name}\" 即可（Windows 需将 ZeroTier 网卡设为专用网络；"
    echo "  不推荐 Linux 桌面端 spotify/soloist#35）。"
    echo "• 注意: Android 版 ZeroTier VPN（VpnService L3 TUN）不会转发 mDNS，Android 手机在"
    echo "  ZeroTier 下无法自动搜到设备——若用 Android 手机配对，请直接使用下方【SSH 端口转发】方案！"
  fi

  echo ""
  echo "------------------------------------------------------------------------"
  echo "【SSH 端口转发 + 本机 mDNS 广播】（最稳：无需 ZeroTier，Android 手机普通 Wi-Fi 直接搜到）"
  echo "------------------------------------------------------------------------"
  echo "在与手机连同一家庭 Wi-Fi 的电脑上打开两个终端分别执行："
  echo ""
  echo "  # 终端 1：将本机局域网端口 ${port_display} 经 SSH 转发到 VPS 本机 Soloist"
  echo "  ssh -N -L 0.0.0.0:${port_display}:127.0.0.1:${port_display} root@${ssh_host}"
  echo ""
  echo "  # 终端 2：在本机广播 Spotify Connect mDNS（二选一）"
  echo "  # macOS / Windows（已安装 Bonjour）:"
  echo "  dns-sd -R \"${escaped_device_name}\" _spotify-connect._tcp local ${port_display} CPath=/zc VERSION=1.0 Stack=SP"
  echo "  # Linux（需 avahi-utils）:"
  echo "  avahi-publish-service \"${escaped_device_name}\" _spotify-connect._tcp ${port_display} CPath=/zc VERSION=1.0 Stack=SP"
  echo ""
  echo "  （若手机点选后一直转圈，请确认该电脑本地防火墙已放行局域网入站 TCP ${port_display}。）"
  echo "  随后打开手机官方 Spotify App（连同一家庭 Wi-Fi），在 Connect 列表点选 \"${device_name}\"。"
  echo "========================================================================"
  echo "随时可运行: ./scripts/pair-bg.sh status  （查看状态与最新端口）"
  echo "            ./scripts/pair-bg.sh logs    （查看完整实时日志）"
  echo "            ./scripts/pair-bg.sh stop    （停止并清理配对容器）"
  echo "========================================================================"

  if [[ "${PAIR_NO_WAIT:-0}" == "1" ]]; then
    return 0
  fi

  echo ""
  echo "[pair-bg] 正在轻度轮询配对结果（按 Ctrl+C 或直接关闭宝塔终端均不影响后台配对）..."
  trap 'echo ""; echo "[pair-bg] 已断开终端监听；后台容器 ${CONTAINER_NAME} 仍在运行。稍后执行 ./scripts/pair-bg.sh status 查看结果。"; exit 0' INT HUP

  while true; do
    state="$(container_state)"
    if [[ "$state" != "running" ]]; then
      rc="$(container_exit_code)"
      if [[ "$state" == "exited" && "$rc" == "0" ]]; then
        print_pair_success
        return 0
      elif [[ "$state" == "exited" && "$rc" == "10" ]]; then
        echo "[pair-bg] ❌ Soloist 90 天构建已过期（退出码 10），请先运行: ./scripts/update-soloist.sh" >&2
        return 10
      elif [[ "$state" == "exited" && ( "$rc" == "130" || "$rc" == "143" ) ]]; then
        echo "[pair-bg] 配对容器已被手动停止（退出码 ${rc}，尚未完成配对）。"
        return "$rc"
      elif [[ "$state" == "missing" ]]; then
        echo "[pair-bg] 配对容器已被移除。"
        return 1
      else
        echo "[pair-bg] ❌ 配对容器已停止（状态: ${state}, 退出码: ${rc:-unknown}）。最近日志：" >&2
        docker logs --tail 20 "$CONTAINER_NAME" 2>&1 || true
        return "${rc:-1}"
      fi
    fi
    sleep 2
  done
}

cmd_status() {
  require_docker

  if ! container_exists; then
    echo "[pair-bg] 容器 ${CONTAINER_NAME} 当前不存在（未启动或已清理）。"
    if [[ -f "$BRIDGE_DIR/data/soloist/cache/dbrts" || -f "$BRIDGE_DIR/data/soloist/.device_id" ]]; then
      echo "          提示: 检测到 ${BRIDGE_DIR}/data/soloist 中已有会话数据。"
    fi
    echo "          如需开始后台配对，请执行: ./scripts/pair-bg.sh start"
    return 0
  fi

  local state rc zc_port ssh_host
  state="$(container_state)"
  rc="$(container_exit_code)"
  zc_port="$(extract_zeroconf_port || true)"

  echo "========================================================================"
  echo "Spotfurry 配对容器状态 (${CONTAINER_NAME})"
  echo "========================================================================"
  case "$state" in
    running)
      echo "状态:          running（后台配对运行中，可安全关闭终端或切屏）"
      if [[ -n "$zc_port" ]]; then
        ssh_host="$(detect_ssh_host)"
        echo "ZeroConf 端口: ${zc_port}  (路径: /zc)"
        detect_zerotier
        if [[ -n "$ZT_IP" ]]; then
          echo "ZeroTier 探针: http://${ZT_IP}:${zc_port}/zc?action=getInfo"
        fi
        echo "SSH 转发命令:  ssh -N -L 0.0.0.0:${zc_port}:127.0.0.1:${zc_port} root@${ssh_host}"
      else
        echo "ZeroConf 端口: 尚未就绪（可能正在初始化或首次下载 Soloist 二进制）"
      fi
      ;;
    exited)
      if [[ "$rc" == "0" ]]; then
        echo "状态:          exited (0) — ✅ 配对成功！会话已保存到 ./data/soloist"
        echo "下一步:        执行 docker compose up -d（或 docker compose up -d soloist-bridge）"
      elif [[ "$rc" == "10" ]]; then
        echo "状态:          exited (10) — ❌ Soloist 90 天构建已过期"
        echo "修复建议:      先执行 ./scripts/update-soloist.sh，再重新运行 ./scripts/pair-bg.sh"
      elif [[ "$rc" == "130" || "$rc" == "143" ]]; then
        echo "状态:          exited (${rc}) — 已手动停止（尚未完成配对）"
      else
        echo "状态:          exited (${rc:-unknown}) — ❌ 配对异常退出"
      fi
      ;;
    *)
      echo "状态:          ${state} (exit code: ${rc:-n/a})"
      ;;
  esac

  echo "------------------------------------------------------------------------"
  echo "最近日志（最后 10 行）："
  docker logs --tail 10 "$CONTAINER_NAME" 2>&1 || true
  echo "========================================================================"
}

cmd_logs() {
  require_docker
  if ! container_exists; then
    echo "[pair-bg] 容器 ${CONTAINER_NAME} 当前不存在。请先运行: ./scripts/pair-bg.sh start" >&2
    exit 1
  fi
  exec docker logs -f "$CONTAINER_NAME"
}

cmd_stop() {
  require_docker
  if ! container_exists; then
    echo "[pair-bg] 容器 ${CONTAINER_NAME} 当前不存在。"
    return 0
  fi
  echo "[pair-bg] 正在停止并移除 ${CONTAINER_NAME} ..."
  docker stop "$CONTAINER_NAME" >/dev/null 2>&1 || true
  docker rm -f "$CONTAINER_NAME" >/dev/null 2>&1 || true
  echo "[pair-bg] 已停止并清理 ${CONTAINER_NAME}。"
}

case "$ACTION" in
  start)  cmd_start ;;
  status) cmd_status ;;
  logs)   cmd_logs ;;
  stop)   cmd_stop ;;
  -h|--help|help) usage ;;
  *)
    echo "[pair-bg] 未知子命令: $ACTION" >&2
    usage >&2
    exit 2
    ;;
esac
