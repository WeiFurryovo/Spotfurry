# Spotfurry · Wear OS 测试版

## 浏览音乐和检查账号

- 从播放器上滑到主页，打开搜索。先点「搜歌曲」或「搜专辑」再用键盘确认；也可输入关键词后直接点搜索类型。公开专辑不是个人收藏。进入专辑、选歌后逐级返回，原查询与页码保留在当前页面；退出搜索后不保存。
- 歌单、已点赞歌曲、已收藏专辑、曲目和公开搜索优先使用已启用并授权的本机账号。本机账号不可用时，新查询才使用 Web 账号。两者可能不同；翻页、详情、刷新和队列续页沿用原来源，访问被拒不会换账号重试。输入关键词只筛选已加载的歌单，搜索已点赞时按页在本地匹配。
- 首页歌单异常时，点「刷新歌单」，再到「设置 → 音乐库诊断」查看「歌单目录」的来源和最近结果。展开面板不联网；本机目录另显示原始条目数（含文件夹标记）、识别的歌单数、批次和停止原因。每次最多读取 10 批；达到上限不表示已读完。诊断只在内存保留分类与计数，切换账号后清空，不记录账号、搜索词、地址或响应正文。
- 遇到 403，打开「设置 → Spotify 账号 → 检查音乐库访问」。此操作只检查 Web 账号下收藏专辑和歌单的第一页，不改动收藏或播放设备。若显示某项「未检查」，先处理另一项的错误。若专辑和歌单都出现未分类的 403，先保留登录。若公开搜索也返回 403，单个歌单的隐私设置无法解释全部现象。在 [Developer Dashboard](https://developer.spotify.com/dashboard) 核对扫码服务对应的应用和 Web API tier。Personal 应用先检查[应用所有者的 Premium](https://developer.spotify.com/personal/documentation/web-api/concepts/access-tiers)；若扫码账号不是所有者，再核对 [User Management 允许名单](https://developer.spotify.com/personal/documentation/web-api/concepts/user-management)。403 本身不能证明哪一项出了问题。反馈时只需检查结果，不要发送二维码、账号或授权信息。
- 打开歌曲后选择播放目标。本机播放和遥控其他设备是两条独立路径。手表队列支持切歌、随机和循环；遥控不可用不代表本机播放失败。

## 在线音频

进入「音乐库 → 在线音频」。先调低音量，选择来源、核对媒体及许可域名，点「确认并进入播放器」后再手动播放。切换来源前先停止。播放详情和最近一次在线播放记录会列出重缓冲次数、许可加载和音频输出推进情况。输出推进不能证明耳机中实际可闻。

| 推荐测试顺序 | 来源 | 观察重点 |
|---|---|---|
| 1. HLS | [Apple BipBop](https://developer.apple.com/streaming/examples/) 立体声测试信号 | HTTPS 和字节范围读取、耳机输出、暂停及继续 |
| 2. DASH | [DASH-IF TestPic](https://livesim2.dashif.org/vod/testpic_2s/audio.mpd) 音频点播 | 分段加载、熄屏后能否继续 |
| 3. DASH · Widevine | [DASH-IF livesim2](https://github.com/Dash-Industry-Forum/livesim2/wiki/URL-Parameters) TestPic 加密直播，使用 EZDRM 测试许可 | 核对系统时间，分别记录许可是否加载、音频是否推进及实际听感 |

这些公开测试信号依赖外部服务的可用性，不需要 Spotify 登录、手动提供文件或搭建音频服务器。已预配的同一台设备无需重复预配。加密测试播放时将系统生成的许可请求发给确认过的 EZDRM 测试服务，不携带 Spotify 账号信息。

「自有媒体」支持有权使用的匿名 HTTPS `.m3u8` 和 `.mpd` 地址。使用同域、无需跳转的媒体分段和音频轨。可选填独立 HTTPS Widevine 许可服务，须支持直接的二进制请求及响应。不能输入凭据、带查询参数或签名的地址、Spotify 链接。自定义地址只在当前操作中保留，无磁盘音频缓存。暂未验证多密钥轮换、含明文开头的加密节目、跨域 CDN 和所有直播变体。

## 手动预配 Widevine

1. 在需要预配的设备上打开「音乐库 → 开发者选项 → Widevine 播放实验」，点「测试系统会话」。此操作保持离线。已通过的设备无需预配。
2. 只有出现「设备尚未预配」时，才会显示「联网预配 Widevine」。连上网络，阅读提示后点此按钮。无需 Spotify 登录、文件或手填地址。
3. 应用先复查会话。若仍缺少预配，应用将系统生成的设备请求直接发送到系统给出的 HTTPS 地址，再将响应交还给系统。请保持页面打开。应用不经过 SpotfurryAuth，不携带 Spotify 登录信息，也不会自动播放。
4. 「预配成功」表示全新会话已通过测试。遇到错误或离开页面后，先重新测试会话。应用不会自动重试。反馈时只需提供结果文字或 HTTP 状态码。

## 选择来源

| 入口 | 声音从哪里来 | 需要什么 |
|---|---|---|
| 音乐库 → 在线音频 | 本机音频输出 | 网络、可访问的清单与分段，受保护音轨需要设备会话和内容许可 |
| 音乐库 → 本地文件 | 本机音频输出 | 系统文件选择器、可读且可解码的音频，点播放后才开始 |
| 歌曲详情 → 在手表上播放 | 本机音频输出 | 独立的本机账号与可用输出，收到播放回执才更新队列 |
| 歌曲详情 → 遥控其他设备 | Spotify 当前活跃设备 | 沿用歌曲的本机账号或 Web 账号，点播前再次确认目标和权限，不转移播放 |
| 音乐库 → 开发者选项 → 手表本地试听 | 本机音频输出 | 内置两段离线样音，无需账号 |
| 开发者选项 → Widevine 播放实验 → 测试系统会话 | 无声 | 在本机打开并关闭一次系统会话，无需 Spotify 登录、文件或服务器 |
| Widevine 播放实验 → 选择加密 fMP4 | 本机音频输出，实验功能 | 已预配的设备、系统选择器、获授权的单音轨文件及内容方的 HTTPS 许可服务 |
| 开发者选项中的演示歌单 | 无声 | 用于查看界面，可从更多菜单退出 |

本机文件每次打开一首，不扫描曲库，不索取全盘读取权限，不保存长期文件访问权。部分手表没有系统文件选择器。若无法选择文件，可用内置样音检查耳机和后台播放。

Web 扫码与账号管理在「设置 → Spotify 账号」。「退出 Web 账号」不会清除本机登录。若要退出两个账号，还需在「设置 → PlayPlay v5 本机播放」中单独清除本机登录。歌曲详情和遥控的更多菜单支持原比例封面及原始页面链接，缓存只在内存中保留，最多 6 项、1 MiB。若旧登录未记录遥控权限，控制保持只读，可以在账号页重新授权。

旧实验源码和测试保留在 `review/wear-0.2.0` 的 `ccc5b62`。本分支不包含 Soloist 音频桥、网页凭据导入、局域网配对服务及 librespot 内核。开发者选项中的设备测试独立于 Spotify 账号和音乐库检查。

加密文件实验只适合有权使用的独立测试文件。选中后输入内容方提供的 HTTPS 许可地址，核对域名，再进入播放器手动点击播放。此时设备会向该域名提交系统生成的许可请求。请勿输入凭据、Spotify 链接或签名参数。此入口没有内置音源或默认服务器，单文件 fMP4 兼容性仍待真机验证。升级、验证与限制见 [HANDOFF.md](HANDOFF.md)。

## 项目结构

```text
.
├── app
│   ├── build.gradle.kts
│   ├── libs
│   │   └── README.md
│   └── src/main
│       ├── AndroidManifest.xml
│       ├── java/com/weifurry/spotfurry/audio
│       ├── java/com/weifurry/spotfurry/playback
│       ├── java/com/weifurry/spotfurry/stream
│       ├── java/com/weifurry/spotfurry/widevine
│       ├── java/com/weifurry/spotfurry/diagnostics
│       ├── java/com/weifurry/spotfurry/data/applemusic
│       ├── java/com/weifurry/spotfurry/data/auth
│       ├── java/com/weifurry/spotfurry/data/spotify
│       ├── java/com/weifurry/spotfurry/presentation
│       │   ├── components
│       │   ├── model
│       │   ├── navigation
│       │   ├── player
│       │   ├── routes
│       │   ├── MainActivity.kt
│       │   └── theme
│       └── res
├── gradle
│   └── libs.versions.toml
├── build.gradle.kts
└── settings.gradle.kts
```

## 构建与验证

使用 JDK 17、Android SDK 36 和 Build Tools 36.0.0。日常构建无需 Rust、NDK 或额外音频服务器。

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
python3 tools/check_daily_apk.py app/build/outputs/apk/debug/app-debug.apk
```

GitHub Actions 的 Android Build 工作流生成 `spotfurry-debug-apk`。安装前核对所选分支与提交号。

## Debug 签名

Debug 构建使用仓库内固定测试签名：

- 文件位置：`app/signing/spotfurry-debug.keystore`
- 用途：只用于 `debug APK` 和日常真机/模拟器测试
- 好处：本地构建和 GitHub Actions 产物签名一致，可以直接覆盖安装，不需要每次先卸载旧版本

这个 keystore 是公开测试签名，不是 release 签名。不要把正式发布签名、上架签名或任何私有 keystore 提交到仓库。

## Apple Music 实验模式

当前仓库已经预留 Apple Music 实验播放入口：

- 页面入口：`音乐库` → `开发者选项` → `Apple Music 实验`
- 扫码入口：`音乐库` → `开发者选项` → `Apple Music 实验` -> `手机扫码登录`
- 默认扫码后端：`https://spotfurry-auth.weifurry-c80.workers.dev`
- SDK 位置：`app/libs/`
- 配置方式：使用本机 Gradle 属性，不要写入仓库内的 `gradle.properties`
- 构建策略：没有 Apple MusicKit SDK 文件时仍可正常编译，实验页会显示 SDK 未安装
- 扫码策略：没有配置真实配对后端时，手表端不会生成二维码，避免扫到无法解析的占位域名

本机测试时建议把配置放到 `~/.gradle/gradle.properties`：

```properties
spotfurry.appleMusicDeveloperToken=你的短期 Apple Music developer token
spotfurry.appleMusicTestSongId=用于测试播放的 Apple Music catalog song ID
spotfurry.appleMusicAuthBaseUrl=https://你的 SpotfurryAuth Worker
```

也可以临时用命令行传入：

```sh
./gradlew :app:assembleDebug \
  -Pspotfurry.appleMusicDeveloperToken=... \
  -Pspotfurry.appleMusicTestSongId=... \
  -Pspotfurry.appleMusicAuthBaseUrl=...
```

注意事项：

- 不要提交 Apple `.p8` 私钥、developer token、music user token 或本地 SDK AAR。
- Apple MusicKit for Android SDK 需要从 Apple Developer 下载，放入 `app/libs/` 后由 App 运行时检测。
- 扫码登录会调用 SpotfurryAuth Worker 创建配对会话，并使用后端返回的 `pairUrl` 生成二维码。
- `spotfurry.appleMusicAuthBaseUrl` 必须是手机能访问到的真实 `https://` 地址，不能使用 `.invalid`、内网不可达地址或未部署的域名。
- 当前 Apple Music 集成是实验骨架，真正能否在 Wear OS 真机上播放，需要放入 SDK、配置 token 后实测。
- Apple Music 可以通过 MusicKit 在线播放，但不应把 Apple Music 歌曲下载或缓存成本地文件。

## Spotify 扫码与遥控

入口为 **设置 → Spotify 账号**。手机浏览器只负责扫码授权，手表不打开 WebView。账号页显示登录能否续期和已知的音乐库授权状态，可以直接重新授权，无须先清除旧登录。

- **音乐库**：在「音乐库」中浏览歌单、已点赞的歌曲和已收藏的专辑。专辑索引每页 5 张，曲目每页 10 首。歌曲详情只有点「遥控其他设备」才检查点播目标。分享或关注的歌单可能没有曲目访问权限。
- **自动发现**：本机 Desktop 已启用并授权时，打开播放器即可看到同一账号在 Flutify 等 Connect 设备上正在播放的歌曲、封面和进度；先打开播放器再在其他设备开始播放也能收到推送。没有在播曲目、首次只看到历史暂停记录或连接失败时保持空闲，不弹出错误。已显示的歌曲在同一设备暂停时保留恢复按钮（设备允许时）。自动发现不发送播放、暂停或转移指令，也不会自动登录或改用 Web 账号。
- **手动遥控**：需要查看打开前就已暂停的歌曲或排查连接问题时，点空闲播放器左下角 →「Spotify 遥控」。优先使用已启用且已授权的本机 Desktop 账号；没有可用的本机账号时才使用已登录的 Web 账号。也可在「设置 → Spotify 账号」明确选择「Web 账号遥控 / 查看 Web 播放状态」。歌曲详情的点播和遥控中收藏歌曲都沿用对应来源，失败不会切换账号重试。
- **手表遥控其他设备**：前台通过 Dealer WebSocket 接收推送，Connect State 注册为不可播放的隐藏观察端；不接收音频，不自动切换播放设备。设备页列出其他设备并标记当前目标，只允许向确认可控的活跃设备发送单曲点播、暂停 / 恢复、上下首、随机、循环及可用的音量指令。只读设备仍可显示曲目信息。控制请求被接受不等于已经播放，播放器以设备快照为准。队列最多显示推送中的 20 首后续曲目，保留重复项；仅在队列可见时分批补全缺失曲名。
- **连接与耗电**：只有亮屏、前台显示空闲播放器时才会开始自动发现，进入已显示的遥控队列可继续同步。本机准备中、正在播放、暂停时都优先保留本机会话。播放器和队列共用连接，进入曲库、熄屏或退到后台即释放，歌曲详情另按需检查。点「退出遥控」不会暂停其他设备，本次前台使用期间也不会自动跳回；可手动重开或退到后台再打开。断线后有限次重连，不重发控制指令；读取被拒或限流时停止重试。Web 遥控仍需手动选择，使用按需轮询。
- **手机遥控手表（实验，默认关闭）**：在「设置 → 允许手机遥控」开启，使用本机 Desktop 账号的曲库或搜索结果在手表开始播放。服务先以非活跃设备注册，再检查其他设备是否在播；仅在收到本机实际播放回执、目标无冲突时才尝试同步。确认同账号下的设备和曲目后显示「已连接」及设备名。向同账号设备公开型号、当前歌曲、进度、播放选项及最多 8 首后续曲目。不会上传本地文件或搜索词。Web、演示及其他音源不启用此功能。
- **遥控诊断**：注册成功但没有设备列表时，保持连接等待最多 10 秒，收到可安全上报的设备状态才会同步播放。上报后还要单独确认本机和曲目；没有回显不会开启控制。失败时开关下方显示本次诊断码：`S` 账号、`H` 握手、`R` 注册、`P` 播放上报、`L` 已连接后的状态变化。后续数字为原因，可附 HTTP 状态码；`A` 表示成功响应无正文或只有空白，`+` 表示本阶段收到设备状态推送。例如 `R01-204A` 表示注册返回 204 后未等到设备列表。只需反馈诊断码，不需要发日志或账号信息。
- **播放状态上报**：非活跃注册和前台观察端仍用 JSON；只有手表上报本机播放时改用二进制 Protobuf。上报回显同时支持 Protobuf 和 JSON，缺少有效回显不能启用遥控。HTTP 400 不换格式重发。`P24-400` 首次上报、`P25-400` 后续状态更新、`P26-400` 带新指令回执、`P27-400` 切歌；`P28-400` 表示收到的 400 并非来自本次上报请求。若错误信息提到已知字段，可附加固定类别：`T` 时间和进度、`I` 播放实例、`K` 曲目、`O` 选项、`R` 操作限制、`D` 设备、`C` 回执、`F` 格式、`P` 播放器。仅提示可能相关的字段，不表示已确认原因；不记录原始报文。
- **设备归属**：初次注册返回设备状态不完整时，在原来的 10 秒内等待更新，不会因收到了 HTTP 200 就接管播放。无活跃设备但仍有历史曲目时，仅在明确暂停或停止、未缓冲、无播放限制且列表中有本次可控手表时才尝试上报；不会把旧曲目当成手表的播放回执。原 `R03` 进一步区分了设备标识异常（`R14`）、状态冲突（`R15`）、活跃设备未列出或不可用（`R16` / `R17`）、历史曲目状态不明（`R18`）、在播或缓冲设备不明（`R19` / `R22`）等情况。
- **允许的操作**：暂停、恢复、播放时上下首、随机和循环。只控制已经由用户启动的手表队列；不接受播放转移、远程冷启动、任意点歌、拖动进度或调节系统音量。恢复和切歌仍受耳机及输出策略约束。其他设备已在播、状态不明确或服务端拒绝时不强制接管，手表本机播放仍可用。
- **后台与隐私**：反向遥控独立于前台观察端。手表在播及短暂暂停时随原播放服务维持连接，熄屏仍可接收控制；停止、关闭开关、账号变化或服务销毁时断开，并尽力注销临时设备。只持久化该开关，不保存遥控消息。该功能尚需用真实账号、手表和 Flutify 联调验证。
- **演示**：预置歌单、模拟进度和本地喜欢状态，不输出音乐、不写入 Spotify 收藏。选择演示歌单会退出遥控视图，不会暂停其他设备。
- **新版授权**：配对服务支持 PKCE 时，手表直接向 Spotify 换取令牌，用 Android Keystore 保护本地存储。需要发请求且令牌临近过期时按需续期；收到 401 最多刷新后重试一次。授权失效仍需扫码。
- **旧版兼容**：旧配对服务只支持用户明确选择的短期登录，不能把旧令牌自动升级为可续期登录。服务升级后重新授权一次，再确认账号页显示「自动续期已启用」及音乐库权限。

**时间检查**：创建 Spotify 配对会话时复用 HTTPS 响应的时间，不另发请求。若手表时间与服务端相差约两分钟或更多，扫码前会显示 `CLOCK` 和快慢方向。请开启手表的自动日期和时间，等同步后刷新。缺少可用时间或响应过慢时跳过检查。不会修改系统时间、清除账号或延长授权有效期。

**配对诊断 V3**：手机「授权已提交」表示配对服务已经收到授权码，不代表手表已登录。`T-LINK`、`T-SEND`、`T-HEAD`、`T-BODY` 分别对应连接 Spotify、发送表单、等待响应头和读取响应体；`T-HTTP` 表示服务返回的状态码，`P3-STORE` 表示手表安全存储失败。只反馈固定诊断标识，不要分享二维码、配对链接或授权信息。

遇到手表直连 Spotify 登录服务的网络故障时，可在没有可续期登录的情况下手动选择「尝试短期登录」。这会用新的二维码，由配对服务代换令牌，仅适用于可信的自建配对服务，无法自动续期。不会重用失败的授权码，也不代理音乐库或播放请求。右侧刷新按钮默认恢复 PKCE。

Desktop 和 Web 账号的扫码授权使用 `SpotfurryAuth` 的不同配对入口。已有本机授权时，自动发现和 Connect 遥控不经过配对服务，也不依赖自建的 Spotify Developer App。配对服务不转发音频。需要自定义配对服务时，在用户级 `~/.gradle/gradle.properties` 中设置 `spotfurry.spotifyAuthBaseUrl`（HTTPS）。不再把 Spotify 测试令牌或播放 URI 编入 APK。

[Wear OS 播放迁移评估及验收清单](docs/wear-playback-review.md)

### SpotifyAuth 后端

Spotify 扫码登录后端放在独立仓库 `SpotfurryAuth`，其部署与本客户端更新相互独立。

后端需要提供这些接口：

- 创建会话：`POST /api/spotify/pairing/start`
- 手表轮询：`GET /api/spotify/pairing/status?sessionId=...`
- 手机授权页：`GET /spotify/pair?s=...&p=...&code=...`
- Spotify 登录跳转：`GET /spotify/login?s=...&p=...`
- Spotify 回调：`GET /spotify/callback`

部署前需要在 Spotify Developer Dashboard 创建 App，并添加 Redirect URI：

```text
https://你的 Worker 域名/spotify/callback
```

部署 [SpotfurryAuth 手表协议版本](https://github.com/WeiFurryovo/SpotfurryAuth/tree/12f3cd0ed8c1895be28734d19caf91645ec57310) 或兼容版本。手表创建会话时发送 `X-Spotfurry-PKCE`，仅当响应包含 `pkce: true` 时使用一次性授权码。轮询使用 `Authorization: Bearer`，不在 URL 中放手表密钥。

在 `SpotfurryAuth` 的 Worker 中配置以下值，`SPOTIFY_CLIENT_SECRET` 仅旧版服务端换令牌需要：

```text
SPOTIFY_CLIENT_ID=你的 Spotify Client ID
SPOTIFY_CLIENT_SECRET=你的 Spotify Client Secret
SPOTIFY_REDIRECT_URI=https://你的 Worker 域名/spotify/callback
```

本地不要提交 Spotify Client Secret、access token、refresh token 或任何真实账号配置。
