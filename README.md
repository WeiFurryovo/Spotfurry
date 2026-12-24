# Spotfurry

> **圆屏播放器** · `review/wear-media-ui` 从 #72 继续。标题可打开音乐库，本地试听标题打开记录。音量与更多在主控下方。
>
> **手表播放验证见 [HANDOFF.md](HANDOFF.md)。** `review/wear-playback-qa` 基于 `experiment/wear-widevine` 的 `a658e54`（Android Build #70），增加本地试听记录。手表独立播放 Spotify 全曲仍待实机确认。

Spotfurry 是一个 `Wear OS` 手表端音乐播放器原型，目标不是照抄手机端播放器，而是先做出一个适合圆形小屏的 `流媒体播放体验`。

当前仓库已经初始化为一个可继续扩展的首版工程骨架，重点先放在三个问题：

1. 手表上怎么快速浏览内容。
2. 手表上怎么快速回到“正在播放”。
3. 小屏幕里怎么把队列、资料库、播放控制串成一条顺手的交互链。

## 当前已实现

- `Wear OS + Kotlin + Compose for Wear OS` 项目结构
- 首页 `Home` 与播放页共用固定高度的圆屏控件，标注遥控或演示来源
- 播放页 `Now Playing`，包含播放/暂停、上一首、下一首、喜欢、随机、重复、音量调节
- 资料库页 `Library`，可切换不同的预置歌单队列
- 队列页 `Queue`，可直接点选队列中的歌曲
- 本地假数据与播放器状态模型，已经形成一个可交互的闭环
- Apple Music 实验页，可检测本地 MusicKit SDK、发起登录并测试 catalog 歌曲播放
- Apple Music 扫码登录原型，手表显示二维码和短码，手机端后续可通过配对后端完成授权
- Spotify 扫码、音乐库、已有设备遥控，另有独立的实验播放入口
- 音乐库 → 实验与本机工具 → 手表本地试听，支持离线样音、切换、暂停以及查看最近一次试听记录

## 项目结构

