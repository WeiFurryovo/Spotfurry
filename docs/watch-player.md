# Spotfurry 0.4.0 · 手表独立播放实验

目标是让 **Spotify 在表上播放**，由手表的媒体输出驱动耳机。首次登录需要另一台能扫码的设备；登录成功后，播放不要求手机或官方 Spotify 应用在线。它不是离线播放器。手表仍需通过 Wi-Fi 或 LTE 访问 Spotify。

这次参考 Flutify 的分层做法，把选歌、授权、播放端和界面分开。实际音频采用 [Spotify Web Playback SDK](https://developer.spotify.com/documentation/web-playback-sdk) 和随包提供的 GeckoView，而非 Flutify 的原生媒体接口。Spotify 官方支持部分移动浏览器，没有承诺 Wear OS 或嵌入式 GeckoView 兼容。硬件有 Widevine、SDK 能连接、播放进度前进和耳机实际出声是四件不同的事。

## 安装

- **TicWatch Pro 3 国际版且系统为 ARM32**：选 `Spotfurry-0.4.0-arm32.apk`。只有 64 位 ARM 系统才选 `Spotfurry-0.4.0-arm64.apk`。不要按处理器是否支持 64 位判断系统架构。安装提示 `INSTALL_FAILED_NO_MATCHING_ABIS` 时改用另一架构即可。
- `com.weifurry.spotfurry`，versionCode 6，沿用 0.3.2 仓库公开的调试签名。旧版同签名时可覆盖安装，先不用卸载，也不要主动清除数据。**这是自用调试包**，请勿当作正式发行版或随意安装来源不明的同签名 APK。内置浏览器使包体和解压体积变大，安装前留足表内空间。
- 可用原来的安装工具，或在已连接自己的目标表时运行 `adb install -r Spotfurry-0.4.0-arm32.apk`。多个设备连接时请先指定正确的 `-s` 目标。若系统提示签名不一致，请先确认旧版来源，不要为安装而清空账号。

## 授权配置

进入「音乐库 → 手表独立播放」。如果已经显示 **手表播放已授权**，无需更改配对服务。仍需有可用的 Spotify Premium 订阅以及允许此账号使用的 Spotify Developer 应用。

如果显示 **缺少 streaming 权限**，请先更新 SpotfurryAuth Worker 的 `SPOTIFY_SCOPES` 文本变量。此变量会覆盖默认值，因此应保留原权限并追加 `streaming`。按 [SpotfurryAuth 手表分支](https://github.com/WeiFurryovo/SpotfurryAuth/blob/6f33c85bda841ad613ed6620efe51a26c2646a0f/src/spotify.ts) 的五项默认值，完整内容是：

```text
user-read-playback-state user-modify-playback-state user-library-read playlist-read-private playlist-read-collaborative streaming
```

在 Cloudflare 控制台 → Workers & Pages → 配对 Worker → 设置 → 变量和机密，新增或编辑文本变量 `SPOTIFY_SCOPES`，粘贴上面的一行值，保存并部署。若已有额外权限，请按需保留。不要修改 Client Secret、回调地址或 PKCE 配置。此次交付没有更改你的线上 Worker。

配置生效后，回到手表「音乐库 → 遥控与账号 → 重新授权」，重新扫码一次。刷新旧令牌不会增加权限。不要根据 `/api/health` 的旧版五项检查判断 `streaming` 已授权；以手表上该账号的实际授权提示为准。旧版短期登录如不能读歌单，可从「Spotify 音乐库」顶部搜索歌曲。

## 播放

1. 把耳机直接连接到手表，在系统中选择音乐输出。可在「手表独立播放」开启「仅限耳机」。此开关检查可用输出，无法证明实际蓝牙路由；关闭时可能外放。
2. 打开「音乐库 → Spotify 音乐库」，搜索歌曲或进入歌单、已喜欢的歌曲。点一首可用的歌，选择 **在手表播放**。如果正在试听本地文件，请先停止它。
3. 内置播放页准备好后，轻点 **轻点开始播放**。等待连接和缓冲。首次启动较慢。手表只向本次 SDK 返回的设备 ID 点播，可能会切换同一 Spotify 账号的活动设备。不会自动选择手机、其他设备、内置样音或模拟进度代替。
4. 点播从所选曲目开始，按本页顺序加入其后的可用歌曲，最多 10 首。切歌、暂停、继续、跳转受 Spotify 当前限制影响。「更多」可看封面、媒体状态、队列与时间，或停止连接。调音量使用手表媒体音量。耳机断开、失去音频焦点或账号切换时关闭播放。暂停超过 3 分钟会释放播放器。
5. 想确认是否独立播放，可在扫码后让手表保留独立联网，断开与手机的连接，选一首没在播放的歌。确认耳机确实出声并能熄屏续播。只有「遥控其他设备」是原来的远程点播路径。

## 遇到问题

| 页面或代码 | 含义与处理 |
| --- | --- |
| `W-OUTPUT` / `W-FOCUS` | 没有允许的输出，耳机已断开，或系统把声音交给其他应用。重新选好输出后再试。 |
| `W-BOOT` / `W-START` / `W-ENGINE` / `W-ABI` | 内核启动、内存、架构或进程异常。核对安装包、可用内存和系统版本。 |
| `W-PAGE` / `W-BRIDGE` | 本机静态页面或内置消息通道未就绪。请退出应用后重试，这一步还没有向 SDK 交付登录授权。 |
| `W-LOAD` / `W-SDK` | 本机消息通道已就绪，官方播放脚本尚未加载成功。检查手表时间及联网。 |
| `W-EME` / `W-INIT` | 播放环境不兼容或初始化失败。进入「系统受保护媒体」检查系统能力。若提示尚未预配，再自行决定是否使用原有的手动预配功能。缺少系统 Widevine 不能靠安装浏览器补齐。 |
| `W-PLAN` / `W-AUTH` / `W-403` | 订阅、授权、开发者应用或当前内容可能受限。确认 Premium 和配对权限；不要反复扫码尝试解决硬件问题。 |
| `W-TAP` / `W-CONNECT` / `W-404` | 手势未完成、连接断开或 Spotify 尚未识别此手表。确认网络，在播放页重新轻点。 |
| `W-API` / `W-429` | 请求超时、失败或限流。稍后再试，不要连续点播。 |
| `W-PLAY` / `W-STATE` / `W-STALLED` | 播放报错、状态不完整，或 30 秒内没有持续的本地 SDK 进度。不能据此判定已经出声。 |
| `W-LEFT` / `W-IDLE` | 播放已结束、设备切换或暂停超时。重新选歌即可。 |

反馈时只需要手表型号、系统版本、是否有声音、错误码或已遮挡个人信息的截图。请勿发二维码、授权链接、账号令牌、设备 ID 或预配数据。

## 实现边界

- 本机只在选歌后按需启动 GeckoView。页面由一次性 **127.0.0.1** 回环连接加载，只提供随包的静态网页，不监听局域网，不提供令牌或音频接口。页面关闭时释放会话并请求清理该会话的站点数据。
- 内置扩展只向指定会话的本机顶层页面收发消息。官方 SDK 通过 `getOAuthToken` 按需取得短期访问令牌。续期令牌仍由原有 Android Keystore 会话管理，不进入网页、二维码、日志或播放器通知。不导入网页 Cookie、设备证书或私人协议凭据。
- 点播调用 [Start/Resume Playback](https://developer.spotify.com/documentation/web-api/reference/start-a-users-playback) 并指定 `device_id`。成功响应不是播放证据。播放状态取自 [Web Playback SDK 事件和方法](https://developer.spotify.com/documentation/web-playback-sdk/reference)，播放环不做本地假计时。「浏览器报告媒体正在播放」也不是耳机物理出声证明。
- `SpotifyWatchService` 和原来的 `LocalAudioService` 通过 `PlaybackCoordinator` 互斥。登录、试听、本地文件和原有 Widevine 文件实验互相独立。无原生 Spotify 音源提取、自建音频代理、离线下载或额外 DRM 实现。
- 适合个人非商业实验，遵循 [Spotify 开发者政策](https://developer.spotify.com/policy)。内含未修改的 Mozilla GeckoView `162.0.20261218144139`（[MPL 2.0](https://www.mozilla.org/MPL/2.0/)，[对应源码](https://hg.mozilla.org/releases/mozilla-release/rev/b9752a64d66f3a56ba7c6ae2811da23650f41a50)，[Maven 源码包](https://maven.mozilla.org/maven2/org/mozilla/geckoview/geckoview/162.0.20261218144139/geckoview-162.0.20261218144139-sources.jar)）。浏览器自带第三方许可位于其 `omni.ja` 的 `chrome/toolkit/content/global/license.html`。
