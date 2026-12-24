# Spotfurry 手表播放验证 · 2026-12-24

## 圆屏播放界面

`review/wear-media-ui` 从 `review/wear-playback-qa` 的 `97700b8`（#72）继续。首页与正在播放共用 `NowPlayingRoute`。轻触歌名打开音乐库，音量按当前来源分别控制演示值、遥控设备或本机媒体音量。更多菜单提供队列、随机、循环等可用选项。Spotify 遥控只展示当前曲目。

本地试听左键停止，右键切换，加载时可用中键取消。点标题或更多查看记录，225 dp 及以上还有记录快捷键。报告中的「内置扬声器」表示本机音频路由，在手机上运行同样会显示该文案。请单独注明测试设备。

尺寸参考 [Wear OS 媒体控制](https://developer.android.com/design/ui/wear/guides/patterns/media/controls)，界面和回调分离参考 [Horologist Material 3](https://google.github.io/horologist/media-ui-material3/)。保留现有的 Wear Compose Material 3、Navigation 3 和播放器后端。

## 试听验证基线

`review/wear-playback-qa` 基于 `experiment/wear-widevine` 的 `a658e54`（[Android Build #70](https://github.com/WeiFurryovo/Spotfurry/actions/runs/51363464894)）。`f63e19e` 已完成 Media3 试听服务及页面。#70 可用作对照包，新增记录卡和回调修复只在验证分支中。保留既有登录，不必重新配对。

## 用手表做一次离线验证

打开 **音乐库 → 实验与本机工具 → 手表本地试听**。两段内置样音各 24 秒。建议先调低手表音量，将蓝牙耳机直接连到手表，打开「仅蓝牙耳机播放」。试听不需要账号、网络或音频服务器。

1. 打开页面应保持安静。手动开始，确认耳机中实际有声。暂停几秒确认进度不动，再继续。
2. 连续切换三次，每次等到播放开始。应依次听到不同样音，记录卡显示切换 3 次。重复点击造成的无效命令不应计数。
3. 返回表盘并熄屏约 8 秒，再亮屏返回。检查播放是否连续、进度是否从原位置推进，并查看「最近一次试听」的输出和非交互进度。可让一段样音自然结束，检查系统媒体通知是否退出。
4. 新开一轮，播放中断开耳机。确认没有突然外放，重连后没有自动播放。若出现外放，立即停止并记录当时的输出类型。

记录卡只保留本次进程内最近一轮的结果，下一轮开始时重置。输出来自播放器 AudioTrack 的最近一次有效路由，不读取设备名。非交互进度累计系统处于非交互状态时的播放位置增量，可能包含息屏显示。跳转距离及暂停时间不计入。未收到路由或屏幕事件时可能显示「未采到」。返回表盘本身不一定会进入非交互状态。听感、漏音和后台连续性仍需单独确认。

## 验收范围

- 自动测试通过只说明被测试的状态转换符合预期。请记录构建号、手表型号、输出类型、进度、切换次数、听感和断开后的行为。无需提供账号、配对码或日志原文。
- 本地试听、演示队列、Spotify Connect 遥控都无法证明独立播放。最终目标是断开手机、仅手表 Wi-Fi、不依赖官方 App、WebView 或音频代理，由应用通过获准的播放入口播完一首未缓存的完整曲目。尚无本机全曲验收结论。
- 分支包含原生播放、Widevine 和 Soloist 实验。Soloist 依赖另一台音频服务器，需单独记录其结果。SpotfurryAuth 只负责配对，无须为了离线试听变更线上服务。

## 构建与回归

在 GitHub Actions 手动运行对应分支的 Android Build，核对提交 SHA，取 `spotfurry-debug-apk`。完整流程见 `.github/workflows/android-build.yml`，使用 JDK 17、SDK 36、Build Tools 36.0.0、NDK 28.2.13676358，先构建 ARMv7 和 ARM64 原生库，再运行以下 Gradle 任务。仅运行 Gradle 不会补齐缺失的 Rust 原生库。

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

`review/wear-playback` 的 `65549b9` 是较早的 P0-04 扫码与遥控基线。`main`、P0-04 和 `experiment/wear-local-audio` 不能代表本分支状态。

## 已有能力与容易误判的现象

- `d1cff3e`：扫码 PKCE、Keystore 保护、按需续期、真实歌单及已喜欢歌曲、分页和远端点播。单条遥控命令 403 不再使整个遥控中断。重点文件为 `data/spotify/SpotifySession.kt`、`SpotifyLibraryClient.kt`、`SpotifyPlaybackClient.kt` 和 `presentation/player/RemoteCommandQueue.kt`。
- `fab344e`：配对诊断 V3，区分直连阶段、HTTP 和存储错误；仅符合条件的传输错误才提供用户确认的短期登录，不能替换可续期登录。`65549b9`：复用创建配对时的 HTTPS Date 估算表端时差，可靠采样偏差达到两分钟时提示 `CLOCK`，不改系统时间、令牌有效期或登录状态。
- 用户反馈校准手表时间后，网页「授权已提交」但手表请求失败的问题解决，之后初测未再反馈异常。未逐项确认具体 APK、登录方式、跨令牌过期后的自动续期、P0-04 时钟提示。不要为了测试改系统时钟、清登录或要求重复整套验收。
- Worker 支持 `X-Spotfurry-PKCE` 和旧版配对；手机「授权已提交」不等于手表已换到令牌。v17 修复旧版请求重定向参数不兼容，以及令牌兑换失败被误报二维码过期。`L502` 为旧版兑换失败，`C403/C409/C410` 分别为请求不匹配、重复或处理中、配对过期或已领取。诊断只收固定错误标识，禁止收集二维码、配对码、回调链接、令牌、密钥。
- 后端通常无需改动；如确需维护，保留现有 `PAIRING_SESSION`、两项 Spotify Secrets、查询串脱敏、关闭调用日志。先确认是 `spotfurry-auth` 原 Worker，再检查 `/api/health` 的 `spotifyOAuthConfigured`、`spotifyWatchPkce`、`spotifyWatchPkceConfigured`、`spotifyWatchScopesConfigured`。这些值只反映配置，不证明真实账号授权。后端用 Node 24，执行 `npm ci && npm run check && npm test && npm run dry-run`，不要把预检当作部署。

## 目标机与测试证据

TicWatch Pro 3 国际版，Wear OS 3.5 / Android 11（API 30），454×454 圆屏、320 dpi，系统仅 `armeabi-v7a`/`armeabi` 32 位，内存约 887 MiB。避免 arm64-only 依赖。独立探针实测 AAC-LC、Opus、Vorbis 样本通过，30 秒 WAV 外放完整，有后台及熄屏进度；未确认蓝牙实际路由。0.1.0 的 FLAC `WrongType` 不能推出不支持 FLAC；探针未报告 Widevine 也不能据此推断其他应用的能力。以上均不是 Spotfurry 的 Media3 验收结果。
