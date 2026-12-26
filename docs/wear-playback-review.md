# Spotfurry：Wear OS 播放迁移评估

> 本文记录早期迁移。0.4.0 的实际点歌链路、公开接口核对结果、授权缺口和待确认问题见 [Spotify 原生全曲播放接入决策](spotify-native-playback.md)。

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
- [旧版扫码后端](https://github.com/WeiFurryovo/SpotfurryAuth/blob/b763780c006fcde86a66d567a6ebe438a7c1bc15/src/spotify.ts) 只返回短期令牌。[手表协议版本](https://github.com/WeiFurryovo/SpotfurryAuth/tree/12f3cd0ed8c1895be28734d19caf91645ec57310) 支持 PKCE：手表保留 verifier，配对服务只交付一次授权码。由手表向 Spotify 换取和按需刷新令牌，Keystore 保护本地存储。配对服务升级不改变已有令牌；不要将配对链接、授权码或令牌打包进资源、日志或报告。

## 本分支的状态规则

1. `Preview` 只负责演示。首页、当前播放页或队列页可见且未暂停时按整秒推进。单曲循环只影响自然播放结束，不锁死手动切歌。界面重建时恢复演示歌单、曲目、位置、随机顺序与暂停状态，不向远端发送播放命令。
2. `SpotifyRemote` 使用真实 API 快照。点击现有曲目只打开详情，不重新播放。时间标签取自毫秒位置，无进度时显示 `--:--`。当前条目不代表完整远端队列。界面重建后重新读取远端，不把令牌和远端曲目写入界面恢复数据。
3. `SpotifyNotice` 处理同步中、无活跃设备、受限设备或网络异常。`SpotifySuspended` 在登录失效、读取播放状态被拒绝或限流时停止轮询。单条控制命令被拒绝不等于读取权限失效；保留原快照，提示原因，不重放该操作。限流不会清除登录，重新进入遥控仍遵守当前进程的冷却时间。提示不能当歌曲收藏、切换或播放。
4. 遥控命令串行发送，连续等待发送的音量操作会合并为最终值，切歌不合并。队列上限为 8 条待发送操作；失败后不自动重放。切换来源、重新进入遥控或退出账号会使旧响应失效。操作期间暂停周期读取，忽略较早返回的旧快照。
5. 两个配对页均将创建会话与轮询分开；同一界面内短暂切后台不重复发起创建请求。刷新、到期、退出后旧结果不应覆盖当前状态。二维码和密钥不存入界面恢复数据。
6. 真实音乐库按页读歌单、已喜欢的歌曲及可访问的歌单曲目。点播只发送一次遥控请求；请求期间互斥，失败保留详情供手动重试，离开详情后不再用旧结果导航。本地喜欢仅用于演示。

## 复查与验收

标准 Android 开发环境（JDK 17、Android SDK 36）执行：

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

第一轮稳定性检查：54 项 JVM 测试通过，覆盖播放状态、来源隔离、会话校验、限流、导航和连续点按。针对 API 36 链接应用资源，启用 Compose 和序列化插件编译 31 个 Kotlin 主源码文件，并用 D8 转换应用类。测试包复用了第 55 次 CI 构建的资源、原生库和第三方依赖，在本地重编应用代码并以同一测试证书签名。未重新运行完整 Gradle 构建，未使用真实账号做自动化测试。

P0 回归：86 项 JVM 测试通过，覆盖令牌续期与轮换、兼容配对、音乐库解析、403 处理、并发点播及失效响应等。离线测试不能替代真实授权、Keystore 或真机出声验证。以下仍需真机验证：

- [ ] 在首页分别点标题和音乐库，确认目的页正确；重复“当前播放 → 队列 → 选歌”，再右滑，确认没有多余页面。
- [ ] 在支持音量控制的设备上，先将音量调低，再快速连点两次减音量；观察最终数值。连续切换随机和重复，核对播放端的实际状态。
- [ ] 选一张演示歌单，暂停后切回表盘再进入，检查队列、进度和来源；手动切歌不应受单曲循环阻止。

- [ ] 无 WebView 的表上打开音乐库 → Spotify 遥控与账号，二维码完整可扫；手机授权后回到遥控界面。退出登录后旧结果不得恢复。
- [ ] 升级配对服务前保留有效登录。确认 `/api/health` 的 `spotifyWatchPkce`、`spotifyWatchPkceConfigured`、`spotifyWatchScopesConfigured` 都为 `true`，另行核对 Spotify 的 HTTPS 回调白名单。旧版服务只允许主动选择短期登录。
- [ ] 重新授权后检查账号页显示可续期，浏览歌单、已喜欢的歌曲、上一页和下一页。重启应用并在访问令牌过期后再打开音乐库，检查无需扫码即可读取。不要为测试修改系统时钟。
- [ ] 点播失败后能在详情页重试；连续点按只发起一次请求，离开详情再进同一首歌不应被旧响应带回播放页。单个受限命令不会中断后续遥控。
- [ ] 刷新二维码后旧会话不能生效；配对时回表盘再进入，确认到期与重试提示合适。
- [ ] 暂停远端音乐后点击队列条目，不得改成演示播放；切回演示后等两个轮询周期，远端状态不得覆盖演示。
- [ ] 无设备、设备受限、进度未知、音量不可控以及短暂断网时，不能误报本机播放或显示无效音量操作。

**下一阶段的验收标准**：先以自有音频测试 Kotlin / [Media3 后台服务](https://developer.android.com/media/media3/session/background-playback)，验证本应用会话的实际进度、蓝牙耳机出声、暂停、换曲、后台及音频焦点。这个实验不算 Spotify 全曲验证。只有在获得适用于本项目的原生播放入口后，再单独验证无官方 App、无手表 WebView、断开手机连接且无自建音频代理时，一首未缓存歌曲由 Spotfurry 自身完整输出。没有这项证据前，不将任何遥控功能标为独立播放。