```text
.
├── app
│   ├── build.gradle.kts
│   ├── libs
│   │   └── README.md
│   └── src/main
│       ├── AndroidManifest.xml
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

## 设计取向

- 以手表场景优先，不按手机思路硬缩小
- 把“正在播放”做成最高优先级入口
- 页面结构尽量少层级，避免用户在小屏幕里迷路
- 先把本地状态模型跑通，再接真实鉴权和在线播放控制
- 真实平台播放优先验证 Apple Music，因为 MusicKit for Android 更接近“App 内直接播放完整曲库”的目标

## 下一步建议

### 第一阶段

- 在真机手表上验证 Apple MusicKit SDK 是否能登录和在线播放
- 把假数据替换成真实的领域层与仓库层
- 增加专辑封面、真实播放进度、收藏列表

### 第二阶段

- 接入 Apple Music catalog / library 数据
- 将首页播放按钮切到真实 MusicKit 播放状态
- 处理未登录、未订阅、SDK 不可用、播放失败等状态

### 第三阶段

- 验证无 WebView 的原生授权与本机播放入口，保持遥控与本机播放分离
- 在真机验证 Media3 的熄屏播放、耳机断开和连续切换
- 增加 Tile、Complication、通知控制和语音入口
- 针对圆屏和方屏分别优化布局

## 开发说明

当前工程已经包含 Gradle Wrapper，可直接用仓库内的 `./gradlew` 构建。验证命令：`./gradlew :app:testDebugUnitTest :app:assembleDebug`。

你本地继续推进时建议：

1. 用 Android Studio 打开本项目。
2. 安装 `JDK 17+` 与最新的 Wear OS SDK。
3. 执行 `./gradlew assembleDebug --stacktrace` 验证构建。
4. 需要包含原生库的完整调试包时，按 [交接文档](HANDOFF.md) 使用 Android Build。在真机确认音频输出。

## 自动构建

仓库已经添加 GitHub Actions 工作流：

- 文件位置：`.github/workflows/android-build.yml`
- 触发方式：`push 到 main`、`pull request`、手动 `workflow_dispatch`
- 构建内容：`debug APK`
- 产物位置：Actions 页面中的 `spotfurry-debug-apk`

当前工作流安装 JDK 17、Android SDK 36、NDK 和 Rust 目标，生成 ARM 原生库，再运行单元测试和 debug 构建。

## Debug 签名

Debug 构建使用仓库内固定测试签名：

- 文件位置：`app/signing/spotfurry-debug.keystore`
- 用途：只用于 `debug APK` 和日常真机/模拟器测试
- 好处：本地构建和 GitHub Actions 产物签名一致，可以直接覆盖安装，不需要每次先卸载旧版本

这个 keystore 是公开测试签名，不是 release 签名。不要把正式发布签名、上架签名或任何私有 keystore 提交到仓库。

## Apple Music 实验模式

当前仓库已经预留 Apple Music 实验播放入口：

- 页面入口：`音乐库` -> `Apple Music 实验`
- 扫码入口：`音乐库` -> `Apple Music 实验` -> `手机扫码登录`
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

入口：**音乐库 → Spotify 遥控与账号**。手机浏览器只负责扫码授权，手表不打开 WebView。账号页显示登录能否续期和已知的音乐库授权状态，可以直接重新授权，无须先清除旧登录。

- **音乐库**：在「音乐库 → Spotify 音乐库」浏览歌单、歌单曲目和已喜欢的歌曲，每页 10 项。点开歌曲后确认点播，命令发往已有的 Spotify 播放设备。没有可用设备时请先在 Spotify 中开始播放。分享或关注的歌单可能没有曲目访问权限。
- **遥控**：展示 Web API 返回的当前曲目和设备，而非完整的远端队列。单条命令收到 403 时只提示该操作失败；读取播放状态被拒绝、登录失效或限流时才停止轮询。即使设备名叫 Watch，也不说明 Spotfurry 在手表上输出了音频。
- **演示**：预置歌单、模拟进度和本地喜欢状态，不输出音乐、不写入 Spotify 收藏。选择演示歌单会退出遥控视图，不会暂停其他设备。
- **新版授权**：配对服务支持 PKCE 时，手表直接向 Spotify 换取令牌，用 Android Keystore 保护本地存储。需要发请求且令牌临近过期时按需续期；收到 401 最多刷新后重试一次。授权失效仍需扫码。
- **旧版兼容**：旧配对服务只支持用户明确选择的短期登录，不能把旧令牌自动升级为可续期登录。服务升级后重新授权一次，再确认账号页显示「自动续期已启用」及音乐库权限。

**时间检查**：创建 Spotify 配对会话时复用 HTTPS 响应的时间，不另发请求。若手表时间与服务端相差约两分钟或更多，扫码前会显示 `CLOCK` 和快慢方向。请开启手表的自动日期和时间，等同步后刷新。缺少可用时间或响应过慢时跳过检查。不会修改系统时间、清除账号或延长授权有效期。

**配对诊断 V3**：手机「授权已提交」表示配对服务已经收到授权码，不代表手表已登录。`T-LINK`、`T-SEND`、`T-HEAD`、`T-BODY` 分别对应连接 Spotify、发送表单、等待响应头和读取响应体；`T-HTTP` 表示服务返回的状态码，`P3-STORE` 表示手表安全存储失败。只反馈固定诊断标识，不要分享二维码、配对链接或授权信息。

遇到手表直连 Spotify 登录服务的网络故障时，可在没有可续期登录的情况下手动选择「尝试短期登录」。这会用新的二维码，由配对服务代换令牌，仅适用于可信的自建配对服务，无法自动续期。不会重用失败的授权码，也不代理音乐库或播放请求。右侧刷新按钮默认恢复 PKCE。

扫码与遥控使用 `SpotfurryAuth` 做授权。Soloist 实验依赖独立的音频服务器，与扫码服务分开。需要自定义配对服务时，在用户级 `~/.gradle/gradle.properties` 中设置 `spotfurry.spotifyAuthBaseUrl`（HTTPS）。不再把 Spotify 测试令牌或播放 URI 编入 APK。

[Wear OS 播放迁移评估及验收清单](docs/wear-playback-review.md)

### SpotifyAuth 后端

Spotify 扫码登录后端放在独立仓库 `SpotfurryAuth`，本仓库的 `server/soloist-bridge` 属于另一个实验服务。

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
