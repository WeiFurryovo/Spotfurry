# Spotfurry：Spotify 原生全曲播放接入决策

核对日期：2026-12-26。基线：Spotfurry 0.4.0 `0d4456f`；旧实验 #74 `ccc5b62`；配对后端 SpotfurryAuth `6f33c85`。

## 决策

在已公开的 Spotify 接口及当前工程依赖里，没有找到同时满足以下条件的接入方式：个人项目、Wear OS 独立 APK、由用户在表上选曲、无表端 Spotify 官方应用或浏览器运行时、无需另一台音频主机、手表独立 Wi-Fi 全曲出声。手机可参与首次授权。此结论不排除仅向合作伙伴开放的方案。

暂不改播放器，不扩大 OAuth 权限，不让用户重做预配或重新登录。恢复条件是取得适用于本项目的官方播放器接口，或明确许可本应用消费媒体的接口；两者不必同时具备。前者若自行管理音频，就不应强行将其转换成 HLS 地址。

## 试验分支 `review/spotify-track-routing`

歌曲详情的本机判断已从 Widevine 工具移到 `playback/SpotifyTrackRouter.kt`，与遥控共用绑定曲目和账号代次的选择。遥控仍复核目标设备；账号变化会清理之前的选择。`AuthorizedSpotifyPlayer` 只定义经授权的本机播放器可以接受的操作，主程序没有绑定播放器实现。测试替身只验证分发，不会在应用中运行。没有真实授权播放器时不显示本机播放按钮，不降级为遥控、URL 输入或测试流。系统 DRM 测试与曲目授权保持独立。下表是改动前的基线。

## 0.4.0 基线点歌实际调用了什么

以下源码位置相对于 `app/src/main/java/com/weifurry/spotfurry/`。

| 位置 | 核对结果 |
|---|---|
| `data/spotify/SpotifyLibraryClient.kt`：`SpotifyLibrarySong` | 可用曲目包含目录 ID、展示信息、网页链接和遥控用 URI。它们不是供 Media3 读取的媒体流。 |
| `presentation/routes/SpotifyLibraryRoute.kt` → `presentation/SpotfurryApp.kt`：`playFromLibrary` | 确认并复核活跃目标，下发遥控指令。成功后进入 `openSpotifyRemote()` 等待设备状态。 |
| `data/spotify/SpotifyPlaybackClient.kt`：`playTrack` | 向指定设备发送 `PUT /me/player/play`。成功返回 `Unit`，没有本机音频数据。去掉目标参数只会改变受控设备的选择规则。 |
| `widevine/WidevinePlayback.kt`：`spotifyWidevineAccess` | `NO_PROVIDER` 是本版本对缺少音源的本地判断，不是 Spotify 对账号的拒绝、不是服务器报错，也不是手表 DRM 测试结果。仅修改枚举不会产生播放器。 |
| `stream/OnlineInput.kt` 和 `audio/LocalAudioService.kt` | 本机会话接收独立的媒体来源，不把 Spotify 曲目 URI、目录页或封面当成音频。 |

### 离线复核结果

在独立 JVM 里使用 0.4.0 编译产物和合成数据，调用实际的音乐库客户端、会话、设备解析、遥控队列、点播客户端和来源选择逻辑。以测试代码组合调用这些组件，未运行 Compose 或 Android 播放服务。HTTP 响应全部来自进程内模拟，共 6 次，真实账号请求为 0。

1. 合成登录授予配对后端的全部五个默认权限，曲目标记为可用。结果：有遥控 URI，系统没有本机 Spotify 播放来源。
2. 设备列表为空。结果：`NO_DEVICE`，没有播放指令，也没有本机播放会话。
3. 指定名为 Watch 的模拟活跃设备，复核目标后收到模拟 204。结果：一次定向点播，进入遥控同步，本机会话为空。
4. 模拟设备随后报告正在播放、进度为 135 秒。结果：`HomeSource.REMOTE`，不是 `WATCH`。这是来源判定验证，不是真机音频验证。

## 对照 Flutify 与旧实验

