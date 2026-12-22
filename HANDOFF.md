# Spotfurry 开发交接 · 2026-12-22

**接手点：`experiment/wear-local-audio`。** 先补齐手表本地试听的服务和界面，不要从 `main` 重新开发。此分支是按用户要求保存的未完成快照，**不能直接构建**。需要可安装基线时，请用下方 P0-04。当前不需要重新部署授权端，也不要让用户重新跑整套 P0 测试。

## 目标与边界

目标是 Spotfurry 自身在 Wear OS 播放完整 Spotify 曲目：手表独立 Wi-Fi、断开手机、不依赖官方 Spotify App 或手表 WebView、不要求用户配置代理，尽量不增加自建服务。手机扫码可以用于首次授权。优先验证本机音频链路，再确认本项目可用的授权播放入口，暂不优先添加搜索、歌词等功能。

目前 **未实现 Spotify 独立全曲播放**。已有的扫码、Web API 音乐库、对其他设备的遥控以及下面的自制样音是四件不同的事。官方 App 在这块表上能独立播放，不代表本应用也能使用同一音频入口。不要把 Spotify URI 当作媒体文件交给 ExoPlayer。此前的 SDK、Flutify 评估见 [播放迁移评估](docs/wear-playback-review.md)，其中早期测试数量不是最新数字。

## 仓库与版本

