# Spotfurry 云端 Spotify Soloist 桥接服务器部署指南（RackNerd 美国 x86_64 + 自定义域名）

本目录提供一个轻量、自托管的 Docker 桥接服务，将 Spotify 官方无头播放器 **[Spotify Soloist](https://developer.spotify.com/personal/documentation/soloist)** 运行在你的个人 RackNerd 美国 x86_64 VPS 上，通过私有 HTTPS 接口把实时音频流转发给手表端的 **Spotfurry**（如 TicWatch Pro 3），彻底绕开 Wear OS 缺失 Widevine DRM 与第三方协议限制。

```text
TicWatch Pro 3 (Spotfurry Media3)
        │  HTTPS (Bearer Token)
        ▼
  Caddy / Nginx (自定义域名 + 自动 TLS)
        │  http://127.0.0.1:8787 (无缓冲流式反代)
        ▼
  soloist-bridge 容器
    ├── bridge.py (REST 控制 + 按需 ffmpeg MP3/AAC 直播流)
    ├── PulseAudio 无头虚拟声卡 (null-sink: spotfurry.monitor)
    └── 官方 spotify soloist 进程 (本地 127.0.0.1:9090 WebSocket)
```

> **合规与安全说明**：本仓库**不包含、不分发**任何 Spotify Soloist 二进制文件或 API Key。容器启动时会直接从 Spotify 官方 CDN (`soloist-builds.spotifycdn.com`) 拉取对应架构的官方发布包；每位用户需使用自己的 Spotify Premium 账号申请个人 Soloist API Key，并妥善保管 `.env` 与 `./data/soloist` 目录。

---

## 环境要求

- **服务器**：RackNerd US `x86_64` VPS（Ubuntu 22.04/24.04 或 Debian 12+，1 vCPU / 1 GB 内存即可流畅运行）
- **软件**：Docker + Docker Compose v2（`docker compose version` 可用）
- **域名**：一个你自己的域名（例如 `music.yourdomain.com`）
- **账号**：Spotify Premium 个人账号

如 VPS 尚未安装 Docker，可直接安装官方引擎：

```bash
curl -fsSL https://get.docker.com | sh
docker compose version
```

---

## 第一步：申请个人 Spotify Soloist API Key

1. 使用你的 **Spotify Premium** 账号登录 [Spotify Soloist 官方文档与开发者控制台](https://developer.spotify.com/personal/documentation/soloist)。
2. 进入 **Spotify Soloist API Key** 页面，阅读并同意条款后生成一把**个人 Soloist API Key**。
3. 复制保存该 Key（注意：它**不是**普通 Spotify Web API 的 Client ID，仅限本人私用，切勿泄露或提交到 Git）。

---

## 第二步：配置域名解析与 `.env`

1. 在你的域名 DNS 控制台添加一条 **A 记录**：
   - 主机记录：例如 `music`（完整域名 `music.yourdomain.com`）
   - 记录值：你的 **RackNerd VPS 公网 IP**
   - 若使用 Cloudflare DNS，建议将代理状态设为 **仅 DNS（灰色云朵）**，避免 CDN 中断长时间音频流或影响 Caddy 自动申请 Let's Encrypt 证书。
2. 将本仓库中的 `server/soloist-bridge/` 目录上传或拉取到 VPS（例如 `/opt/spotfurry/server/soloist-bridge`），进入目录并创建 `.env`：

```bash
cd /opt/spotfurry/server/soloist-bridge
cp .env.example .env
```

3. 生成一把高强度私有 `BRIDGE_TOKEN`（用于手表与服务器双向鉴权）：

```bash
openssl rand -hex 24
```

4. 编辑 `.env`，填入真实值：

```dotenv
BRIDGE_DOMAIN=music.yourdomain.com
SOLOIST_API_KEY=你的个人_Soloist_API_Key
BRIDGE_TOKEN=刚才生成的48位十六进制Token
SOLOIST_DEVICE_NAME=Spotfurry Cloud
STREAM_FORMAT=mp3
STREAM_BITRATE_KBPS=192
AUTO_PAUSE_DELAY_SEC=20
BRIDGE_LOCAL_PORT=8787
```

---

## 第三步：完成一次性的 Spotify Connect 配对（云服务器专用）

Spotify Soloist 不使用账号密码登录，而是通过**同局域网 Spotify Connect ZeroConf（mDNS `224.0.0.251:5353` + 随机临时 TCP `/zc` 端口）**完成一次性配对，并将加密会话持久保存在 `./data/soloist` 中。配对完成后即可长期脱离手机局域网独立运行。

> **首次启动常见日志说明**：首次配对或全新目录启动时，日志中出现红色 `E` 级报错 `Unable to open settings file for reading: /data/soloist/cache/hosts.bnk` **完全正常且无害**（紧接着会自动创建新的存储索引），直接忽略即可。

以下 **4 种云服务器配对方案** 任选其一，**强烈优先使用方案 1（只需手机 + 手表，零 ZeroTier、零电脑）**：

### 方案 1（首选推荐）：手表同热点 / Wi-Fi 一键代广播配对（零 ZeroTier、零电脑）

原理：直接按第四步正常启动 `soloist-bridge`（无需额外启动 `soloist-pair`），并在第五步把手表连上服务器；当服务器尚未登录时，`bridge.py` 会自动发现本地 Soloist 的 ZeroConf 端口并通过受 `BRIDGE_TOKEN` 鉴权的 `GET/POST /api/zc` 暴露临时配对通道。手表端的 **Spotfurry** 会在手机热点或家庭 Wi-Fi 下充当临时 mDNS / ZeroConf 广播中继，把手机官方 Spotify App 的配对请求加密转发回 RackNerd VPS：

```text
手机官方 Spotify App
  │  同热点 / 同 Wi-Fi：mDNS (_spotify-connect._tcp) + 本地 HTTP /zc
  ▼
TicWatch Pro 3（Spotfurry 临时配对中继）
  │  HTTPS + Authorization: Bearer <BRIDGE_TOKEN> -> /api/zc
  ▼
RackNerd VPS（soloist-bridge -> 本地 127.0.0.1:<随机端口>/zc）
```

1. **先按下方第四步启动常驻桥接服务**（`docker compose up -d` 或 `docker compose up -d soloist-bridge` + 已有 Nginx/宝塔反代）。
   - 无需停止容器，也无需配置 ZeroTier、SSH 转发或 VPS 额外防火墙端口（仅需常规 HTTPS `443`）。
2. **再按下方第五步将 TicWatch Pro 3 配对连接到你的桥接域名与 `BRIDGE_TOKEN`**。
3. **让手表与手机连在同一个网络**（**手机开个人热点给手表连**，或**手机与手表连同一个家庭 Wi-Fi**）。
4. 在手表的 **Spotfurry** -> **音乐库** -> **云端 Soloist 播放** 页面中，手表检测到云端尚未登录会自动提示，点击 **「手机同网配对云服务器」** 开启临时广播。
5. 打开**手机官方 Spotify App**，先随便播放一首歌触发设备发现，点右下角 **Connect 设备列表**，选择 **`Spotfurry Cloud`**（或你自定义的 `SOLOIST_DEVICE_NAME`）。
6. 几秒内即可配对成功：
   - 服务器一旦确认 `logged_in = true`，`/api/zc` 临时配对通道会**立即自动锁定关闭（返回 `409 Conflict`）**，不再接受任何配对请求；
   - 手表端也会**自动停止 mDNS 广播并释放组播锁**，随后即可直接选歌播放！

> **安全说明**：`/api/zc` 严格校验 `Authorization: Bearer <BRIDGE_TOKEN>`（不接受 URL query 传 token）、限制请求体最大 `64 KiB`、响应禁止缓存（`Cache-Control: no-store`）、日志绝不打印 `BRIDGE_TOKEN` 或任何配对密文（`blob`/`clientKey`），且完成登录瞬间自动关闭。

---

### 备用方案（需电脑或宝塔终端操作）

如果你希望在连接手表之前先于服务器侧完成配对，也可使用后台管理脚本 **`./scripts/pair-bg.sh`**（支持 `start` / `status` / `logs` / `stop`）配合下方备用方案：

> **宝塔（BT-Panel）手机网页终端特别注意**：**不要**在手机浏览器打开的宝塔终端中直接前台运行 `docker compose --profile pair run --rm soloist-pair`——切屏去打开 Spotify 会挂起浏览器标签、断开 WebSocket PTY，导致 `SIGHUP` 立刻杀掉前台配对容器并清空日志。请始终使用 `./scripts/pair-bg.sh`，容器会在 Docker 后台独立保活，**随时切屏或关闭宝塔都不会中断配对**。
>
> **为什么 Android 手机连 ZeroTier 无法发现设备？** Android 的 `VpnService` 仅提供三层 **L3 TUN (`tun0`)**（而非二层 L2 TAP），且官方 Spotify Android 客户端会将 mDNS 组播（`224.0.0.251:5353`）直接发往物理 Wi-Fi 而绕过 VPN 隧道。因此 **Android ZeroTier 无法自动搜到 Soloist**（不过用浏览器访问 `http://<ZT_IP>:<PORT>/zc?action=getInfo` 仍可做单播 TCP 防火墙连通性探测）。

### 方案 2（备用）：SSH 端口转发 + 本机 mDNS 广播（无需 ZeroTier，需同 Wi-Fi 电脑）

原理：让配对容器在 RackNerd VPS 后台运行，用家里任意一台电脑通过 SSH 把 VPS 本地的随机 `/zc` 端口转发到家庭局域网，并在该电脑上广播 `_spotify-connect._tcp` mDNS——避开 ZeroTier 组播限制，Android / iOS 手机连家里普通 Wi-Fi 即可直接搜到 `Spotfurry Cloud`。

1. 在 **RackNerd VPS**（哪怕在手机宝塔网页终端里）启动后台配对脚本：
   ```bash
   cd /opt/spotfurry/server/soloist-bridge
   ./scripts/pair-bg.sh
   ```
   > 首次运行会自动停止 `soloist-bridge`（避免 `/data/soloist/.lock` 冲突）、检查 UDP `5353` 占用与 ZeroTier 防火墙、构建镜像并从 Spotify CDN 下载官方 `soloist` 二进制到 `./data/bin/soloist`，随后打印实时分配的随机 ZeroConf 端口 `<PORT>`（例如 `38651`）与可直接复制的命令。此时可放心关闭宝塔或切换 App，随时用 `./scripts/pair-bg.sh status` 查看进度。
2. 在**与手机连同一家庭 Wi-Fi 的电脑**上打开终端 1，建立 SSH 端口转发（将 `<PORT>` 替换为上一步脚本打印的真实端口）：
   ```bash
   ssh -N -L 0.0.0.0:<PORT>:127.0.0.1:<PORT> root@<你的RackNerd_IP>
   ```
3. 在同一台电脑上打开终端 2，发布本机 mDNS 广播（注意保留 `CPath=/zc VERSION=1.0 Stack=SP`）：
   - **macOS / Windows（安装 Bonjour 后的 `dns-sd`）**：
     ```bash
     dns-sd -R "Spotfurry Cloud" _spotify-connect._tcp local <PORT> CPath=/zc VERSION=1.0 Stack=SP
     ```
   - **Linux（需安装 `avahi-utils`）**：
     ```bash
     avahi-publish-service "Spotfurry Cloud" _spotify-connect._tcp <PORT> CPath=/zc VERSION=1.0 Stack=SP
     ```
   > 若手机点击设备后一直转圈，请确认该电脑本地防火墙已允许家庭局域网入站访问 TCP `<PORT>`。
4. 打开**连在同一家庭 Wi-Fi 的 Android / iOS 官方 Spotify App**，先播放一首歌，点右下角 **Connect 设备列表**，选择 **`Spotfurry Cloud`**。
5. 回到 VPS 执行 `./scripts/pair-bg.sh status`，看到 `exited (0) — ✅ 配对成功` 后，按 `Ctrl+C` 关闭电脑上的 SSH 转发与 mDNS 广播即可。

### 方案 3（备用）：Windows / macOS 电脑连 ZeroTier + 官方 Spotify 桌面端直连

与 Android 不同，**Windows**（`TapDriver6`）和 **macOS**（`feth`）的 ZeroTier 客户端会创建真正的 **二层（L2）虚拟以太网卡**，支持 mDNS 组播发现。

> **注意事项**：
> - **不推荐 Linux 官方 Spotify 桌面端**：上游 [`spotify/soloist#35`](https://github.com/spotify/soloist/issues/35) 存在发送 `addUser` 后凭据静默丢失、一直卡在“正在连接”的问题。
> - **Windows 网络配置**：在 ZeroTier Central 确认开启 **Enable Broadcast**；在 Windows 中将 ZeroTier 虚拟网卡设为 **专用网络（Private）**（公用网络会静默丢弃 mDNS），并确保 Windows 防火墙放行 Spotify 及 `mDNS (UDP-In)`。
> - 若 VPS 上运行了 `avahi-daemon` 占用 UDP `5353`（`pair-bg.sh` 会自动告警），Soloist 不会复用 Avahi（[`spotify/soloist#1`](https://github.com/spotify/soloist/issues/1)），需临时执行 `sudo systemctl stop avahi-daemon avahi-daemon.socket`。

1. 在 [my.zerotier.com](https://my.zerotier.com/) 创建私有网络并记录 16 位 `NETWORK_ID`，让 RackNerd VPS 与 Windows/macOS 电脑加入同一网络并在控制台勾选 **Auth**：
   ```bash
   curl -s https://install.zerotier.com | sudo bash
   sudo zerotier-cli join <NETWORK_ID>
   ```
2. **放行宝塔 / RackNerd 防火墙上的 ZeroTier 网卡（`zt+`）**：
   Soloist 每次启动都会绑定**随机临时 TCP 端口**（无法用宝塔面板的固定端口规则长期放行），同时需要 **UDP 5353（mDNS）**。请保持公网网卡（WAN）关闭 5353 与随机高位端口，**仅对 ZeroTier 虚拟网卡放行入站**（按 VPS 实际防火墙任选其一）：
   - **UFW（Ubuntu / Debian）**：
     ```bash
     sudo ufw allow in on zt+
     # 配对后撤销: sudo ufw delete allow in on zt+
     ```
   - **firewalld（CentOS / Rocky / Alma / 宝塔常见）**（将 `<zt网卡名>` 替换为实际接口如 `ztsjsou36p`）：
     ```bash
     sudo firewall-cmd --zone=trusted --add-interface=<zt网卡名> --permanent && sudo firewall-cmd --reload
     # 配对后撤销: sudo firewall-cmd --zone=trusted --remove-interface=<zt网卡名> --permanent && sudo firewall-cmd --reload
     ```
   - **原始 iptables / ip6tables**：
     ```bash
     sudo iptables -I INPUT 1 -i zt+ -j ACCEPT
     sudo ip6tables -I INPUT 1 -i zt+ -j ACCEPT
     # 配对后撤销: sudo iptables -D INPUT -i zt+ -j ACCEPT && sudo ip6tables -D INPUT -i zt+ -j ACCEPT
     ```
3. 在 RackNerd VPS 启动后台配对并获取实时端口 `<PORT>`：
   ```bash
   cd /opt/spotfurry/server/soloist-bridge
   ./scripts/pair-bg.sh
   ```
4. **内置连通性探针（定位防火墙 vs mDNS）**：用连着 ZeroTier 的电脑或手机浏览器访问脚本输出的探针地址：
   ```text
   http://<VPS的ZeroTier_IP>:<PORT>/zc?action=getInfo
   ```
   - 返回 HTTP 200 JSON（含 `"status":101,"statusString":"OK","remoteName":"Spotfurry Cloud"`）：说明 VPS 防火墙与 TCP `/zc` 已完全打通；若 Spotify 仍搜不到，请排查 Windows 专用网络/mDNS 权限或 VPS `avahi-daemon`。
   - 超时无响应：说明 VPS 防火墙尚未正确放行 `zt+` 入站。
5. 打开 **Windows / macOS 官方 Spotify 桌面端**，先播放一首歌触发主动扫描，在 Connect 设备列表选择 **`Spotfurry Cloud`**（因 Soloist 会广播宿主机全部网卡 IP 含 Docker 网桥，若首次点击一直“正在连接”可重试 1~2 次）。
6. 执行 `./scripts/pair-bg.sh status` 确认 `exited (0)` 后，立即退出 ZeroTier 并撤销临时防火墙规则（后续日常听歌不再需要 ZeroTier）：
   ```bash
   sudo zerotier-cli leave <NETWORK_ID>
   ```

### 方案 4（备用）：本机 Linux / WSL2 (`mirrored`) Docker 配对后上传 `data/soloist/`

如果不方便在 VPS 上操作 ZeroTier 或 SSH 转发，可在**与手机连同一 Wi-Fi 的本机 Linux x86_64 或 Windows WSL2** 上完成配对，再将 Linux 会话目录上传到 RackNerd：

> **重要限制**：
> - **WSL2 需开启镜像网络**：默认 WSL2 NAT 模式会拦截局域网 mDNS，请在 Windows `%UserProfile%\.wslconfig` 中配置 `[wsl2]` -> `networkingMode=mirrored` 并执行 `wsl --shutdown` 重启后再配对。
> - **切勿直接拷贝 Windows / macOS 原生 Soloist 的 `data/soloist/` 到 Linux VPS**：`cache/dbrts` 内的 DPoP 密钥引用依赖系统原生钥匙串/CNG，跨操作系统迁移不可靠，务必使用 **Linux x86_64 Docker** 生成的会话文件。

1. 在本机 Linux / WSL2 的 `server/soloist-bridge/` 中放好相同的 `.env`（至少填写 `SOLOIST_API_KEY` 与 `SOLOIST_DEVICE_NAME`），运行：
   ```bash
   ./scripts/pair-bg.sh
   ```
2. 用同 Wi-Fi 手机上的官方 Spotify App 在 Connect 设备列表点选 **`Spotfurry Cloud`**，等待 `./scripts/pair-bg.sh status` 显示 `exited (0)`（确保本机 Soloist 已退出）。
3. 先停止 RackNerd VPS 上正在运行的 `soloist-bridge`（`docker compose stop soloist-bridge`），再仅打包上传 **4 个核心会话项**（**必须包含隐藏文件 `.device_id`**，因为 `cache/dbrts` 加密依赖它；**不要**拷贝 `.lock`、`soloist.pid`、`ws.addr`、`ws.port`、`crashpad/` 等运行时文件）：
   - `.device_id`
   - `credentials/`
   - `settings/`
   - `cache/`
   ```bash
   # 在本机 server/soloist-bridge/ 目录下执行（自动保留隐藏文件 .device_id 并跳过运行时锁文件）
   tar -C ./data/soloist -cf - .device_id credentials settings cache \
     | ssh root@<你的RackNerd_IP> 'mkdir -p /opt/spotfurry/server/soloist-bridge/data/soloist && tar -C /opt/spotfurry/server/soloist-bridge/data/soloist -xf -'
   ```
   > 容器启动时会自动将 `/data/soloist` 归属修正为 `soloist` (uid 10001) 并设为 `0700`，无需手动 `chown`。

---

## 第四步：启动服务与 HTTPS 反向代理

### 默认方案：使用自带 Caddy（自动申请 Let's Encrypt HTTPS）

确保 RackNerd 防火墙 / 安全组已放行 TCP `80` 和 `443` 端口，直接启动：

```bash
cd /opt/spotfurry/server/soloist-bridge
docker compose up -d
```

验证服务与 HTTPS 是否正常：

```bash
docker compose ps
curl -fsS "https://你的域名/health"
# 预期返回: {"ok": true}
```

### 可选方案：VPS 已有 Nginx / 1Panel 占用 80/443 端口

如果你的 RackNerd VPS 已经运行了 Nginx 或 1Panel，可以**只启动 `soloist-bridge`**（不启动自带 `caddy`）：

```bash
cd /opt/spotfurry/server/soloist-bridge
docker compose up -d soloist-bridge
```

然后在你的 Nginx / 1Panel 站点配置中为 `music.yourdomain.com` 配置 HTTPS 证书，并添加以下**无缓冲流式反向代理**配置（关键在于对 `/stream` 关闭 `proxy_buffering` 并拉长 `proxy_read_timeout`）：

```nginx
server {
    listen 443 ssl http2;
    server_name music.yourdomain.com;

    ssl_certificate     /path/to/fullchain.pem;
    ssl_certificate_key /path/to/privkey.pem;

    # 实时音频流：必须禁用缓冲并关闭超时截断，否则手表起播慢或中途断流
    location /stream {
        proxy_pass http://127.0.0.1:8787;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_set_header Connection "";

        proxy_buffering off;
        proxy_request_buffering off;
        proxy_cache off;
        chunked_transfer_encoding on;
        proxy_read_timeout 3600s;
        proxy_send_timeout 3600s;
    }

    # 控制与状态 API
    location / {
        proxy_pass http://127.0.0.1:8787;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

重载 Nginx 后用 `curl -fsS https://music.yourdomain.com/health` 验证返回 `{"ok": true}`。

---

## 第五步：在 TicWatch Pro 3 配对 Spotfurry 手表端

1. 在 RackNerd VPS 上运行辅助脚本，打印手表配对信息与一键粘贴串：
   ```bash
   cd /opt/spotfurry/server/soloist-bridge
   ./scripts/print-watch-config.sh
   ```
   终端会输出服务器域名、`BRIDGE_TOKEN` 以及一行 `spotfurry-soloist://pair?url=...&token=...`。
2. 在 **TicWatch Pro 3** 上打开 **Spotfurry** -> **音乐库** -> **云端 Soloist 播放**，手表会展示局域网配对二维码。
3. 用与手表连在同一 Wi-Fi 的手机扫码打开配对网页，将上面那一行 `spotfurry-soloist://pair?...` **直接整行粘贴**提交（也可以分别填入服务器域名与 Bridge Token）。
4. 验证通过后，进入 **Spotify 音乐库** 任选一首歌曲，点击 **云端 Soloist 播放** 即可在手表扬声器或蓝牙耳机直接播放！
   - 手表断开音频流后，服务器默认会在 `AUTO_PAUSE_DELAY_SEC`（20 秒）后自动暂停 Soloist，不浪费流量与账号占用。

---

## 第六步：90 天 Soloist 构建到期更新（支持定时自动刷新）

Spotify 官方规定每个 Soloist 构建在编译后 **90 天**过期（到期后进程会以退出码 `10` 退出，手表端也会提示需要更新）。

随时可在 RackNerd VPS 上一键拉取最新官方构建并重启桥接容器（不会影响已保存的登录会话）：

```bash
cd /opt/spotfurry/server/soloist-bridge
./scripts/update-soloist.sh
```

建议添加一条月度 `cron` 定时任务实现无人值守刷新（执行 `crontab -e` 添加，按你的实际路径修改）：

```cron
# 每月 1 日凌晨 04:00 自动更新官方 Spotify Soloist 二进制并重启桥接服务
0 4 1 * * /opt/spotfurry/server/soloist-bridge/scripts/update-soloist.sh >> /var/log/spotfurry-soloist-update.log 2>&1
```

---

## 常见问题排查

- **手表提示 401 未授权**：检查 `.env` 中的 `BRIDGE_TOKEN` 与手表配对时粘贴的 Token 是否一致，修改 `.env` 后需执行 `docker compose up -d --force-recreate soloist-bridge` 生效。
- **提示 503「尚未完成首次 Spotify Connect 配对」**：可直接在手表 Spotfurry -> **云端 Soloist 播放** 页面点击 **「手机同网配对云服务器」**（第三步方案 1，手机与手表连同一热点/Wi-Fi 后在手机官方 Spotify 点选 `Spotfurry Cloud`）；若使用备用方案，请确认 `./scripts/pair-bg.sh status` 显示 `exited (0)` 且 `./data/soloist` 目录非空，可通过 `docker compose logs -f soloist-bridge` 查看 Soloist 启动日志。
- **首次配对日志出现 `Unable to open settings file for reading: /data/soloist/cache/hosts.bnk`**：全新安装尚未登录前 100% 正常且无害，可忽略；若出现 `another session is running for data directory`，请使用 `./scripts/pair-bg.sh`（会自动先停止 `soloist-bridge` 释放 `.lock`）。
- **Spotify Connect 点选设备提示 `session_access_denied` 或「不可用」**：确认该 Spotify Premium 账号在 [developer.spotify.com/dashboard](https://developer.spotify.com/dashboard) 至少创建过一个 App（`spotify/soloist#41`），且非 Premium Family 受管儿童账号（`spotify/soloist#47`）。
- **提示 503「90 天构建已过期」**：执行 `./scripts/update-soloist.sh` 即可立即恢复。
- **Caddy 无法签发 HTTPS 证书**：检查域名 A 记录是否已生效（`dig +short music.yourdomain.com`）、Cloudflare 是否关闭了橙色代理云朵，以及 VPS 防火墙是否放行了 80/443 端口。
