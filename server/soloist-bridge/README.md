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

Spotify Soloist 不使用账号密码登录，而是通过**同局域网 Spotify Connect 设备发现（mDNS）**完成一次性登录，并将加密会话持久保存在 `./data/soloist` 中。配对完成后即可长期脱离手机局域网独立运行。

以下两种方案任选其一：

### 方案 A（推荐）：临时使用 ZeroTier 二层虚拟局域网直连配对

ZeroTier 提供完整的 L2 广播/组播支持，可让 RackNerd 云服务器与你的手机/电脑临时处于同一虚拟局域网：

1. 在 [my.zerotier.com](https://my.zerotier.com/) 免费创建一个私有网络，记下 16 位 `NETWORK_ID`。
2. 在 **RackNerd VPS** 安装并加入该网络：
   ```bash
   curl -s https://install.zerotier.com | sudo bash
   sudo zerotier-cli join <NETWORK_ID>
   ```
3. 在**手机或电脑**安装 ZeroTier 并加入同一个 `<NETWORK_ID>`，随后在 ZeroTier 网页控制台勾选 **Auth** 批准两台设备。
   > 若 VPS 开启了 `ufw` 防火墙，可临时放行 ZeroTier 虚拟网卡：`sudo ufw allow in on zt+`（配对后删除即可）。
4. 在 RackNerd VPS 上启动一次性配对容器（已使用 `network_mode: host` 透传 mDNS）：
   ```bash
   cd /opt/spotfurry/server/soloist-bridge
   docker compose --profile pair run --rm soloist-pair
   ```
   > 首次运行会自动构建镜像并从 Spotify CDN 下载官方 `soloist` 二进制到 `./data/bin/soloist`。
5. 打开同一 ZeroTier 网络下手机/电脑上的 **官方 Spotify App**，点击右下角 **Connect 设备列表**，点击选择 **`Spotfurry Cloud`**。
6. 终端打印 `Pairing succeeded! Session saved in /data/soloist.` 并自动退出后，即表示配对成功！
7. 立即退出/停用 ZeroTier 即可（后续正常听歌完全不需要 ZeroTier）：
   ```bash
   sudo zerotier-cli leave <NETWORK_ID>
   ```

### 方案 B：在家庭 Wi-Fi 的本机 Linux / WSL2 / Docker 配对后上传凭证

如果不方便在 VPS 上安装 ZeroTier，可以在**与手机同 Wi-Fi 的本机 Linux / WSL2 / macOS（带 Docker）**上执行完全相同的配对命令，再把生成的会话目录拷贝到 RackNerd：

1. 在本机的 `server/soloist-bridge/` 中放好相同的 `.env`（至少填写 `SOLOIST_API_KEY` 与 `SOLOIST_DEVICE_NAME`），运行：
   ```bash
   docker compose --profile pair run --rm soloist-pair
   ```
2. 用同 Wi-Fi 手机上的官方 Spotify App 在设备列表中点选 **`Spotfurry Cloud`**，等待终端提示 `Pairing succeeded!` 并退出。
3. 将生成的 `./data/soloist` 目录加密拷贝到 RackNerd VPS：
   ```bash
   scp -r ./data/soloist root@<你的RackNerd_IP>:/opt/spotfurry/server/soloist-bridge/data/
   ```
   > 容器启动时会自动修正 `/data` 目录权限为 `soloist` (uid 10001) 并设为 `0700`，无需手动 `chown`。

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
- **提示 503「尚未完成首次 Spotify Connect 配对」**：确认第三步配对已完成且 `./data/soloist` 目录非空，可通过 `docker compose logs -f soloist-bridge` 查看 Soloist 启动日志。
- **提示 503「90 天构建已过期」**：执行 `./scripts/update-soloist.sh` 即可立即恢复。
- **Caddy 无法签发 HTTPS 证书**：检查域名 A 记录是否已生效（`dig +short music.yourdomain.com`）、Cloudflare 是否关闭了橙色代理云朵，以及 VPS 防火墙是否放行了 80/443 端口。