| 用途 | 仓库 / 分支 | 截止交接时的状态 |
|---|---|---|
| 继续开发 | `WeiFurryovo/Spotfurry` → `experiment/wear-local-audio` | `b2efc0e` 保存了 10 个实验文件，之后是本交接文档。基于 `65549b9`。 |
| 可构建基线 | [Spotfurry · P0-04](https://github.com/WeiFurryovo/Spotfurry/tree/65549b9abcbe5422b928a94197c49dfcaf11fae2) → `review/wear-playback` | 本地 96 个 JVM 测试及两种授权协议模拟联测通过；[Android Build #57](https://github.com/WeiFurryovo/Spotfurry/actions/runs/51074912355) 成功。CI 执行 assembleDebug，不代表真机验收。 |
| 扫码服务 | [SpotfurryAuth](https://github.com/WeiFurryovo/SpotfurryAuth/tree/6f33c85bda841ad613ed6620efe51a26c2646a0f) → `review/wear-p0` | `6f33c85`，31 个测试、类型检查、打包预检、[Worker CI #3](https://github.com/WeiFurryovo/SpotfurryAuth/actions/runs/51063943163) 通过。上次发布为 Cloudflare v17，回读 100% 流量。 |
| 独立诊断工具 | `WeiFurryovo/SpotfurryDeviceProbe` → `review/probe-0.1.1` | 仅供参考，独立包。0.1.1 修正 FLAC 提取器已经输出 PCM 时的判断，原 0.1.0 在 `034ef36`。不需要先装探针。 |

三个仓库都保留原 `main`，不把实验直接合并进主线。若模型只能查看默认分支，请显式指定分支或提交 SHA。

## 从这里继续（按顺序）

源码根目录为 `app/src/main/java/com/weifurry/spotfurry/`。现在缺失的两个文件不是下载失败：它们还没有写。

1. **`audio/LocalAudioService.kt`**：Manifest 已声明 `.audio.LocalAudioService`，非导出，类型 `mediaPlayback`，已加前台服务和唤醒锁权限。计划由 `MediaSessionService` 持有单一 `ExoPlayer` 与 `MediaSession`，不要让 Activity 或 Composable 重建播放器。仅由用户点击开始，播放两个内置资源；处理暂停、继续、切换、停止、播完、音频焦点、耳机断开、异常和资源释放，避免意外外放或后台自动重播。确保可从系统媒体控件停止。
2. **`presentation/routes/LocalAudioRoute.kt`**：`presentation/SpotfurryApp.kt` 已 import 并调用 `LocalAudioRoute(onBack = { ... })`，因此当前会报未解析引用。`presentation/navigation/SpotfurryScreen.kt` 与 `presentation/routes/LibraryRoute.kt` 已接入「音乐库 → 手表本地试听」。接入实际播放器状态，按生命周期连接、释放 UI 控制器，返回表盘不应导致在播音频重启。界面应明确是本地样音，不能借用 Spotify 遥控队列或演示进度。
3. **复用已有文件**：`audio/LocalTrial.kt` 只有 `TrialPhase`、`TrialCommand`、`TrialSnapshot` 和命令可用性规则，不会出声。`app/src/main/res/raw/local_morning.ogg`（晨光）和 `local_night.ogg`（夜航）各 24 秒、单声道、24 kHz、576000 帧；已经入库，不必重新生成。可选生成器 `tools/make_local_samples.py` 依赖 Python 3 和 libsndfile。版本目录和 `app/build.gradle.kts` 已声明 Media3 ExoPlayer、Session 1.11.2。
4. **验证**：补 `TrialSnapshot` 状态转换、进度边界、重复点击、准备中停止及结束释放测试。资源和依赖已变，必须完整构建，不能复用旧 APK 的资源和第三方 DEX 来打实验包。没有可用的本地试听 APK；#57 和 96 项测试只属于 P0 基线。
5. **真机验收**：低音量、耳机与手表直连，离线打开试听，确认进入页面不自动播放。实际听到两段不同音频，验证暂停时进度不动、继续、切换、停止，返回表盘和熄屏后播放持续且回到页面进度正确，耳机断开或失去焦点时不意外外放，结束后不留播放通知或唤醒锁。确认不影响 Spotify 登录和遥控。记录实际听感，不仅看进度条。
6. **之后才是 Spotify 音源**：重新核实官方允许本项目使用、可在目标表运行的原生全曲播放接口。没有授权音源时保持两个模块分离。最终验收要求是无手机连接、无官方 App 依赖、无 WebView、无自建音频代理时，由 Spotfurry 自身完整播放未缓存的 Spotify 曲目。独立样音实验不能替代这一步。

## 构建与恢复

```sh
# 新环境，已有仓库则只需 fetch 并切到相应分支；有本地修改时先保存。
git clone --branch experiment/wear-local-audio https://github.com/WeiFurryovo/Spotfurry.git
cd Spotfurry
git status -sb
git log -4 --oneline
git diff --stat 65549b9..HEAD

# 要立即构建 P0，不动实验工作树：
git worktree add --detach ../Spotfurry-P0-check 65549b9abcbe5422b928a94197c49dfcaf11fae2
(cd ../Spotfurry-P0-check && ./gradlew :app:testDebugUnitTest :app:assembleDebug)

# 补齐两个缺失文件后，在实验分支执行：
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

标准环境：JDK 17，Android SDK Platform 36、Build Tools 36.0.0，使用仓库 Gradle Wrapper 9.3.1。包名 `com.weifurry.spotfurry`，minSdk 26、targetSdk 36。输出 `app/build/outputs/apk/debug/`。使用现有测试签名，绝不用于正式发布。`.github/workflows/android-build.yml` 仅 main 推送、PR、手动触发；推送实验分支后手动选择该分支运行 Android Build，核对 `head_sha` 和 `spotfurry-debug-apk`，另跑单测。

手机上三个仓库在 `Download/GitHub/` 下，使用 Linux 环境访问。共享存储不适合符号链接和可执行位；优先用标准 Linux 目录或 GitHub Actions。此前本机为实验额外下载 Gradle/Build Tools 时分片失败，不要反复下载或把缺失分片当成源码问题。临时缓存、绝对路径脚本、APK 和签名私密材料不是交接依赖。手机 `Download/Spotfurry-p0-04-debug.apk` 是复用 #55 资源和依赖、本地重编应用代码的已验签基线包，不是 #57 原始产物，也不含试听服务。

## 已有能力与容易误判的现象

- `d1cff3e`：扫码 PKCE、Keystore 保护、按需续期、真实歌单及已喜欢歌曲、分页和远端点播。单条遥控命令 403 不再使整个遥控中断。重点文件为 `data/spotify/SpotifySession.kt`、`SpotifyLibraryClient.kt`、`SpotifyPlaybackClient.kt` 和 `presentation/player/RemoteCommandQueue.kt`。
- `fab344e`：配对诊断 V3，区分直连阶段、HTTP 和存储错误；仅符合条件的传输错误才提供用户确认的短期登录，不能替换可续期登录。`65549b9`：复用创建配对时的 HTTPS Date 估算表端时差，可靠采样偏差达到两分钟时提示 `CLOCK`，不改系统时间、令牌有效期或登录状态。
- 用户反馈校准手表时间后，网页「授权已提交」但手表请求失败的问题解决，之后初测未再反馈异常。未逐项确认具体 APK、登录方式、跨令牌过期后的自动续期、P0-04 时钟提示。不要为了测试改系统时钟、清登录或要求重复整套验收。
- Worker 支持 `X-Spotfurry-PKCE` 和旧版配对；手机「授权已提交」不等于手表已换到令牌。v17 修复旧版请求重定向参数不兼容，以及令牌兑换失败被误报二维码过期。`L502` 为旧版兑换失败，`C403/C409/C410` 分别为请求不匹配、重复或处理中、配对过期或已领取。诊断只收固定错误标识，禁止收集二维码、配对码、回调链接、令牌、密钥。
- 后端通常无需改动；如确需维护，保留现有 `PAIRING_SESSION`、两项 Spotify Secrets、查询串脱敏、关闭调用日志。先确认是 `spotfurry-auth` 原 Worker，再检查 `/api/health` 的 `spotifyOAuthConfigured`、`spotifyWatchPkce`、`spotifyWatchPkceConfigured`、`spotifyWatchScopesConfigured`。这些值只反映配置，不证明真实账号授权。后端用 Node 24，执行 `npm ci && npm run check && npm test && npm run dry-run`，不要把预检当作部署。

## 目标机与测试证据

TicWatch Pro 3 国际版，Wear OS 3.5 / Android 11（API 30），454×454 圆屏、320 dpi，系统仅 `armeabi-v7a`/`armeabi` 32 位，内存约 887 MiB。避免 arm64-only 依赖。独立探针实测 AAC-LC、Opus、Vorbis 样本通过，30 秒 WAV 外放完整，有后台及熄屏进度；未确认蓝牙实际路由。0.1.0 的 FLAC `WrongType` 不能推出不支持 FLAC；探针未报告 Widevine 也不能据此推断其他应用的能力。以上均不是 Spotfurry 的 Media3 验收结果。
