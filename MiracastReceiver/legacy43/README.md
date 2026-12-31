# legacy43 —— Android 4.3（API 18）投屏接收端

上游 `app` 模块（Kotlin + AndroidX + media3，minSdk 21）无法在 Android 4.3 上运行。`legacy43` 是同一工程内的**纯 Java、零第三方运行时依赖**的应用模块，把上游与平台无关的协议实现移植到 API 18：

| 功能 | 来源（上游 `app/src/main/java/top/jast/miracastreceiver/`） | 本模块 |
| --- | --- | --- |
| DLNA / UPnP AV 渲染器（SSDP、设备描述、SOAP、GENA 事件） | `dlna/*` | `src/main/java/.../legacy43/dlna/*`（播放改为系统 `MediaPlayer`） |
| Miracast：Wi-Fi Direct 建组 | `miracast/WifiDirectManager.kt` | `wfd/P2pGroupManager.java` |
| Miracast：WFD IE 注入（root） | `miracast/WfdSystemMain.kt`、`WfdRootHelper.kt` | `wfd/WfdSystemMain.java`、`wfd/WfdAdvertiser.java`（`su -c app_process …`，不需要 NDK） |
| Miracast：RTSP M1–M7 / M13 | `miracast/WfdSessionHandler.kt` | `wfd/WfdSessionHandler.java` |
| Miracast：RTP / 重排 / TS 解复用 | `miracast/RtpReceiver.kt`、`RtpReorderBuffer.kt`、`TsDemuxer.kt` | `wfd/RtpReceiver.java`、`RtpReorderBuffer.java`、`TsDemuxer.java` |
| Miracast：H.264 → MediaCodec → Surface | `miracast/MiracastVideoRenderer.kt`、`airplay/VideoDecoder.kt` | `wfd/VideoRenderer.java`、`VideoDecoder.java`（API 16–20 缓冲区数组接口）、`SpsParser.java` |
| Miracast：AAC / LPCM → AudioTrack | `miracast/MiracastAudioPlayer.kt` | `wfd/AudioPlayer.java`（旧式 `AudioTrack` 构造函数） |
| 设备自检 / 日志 | 上游依赖 Timber、AndroidX | `util/Diagnostics.java`、`util/Logs.java` |

需求、可行性与风险见仓库根目录 `docs/安卓4.3电视投屏工具-需求分析.md`；实施现状与验证记录见 `docs/安卓4.3电视投屏工具-现状与下一步.md`。

## 构建

环境要求（已验证可用的组合）：

- JDK 17（例如 Microsoft OpenJDK 17 或 Temurin 17）
- Android SDK：`platforms;android-34`、`build-tools;34.0.0`、`platform-tools`
- 不需要 NDK，不需要 Kotlin（模块本身为 Java；工程根配置会解析 Kotlin 插件，供 `app` 模块使用）

```bash
# 在 MiracastReceiver/ 工程根目录
gradlew :legacy43:assembleDebug          # 产物：legacy43/build/outputs/apk/debug/legacy43-debug.apk
gradlew :legacy43:testDebugUnitTest      # 协议层 JVM 单元测试
gradlew :legacy43:lintDebug              # Android Lint（含 NewApi 检查）
gradlew :legacy43:assembleRelease        # 未签名 release 包，需自行签名
```

`gradle.properties` 中 `org.gradle.java.home` 指向 JDK 17 的路径，按本机调整（或在用户级 `~/.gradle/gradle.properties` 覆盖）。

安装到电视（API 18，需开启 ADB 调试）：

```bash
adb install -r legacy43/build/outputs/apk/debug/legacy43-debug.apk
adb logcat -s Receiver DLNA SSDP UPnP WFD Rtp TS VideoRenderer AudioPlayer P2P WfdAd Root Crash
```

## 使用

1. 打开"投屏接收器 4.3"，主界面显示设备名、局域网地址、DLNA / Miracast 状态与自检结果。
2. **DLNA**：手机与电视连同一局域网，在视频 App 中点"投屏"，选择设备名即可。可用主界面"修改名称"改名。
3. **Miracast**：需要电视具备 Wi-Fi Direct 且已 root（自检页会明确显示）。满足时服务会自动建组并广播 WFD IE，之后在 Windows 按 Win+K 或在手机上打开"无线显示"选择本机。设置项"允许 1080p60"默认关闭，老芯片建议保持关闭。
4. "导出日志"会把自检报告和全部日志合并为一个文本文件并通过系统分享发出；"开机自动启动"默认开启。

## 目录

```
legacy43/
├── build.gradle.kts            # minSdk 18 / targetSdk 18 / compileSdk 34，无依赖
├── src/main/AndroidManifest.xml
├── src/main/java/top/jast/miracastreceiver/legacy43/
│   ├── LegacyApp.java          # Application：未捕获异常写文件
│   ├── dlna/                   # DLNA 渲染器
│   ├── wfd/                    # Miracast（Wi-Fi Display）接收
│   ├── service/ReceiverService.java   # 常驻服务：同时运行两条链路
│   ├── ui/                     # 主界面、播放页、Surface 注册表
│   └── util/                   # 日志、设置、自检、root、网络
└── src/test/java/...           # JUnit：TS 解复用、SOAP / SSDP / RTP / SPS / RTSP 解析
```