- [Flutify v0.19.447 启动代码](https://github.com/is-hp-is-mad/Flutify/blob/v0.19.447/lib/bootstrap/app_bootstrap.dart) 将来源、授权和 Android 渲染器分别装配。[原生播放器](https://github.com/is-hp-is-mad/Flutify/blob/v0.19.447/android/app/src/main/kotlin/com/flutify/music/flutify_app/NativeDrmPlugin.kt) 使用 Media3 与系统 DRM。只移植渲染器不能替代上游授权。对 `v0.19.521-selftest` 另核对了原生引擎与网页登录组件是否存在，未运行上游应用。
- #74 已用 HLS、系统 DRM、网络播放唤醒及音频输出保护。0.4.0 已接回通用 HLS，并保留统一媒体会话与手动预配，无需恢复第二个服务。旧版 `SpotifyWidevineState.onTrackResolved` 在暂停后仍可重新进入缓冲，旧服务随后会重新设置播放意图，故不整包回退。不要恢复旧局域网凭据导入。
- 先前截图证明测试设备可完成 Widevine 预配并打开系统会话。它没有证明某首歌的播放权，也不能据此推断所有目标设备 ABI 相同。

## 公开路径核对

- 比对 [Personal OpenAPI](https://developer.spotify.com/reference/web-api/open-api-schema-personal.yaml) 与 [Business OpenAPI](https://developer.spotify.com/reference/web-api/open-api-schema-business.yaml)：两份规格中 `/me/player` 及子路径的方法与路径组合均为 15 个，集合相同。[点播](https://developer.spotify.com/personal/documentation/web-api/reference/start-a-users-playback) 的成功响应均为 204，没有响应体。未发现对外提供全曲媒体或内容许可证的 Web API。提升 Web API 等级不等于取得硬件 SDK。
- [Android SDK](https://developer.spotify.com/personal/documentation/android) 的 App Remote 由 Spotify 应用执行播放；[Web Playback SDK](https://developer.spotify.com/personal/documentation/web-playback-sdk) 在浏览器中创建播放设备。[streaming 权限](https://developer.spotify.com/personal/documentation/web-api/concepts/scopes#streaming) 不是面向任意 Kotlin 播放器的许可。
- [Soloist 的分发与平台清单](https://developer.spotify.com/personal/documentation/soloist/reference/downloads-and-updates) 中 ARM 构建面向 Linux，未列 Android/Wear OS；不能把它当作可随 APK 分发的 Android 库。服务器代播不符合目标。
- [商业硬件 eSDK](https://developer.spotify.com/business/documentation/commercial-hardware) 的 [Media Delivery API](https://developer.spotify.com/business/documentation/commercial-hardware/implementation/guides/media-delivery) 具备媒体交付能力，但面向获批合作伙伴，当前只接受组织申请。尚无本项目获准、可用于第三方手表 APK 或可直接表端选曲的证据。不能假设申请必然可行。

## 可直接询问 Spotify 的问题（草稿，未发送）

[Spotify for Developers 社区](https://community.spotify.com/forum/en/categories/spotify-for-developers)

**Is there a supported standalone full-track playback option for an independent Wear OS app?**

I am an individual developer building a non-commercial Kotlin app for Wear OS 3.5 (Android API 30). A Premium listener can sign in using PKCE and browse their library. Is there a supported SDK or partner program that would let the listener select a track on the watch and play the full track over Wi-Fi, without the Spotify app on the watch, a browser runtime, or an external audio relay? Phone-assisted initial authorization is acceptable. A Spotify-managed native player would be fine; I do not need raw media URLs or keys. If this is restricted to approved hardware partners, can a software-only app on an existing watch qualify? Which Android versions and ARM ABIs are supported?

## 接入后的唯一通过条件

拿到适用的授权与 SDK 后再做单曲验证。手机断开，手表只用 Wi-Fi，不依赖官方表端应用、网页或云端音频中转。从 Spotfurry 选择一首从未缓存的 Spotify 歌曲，确认本应用在手表上的授权播放会话、实际听感、进度及自然结束一致。不能用遥控状态、演示计时、其他曲库音频或测试流替代。
