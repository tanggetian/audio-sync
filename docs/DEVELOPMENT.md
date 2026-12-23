# 开发与构建指南

> 用户使用说明见根目录 `README.md`；协议与 Android 5.1 适配见 `docs/ARCHITECTURE.md`；发布流程见 `docs/RELEASE.md`。

## 环境要求

- **JDK 17**（配置 `JAVA_HOME`）
- **Android SDK**（配置 `ANDROID_HOME` / `ANDROID_SDK_ROOT`）：Platform 34、Build-Tools 34.0.0（35.0.0 亦可）
- **Gradle 8.9 wrapper**（仓库自带，无需单独安装）
- Kotlin 1.9.24、AGP 8.5.2；不依赖 AndroidX / Compose，运行时仅依赖 Kotlin 标准库与 Android 框架 API
- 构建测试的模拟器镜像（可选）：`system-images;android-22;default;x86_64`（Android 5.1，用于兼容性验证）

## 工程结构

- `app/`：应用模块
  - `src/main/java/com/audiostream/syncl/`
    - `core/`：协议 v2、发现编解码、接收端会话状态机（含组播控制）、传输枚举、时钟/日志/序号缺口工具
    - `sync/`：时钟同步、抖动缓冲、播放时间轴与漂移调度、重采样、统计与建议延迟
    - `codec/`：Opus CSD 构造、MediaCodec Opus 解码、IMA ADPCM 解码
    - `playback/`：AudioPlayer（AudioTrack 与输出延迟测量）、ReceiverPlayback（解码/调度/隐蔽/看门狗）、PcmConceal、OutputLatencyPolicy
    - `transport/`：UDP 端口（接收端精简版）、发现端口与发现管理
    - `receiver/`：ReceiverEngine（Android 侧编排）、ReceiverStatus、ReceiverRuntime
    - `service/`：ReceiverService 前台服务
    - `compat/`：Api26 / Api29 / Api33 高版本 API 隔离对象
    - 根包：`MainActivity`（原生 View 界面）、`SynclApp`
  - `src/main/res/`：布局、颜色、字符串、主题、图标（`mipmap-*/ic_launcher.png`、`drawable-*/ic_stat_sync.png`）、备份规则
  - `src/test/java/com/audiostream/syncl/`：13 个纯 JVM 测试类（113 项）
- `docs/`：架构协议说明、开发构建、发布流程
- `.gitignore` 已忽略 `build/`、`dist/`、`keystore/`、`.internal/`、`.gradle/` 等本地目录与产物

## 构建

```bash
# Linux / macOS
./gradlew --no-daemon :app:assembleDebug :app:compileDebugUnitTestKotlin
./gradlew --no-daemon :app:assembleRelease
./gradlew --no-daemon :app:lintDebug
```

```powershell
# Windows PowerShell
.\gradlew.bat --no-daemon :app:assembleDebug :app:compileDebugUnitTestKotlin
.\gradlew.bat --no-daemon :app:assembleRelease
.\gradlew.bat --no-daemon :app:lintDebug
```

- 调试包输出：`app/build/outputs/apk/debug/app-debug.apk`
- 正式包输出：`app/build/outputs/apk/release/app-release.apk`（复制到已忽略的 `dist/` 目录归档，例如 `dist/audio-sync-L-v0.1.1.apk`）
- release 启用 R8 代码裁剪/混淆与资源收缩（`isMinifyEnabled = true`、`isShrinkResources = true`）；当前无反射/序列化依赖，`app/proguard-rules.pro` 无需额外 keep 规则。
- `gradle.properties` 设置 `android.overridePathCheck=true`，允许工程路径包含中文目录；源码与 Gradle 均使用 UTF-8。

## 单元测试

```bash
./gradlew --no-daemon :app:testDebugUnitTest
```

共 13 个测试类、113 项纯 JVM 单元测试，覆盖：

- `ProtocolTest`、`DiscoveryTest`：协议 v2 所有包编解码边界、BEACON/发现列表与地址解析；
- `ClockSyncTest`、`JitterBufferTest`、`PlaybackTimelineTest`、`PlaybackSchedulerTest`、`ResamplerTest`、`ReceiverStatsTest`：时钟同步、抖动缓冲、播放时间轴、漂移校正、重采样与建议延迟；
- `PcmCodecTest`（仅 ADPCM 解码，测试内带参考编码器）、`PcmConcealTest`、`OpusHeadersTest`、`OutputLatencyPolicyTest`：ADPCM 解码、丢包隐蔽、Opus 旧版/统一 CSD 头、输出延迟上限与旧系统回退估算；
- `ReceiverSessionTest`：握手/时钟超时重连、延迟钳位、STATS v2、组播探测与传输切换、帧时长；
- `ReceiverUdpLoopbackTest`：真实本机 UDP 回环（假源端完成握手 → PING/PONG → 音频入缓冲 → 取出）与接口评分。

> **非 ASCII 路径提示**：若工程位于中文目录导致 Gradle 测试 worker 报 `ClassNotFoundException`（`initializationError`），这是 Gradle/Kotlin 测试运行器在非 ASCII 路径下的已知现象。可先把工程放到纯 ASCII 路径运行测试，或执行 `:app:compileDebugUnitTestKotlin` 后用 `java -cp ... org.junit.runner.JUnitCore` 直接运行已编译的 `com.audiostream.syncl.*Test` 类（classpath 需包含 `app/build/tmp/kotlin-classes/debugUnitTest`、`debug`、Android `android.jar`、JUnit 4.13.2、hamcrest-core 1.3、kotlin-stdlib 1.9.24、annotations 13.0）。

## 签名

- release 签名配置从本地文件 `keystore/release-signing.properties` 读取（`storeFile`、`storePassword`、`keyAlias`、`keyPassword`；`storeFile` 使用相对仓库根目录的路径，例如 `keystore/release.jks`，alias 建议 `audio-sync-l`）。
- `keystore/`、`*.jks` 与签名属性文件均在 `.gitignore` 中，**严禁提交到版本库**，请离线备份；丢失后无法再发布同签名升级包。
- 缺少签名属性文件时 release 产物不会签名，不可对外分发。
- debug 签名与 release 签名不同：已装 debug 版的手机需先卸载 `com.audiostream.syncl` 再装正式包；release 版本之间可直接覆盖升级（需递增 `versionCode`）。

## 版本管理

- 使用 Git 管理（主分支 `main`），与「音频同步」项目保持一致：
  - `app/build.gradle.kts` 维护 `versionCode`（单调递增）与 `versionName`（三段式）；当前 `0.1.1`（`versionCode = 2`，协议 v2）。
  - 发布标签采用 `vX.Y.Z`（annotated tag）；`CHANGELOG.md` 保持简短、面向用户；`README.md` 面向用户、侧重使用；详细协议/算法/验证记录放 `docs/` 或本地忽略目录（`.internal/`），不入库。
- 每次发布：更新版本号 → 更新 `CHANGELOG.md` / `README.md` → 构建、测试、Lint 与签名校验 → 归档 APK 到 `dist/` → 提交并打标签；协议或握手有变化时同步更新 `docs/ARCHITECTURE.md`。

## 文档规范

- `README.md`：功能特性、下载安装、使用说明、网络/权限、界面指标、常见问题、已知限制与工作原理简述。
- `CHANGELOG.md`：面向用户的简短更新日志。
- `docs/ARCHITECTURE.md`：协议字段、接收端状态机、Android 5.1 适配、测试与真机验收清单。
- `docs/RELEASE.md`：发布步骤与检查项。
- 许可证：GPL-3.0-only（见根目录 `LICENSE`）。
