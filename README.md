# Spotfurry 0.4.0 · Wear OS 手表播放实验

基于 `review/wear-0.3.2-provision`（`fdb0617`）。通过内置 GeckoView 运行 Spotify 官方 Web Playback SDK，让手表自己成为 Spotify Connect 设备。播放时不依赖手机、官方 Spotify 应用或系统 WebView。**这是实验性网页播放端，不是原生歌曲解密或离线下载。** 需要兼容的手表、Spotify Premium、联网和相应权限，尚未确认目标表能否实际出声。

## 在手表上播放

1. 打开「音乐库 → 手表独立播放」。扫码登录只用于授权。若提示缺少 `streaming`，见[安装与配对说明](docs/watch-player.md#授权配置)，只重新扫码不一定能解决。
2. 从「Spotify 音乐库」搜索，或打开歌单或已喜欢的歌曲。选歌 →「在手表播放」→ 在内置播放页轻点开始。初次加载内核需要时间。另一个入口「遥控其他设备」不在手表出声。
3. 播放器可暂停、继续、切歌、调节系统媒体音量。「更多」里可查看封面、当前页队列、前后跳转或停止。曲目切换等操作取决于 SDK 许可。

安装包架构、授权范围、错误码、数据边界及手表操作见 [0.4.0 说明](docs/watch-player.md)。保留旧版的本地文件、离线样音及独立 Widevine 诊断。

## 手动预配 Widevine

1. 在需要预配的设备上打开「音乐库 → 开发者选项 → Widevine 播放实验」，点「测试系统会话」。此操作保持离线。已通过的设备无需预配。
2. 只有出现「设备尚未预配」时，才会显示「联网预配 Widevine」。连上网络，阅读提示后点此按钮。无需 Spotify 登录、文件或手填地址。
3. 应用先复查会话。若仍缺少预配，应用将系统生成的设备请求直接发送到系统给出的 HTTPS 地址，再将响应交还给系统。请保持页面打开。应用不经过 SpotfurryAuth，不携带 Spotify 登录信息，也不会自动播放。
4. 「预配成功」表示全新会话已通过测试。遇到错误或离开页面后，先重新测试会话。应用不会自动重试。反馈时只需提供结果文字或 HTTP 状态码。

## 选择来源

| 入口 | 声音从哪里来 | 需要什么 |
|---|---|---|
| 音乐库 → 本地文件 | 本机音频输出 | 系统文件选择器、可读且可解码的音频，点播放后才开始 |
| 歌曲详情 → 在手表播放 | 此手表上的 Spotify 网页播放端 | Premium、streaming、点播权限、兼容的受保护媒体能力 |
| 歌曲详情 → 遥控其他设备 | Spotify 当前活跃设备 | 登录、遥控权限和可控设备，点击点播时再次确认设备 |
| 音乐库 → 开发者选项 → 手表本地试听 | 本机音频输出 | 内置两段离线样音，无需账号 |
| 开发者选项 → Widevine 播放实验 → 测试系统会话 | 无声 | 在本机打开并关闭一次系统会话，无需 Spotify 登录、文件或服务器 |
| Widevine 播放实验 → 选择加密 fMP4 | 本机音频输出，实验功能 | 已预配的设备、系统选择器、获授权的单音轨文件及内容方的 HTTPS 许可服务 |
| 开发者选项中的演示歌单 | 无声 | 用于查看界面，可从更多菜单退出 |

本机文件每次打开一首，不扫描曲库，不索取全盘读取权限，不保存长期文件访问权。部分手表没有系统文件选择器。若无法选择文件，可用内置样音检查耳机和后台播放。

首次扫码与账号管理在「音乐库 → 遥控与账号」。歌曲详情和遥控的更多菜单支持原比例封面及原始页面链接，缓存只在内存中保留，最多 6 项、1 MiB。若旧登录未记录遥控权限，控制保持只读，可以在账号页重新授权。

旧实验源码和测试保留在 `review/wear-0.2.0` 的 `ccc5b62`。本分支不包含 Soloist 音频桥、网页凭据导入、局域网配对服务及 librespot 内核。在歌曲详情展开「原生 Widevine 说明」可查看原生文件路径与网页播放的差异。该操作不会请求歌曲许可证。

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
│       ├── assets
│       ├── java/com/weifurry/spotfurry/watch
│       ├── java/com/weifurry/spotfurry/audio
│       ├── java/com/weifurry/spotfurry/playback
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

使用 JDK 17、Android SDK Platform 37.2 和 Build Tools 37.0.0，运行要求仍为 API 26 及以上、targetSdk 36。内核取自 Mozilla Maven 仓库，构建无需 Rust、NDK 或额外音频服务器。省空间的单架构构建：

```sh
./gradlew :app:assembleDebug -Pspotfurry.watchAbi=armeabi-v7a
./gradlew :app:assembleDebug -Pspotfurry.watchAbi=arm64-v8a
```

每次输出同一路径，构建下一架构前请先复制 APK。不指定属性时包含 ARM32、ARM64 和 x86_64。CI 也可执行：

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

入口为 **音乐库 → 遥控与账号**。手机浏览器只负责扫码授权。账号页分别显示续期、音乐库、手表播放和遥控权限，可以直接重新授权，无须先清除旧登录。手表网页播放只在手动点播后启动内置浏览器。

- **音乐库**：支持搜索歌曲、浏览歌单、歌单曲目和已喜欢的歌曲，每页 10 项。手表点播不需要先开启其他播放设备。仅在展开「遥控其他设备」后检查远端目标。分享或关注的歌单可能没有曲目访问权限。
- **遥控**：展示 Web API 返回的当前曲目和设备，而非完整的远端队列。单条命令收到 403 时只提示该操作失败；读取播放状态被拒绝、登录失效或限流时才停止轮询。即使设备名叫 Watch，也不说明 Spotfurry 在手表上输出了音频。
- **演示**：预置歌单、模拟进度和本地喜欢状态，不输出音乐、不写入 Spotify 收藏。选择演示歌单会退出遥控视图，不会暂停其他设备。
- **新版授权**：配对服务支持 PKCE 时，手表直接向 Spotify 换取令牌，用 Android Keystore 保护本地存储。需要发请求且令牌临近过期时按需续期；收到 401 最多刷新后重试一次。授权失效仍需扫码。
- **旧版兼容**：旧配对服务只支持用户明确选择的短期登录，不能把旧令牌自动升级为可续期登录。服务升级后重新授权一次，再确认账号页显示「自动续期已启用」及音乐库权限。

**时间检查**：创建 Spotify 配对会话时复用 HTTPS 响应的时间，不另发请求。若手表时间与服务端相差约两分钟或更多，扫码前会显示 `CLOCK` 和快慢方向。请开启手表的自动日期和时间，等同步后刷新。缺少可用时间或响应过慢时跳过检查。不会修改系统时间、清除账号或延长授权有效期。

**配对诊断 V3**：手机「授权已提交」表示配对服务已经收到授权码，不代表手表已登录。`T-LINK`、`T-SEND`、`T-HEAD`、`T-BODY` 分别对应连接 Spotify、发送表单、等待响应头和读取响应体；`T-HTTP` 表示服务返回的状态码，`P3-STORE` 表示手表安全存储失败。只反馈固定诊断标识，不要分享二维码、配对链接或授权信息。

遇到手表直连 Spotify 登录服务的网络故障时，可在没有可续期登录的情况下手动选择「尝试短期登录」。这会用新的二维码，由配对服务代换令牌，仅适用于可信的自建配对服务，无法自动续期。不会重用失败的授权码，也不代理音乐库或播放请求。右侧刷新按钮默认恢复 PKCE。

扫码与遥控使用 `SpotfurryAuth` 做授权。本版本不转发音频。需要自定义配对服务时，在用户级 `~/.gradle/gradle.properties` 中设置 `spotfurry.spotifyAuthBaseUrl`（HTTPS）。不再把 Spotify 测试令牌或播放 URI 编入 APK。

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
SPOTIFY_SCOPES=user-read-playback-state user-modify-playback-state user-library-read playlist-read-private playlist-read-collaborative streaming
```

本地不要提交 Spotify Client Secret、access token、refresh token 或任何真实账号配置。
