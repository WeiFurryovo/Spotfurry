# Spotfurry：Wear OS 播放迁移评估

## 决策

保留 Kotlin 与 Wear Compose，先区分界面演示、Spotify 设备遥控和异常提示。不把 Flutify 整个 Rust 库塞进 APK，不引入 Flutter 和音频代理。这次移除表端 Spotify WebView 实验，保留手机扫码与已有设备遥控。**本分支没有实现 Spotify 本机全曲播放。** 现有扫码仍使用 SpotfurryAuth，不等于完全没有服务端。

要批准下一阶段的 Spotify 原生播放接入，必须先找到可供本项目使用、可在目标手表运行的授权播放接口。扫码成功、远端播放状态为真或出现名为 Watch 的设备，都不是独立播放的证据。

## 为什么不直接移植 Flutify

核对版本：[Flutify 6c96e99](https://github.com/is-hp-is-mad/Flutify/tree/6c96e99346f3fa18ab9206cf6f1ea4c344eaba10)、[Spotfurry 6adbef8](https://github.com/WeiFurryovo/Spotfurry/tree/6adbef876b0d0058321111c604ce4acffc2122e6)、[SpotfurryAuth b763780](https://github.com/WeiFurryovo/SpotfurryAuth/tree/b763780c006fcde86a66d567a6ebe438a7c1bc15)。以下路径指这三个版本，不是对所有未来版本的判断。

| 责任 | Flutify 中的证据 | 对 Spotfurry 的意义 |
| --- | --- | --- |
| Rust 调用边界 | [Cargo.toml](https://github.com/is-hp-is-mad/Flutify/blob/6c96e99346f3fa18ab9206cf6f1ea4c344eaba10/rust/flutify_core/Cargo.toml#L8-L28) 和 [桥接配置](https://github.com/is-hp-is-mad/Flutify/blob/6c96e99346f3fa18ab9206cf6f1ea4c344eaba10/flutter_rust_bridge.yaml) | Rust 有动态库产物，现有桥接目标是 Dart，不是可直接从 Kotlin 调用的完整播放器 SDK。引入还要维护绑定、异步取消、生命周期和多 ABI 测试。 |
| 队列与来源 | [PlaybackProvider](https://github.com/is-hp-is-mad/Flutify/blob/6c96e99346f3fa18ab9206cf6f1ea4c344eaba10/lib/providers/playback_provider.dart#L31-L68)、[PlaybackPort](https://github.com/is-hp-is-mad/Flutify/blob/6c96e99346f3fa18ab9206cf6f1ea4c344eaba10/lib/services/playback/playback_port.dart) | 队列和本地、接收端、遥控接口在 Dart。借鉴职责划分，不移植 Flutter 对象。 |
| 进度与控制 | [RoutedAudioEngine](https://github.com/is-hp-is-mad/Flutify/blob/6c96e99346f3fa18ab9206cf6f1ea4c344eaba10/lib/services/audio/routed_audio_engine.dart#L11-L54)、[系统媒体控制](https://github.com/is-hp-is-mad/Flutify/blob/6c96e99346f3fa18ab9206cf6f1ea4c344eaba10/lib/services/media_controls/audio_service_media_controls.dart) | 只接受当前来源的状态；本机播放器将来应以播放器事件和实际位置为准，而不是 UI 计时器。 |
| 表端兼容性 | [登录界面](https://github.com/is-hp-is-mad/Flutify/blob/6c96e99346f3fa18ab9206cf6f1ea4c344eaba10/lib/ui/screens/auth/web_login_screen.dart#L631)、[Android 依赖](https://github.com/is-hp-is-mad/Flutify/blob/6c96e99346f3fa18ab9206cf6f1ea4c344eaba10/android/app/build.gradle.kts#L88-L95) | 上游存在内嵌网页登录和依赖系统媒体能力的路径，不能把手机上可用当成手表上可用。 |

[ARMv7 自测包](https://github.com/is-hp-is-mad/Flutify/releases/tag/v0.19.452-selftest) 的 ZIP 目录含 `lib/armeabi-v7a/librust_lib_flutify.so`（10,697,428 字节），读到 ELF32 / ARM 文件头。仅检查目录和片段，未安装或运行该 APK，也没有校验整个 APK 的摘要。库的文件大小不代表运行内存。能编译出 32 位库与能在 Wear OS 上直接播放是两件事。

[Flutify LICENSE](https://github.com/is-hp-is-mad/Flutify/blob/6c96e99346f3fa18ab9206cf6f1ea4c344eaba10/LICENSE) 为 MIT。此次仅参考模块边界，没有复制上游代码或打包二进制。若将来确实引入独立组件，应保留相应声明并分别核查其依赖。源码许可不能替代音乐服务授权。

## 手表与服务的边界

目标设备是 Wear OS 3.5 / Android 11 / API 30、32 位 ARM 的圆屏手表。已有探针实测通过 AAC-LC、Opus、Vorbis 解码和短时后台 WAV 试听。FLAC 的原始 `WrongType` 仅表示输入轨道类型与预期不符；系统未向探针报告 Widevine 支持。以上不能证明或否定其他应用的全部播放能力。官方应用能在独立 Wi-Fi 下工作，足以支持优先尝试直连，不能证明第三方已获相同播放路径。

- [Spotify Android SDK](https://developer.spotify.com/documentation/android) 的 App Remote 控制 Spotify 应用；[Web Playback SDK](https://developer.spotify.com/documentation/web-playback-sdk) 为浏览器环境设计。两者都不满足表端无 WebView、无官方应用依赖的独立播放要求。
- [播放状态 API](https://developer.spotify.com/documentation/web-api/reference/get-information-about-the-users-current-playback) 给出当前状态，不是整首歌的音频输入。`progress_ms` 可能为空；受限设备不应显示可用的播放控制。音量仅在设备明确支持并返回合法数值时可调。
- [现有扫码后端](https://github.com/WeiFurryovo/SpotfurryAuth/blob/b763780c006fcde86a66d567a6ebe438a7c1bc15/src/spotify.ts) 返回短期令牌，过期后需重新扫码。后续可单独验证手机浏览器授权与安全续期；它们不会直接增加本机播放权限。不要将令牌打包进资源、日志或报告。

## 本分支的状态规则

1. `Preview` 只负责演示。仅首页可见且未暂停时推进；切换歌单不向远端发送播放命令。
2. `SpotifyRemote` 使用真实 API 快照。点击现有曲目只打开详情，不重新播放。无进度时显示 `--:--`，不模拟补齐。当前条目不代表完整远端队列。
3. `SpotifyNotice` 处理同步中、无活跃设备、受限设备或网络异常。`SpotifyDisconnected` 代表本地登录已清除或失效，不轮询。提示不能当歌曲收藏、切换或播放。
4. 切换来源、重新进入遥控或退出账号会使旧会话的响应失效。同会话内按读取序号忽略晚到的旧快照。仅可见的首页、当前播放页与队列页定期刷新遥控状态。配对页独立轮询，刷新二维码后丢弃旧结果。

## 复查与验收

标准 Android 开发环境（JDK 17、Android SDK 36）执行：

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

本次本地验证：独立 JVM 运行 23 个 JUnit 用例（播放状态、来源隔离和 JSON 解析）；针对 API 36，使用测试配置值链接应用资源，启用 Compose 和序列化编译插件检查 29 个主源码文件，D8 转换应用类。没有运行完整 Gradle 依赖合并、签名或安装流程。测试不调用真实账号。本分支需在实机按下列顺序复核：

- [ ] 无 WebView 的表上打开音乐库 → Spotify 遥控，二维码完整可扫；手机授权后回到遥控界面。退出登录后旧结果不得恢复。
- [ ] 刷新二维码后旧会话不能生效；配对时回表盘再进入，确认到期与重试提示合适。
- [ ] 暂停远端音乐后点击队列条目，不得改成演示播放；切回演示后等两个轮询周期，远端状态不得覆盖演示。
- [ ] 无设备、设备受限、进度未知、音量不可控以及短暂断网时，不能误报本机播放或显示无效音量操作。

**下一阶段的验收标准**：先以自有音频测试 Kotlin / [Media3 后台服务](https://developer.android.com/media/media3/session/background-playback)，验证本应用会话的实际进度、蓝牙耳机出声、暂停、换曲、后台及音频焦点。这个实验不算 Spotify 全曲验证。只有在获得适用于本项目的原生播放入口后，再单独验证无官方 App、无手表 WebView、断开手机连接且无自建音频代理时，一首未缓存歌曲由 Spotfurry 自身完整输出。没有这项证据前，不将任何遥控功能标为独立播放。
