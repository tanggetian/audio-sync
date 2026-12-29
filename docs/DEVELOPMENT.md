# 开发与构建指南

> 用户使用说明见根目录 `README.md`；协议与算法说明见 `docs/ARCHITECTURE.md`；发布流程见 `docs/RELEASE.md`。

## 环境要求

- JDK 17（配置 `JAVA_HOME`）
- Android SDK（配置 `ANDROID_HOME` / `ANDROID_SDK_ROOT`）：Platform 34、Build-Tools 34.0.0（apksigner 也可使用已安装的 35.0.0）
- Gradle 8.9 wrapper（仓库自带，无需单独安装）
- Kotlin 1.9.24、Jetpack Compose（BOM 2024.06.00）、AGP 8.5.2

## 工程结构

- `core/`：共享核心模块（Android library，minSdk 22，无 AndroidX/Compose 依赖）
  - `core/`：协议 v2、发现编解码、接收端会话状态机（含组播控制）、传输策略枚举、单调时钟、日志门面、序号缺口检测
  - `sync/`：时钟同步、抖动缓冲（按 5ms/20ms 帧时长配置容量）、播放时间轴、漂移调度/重采样、统计与建议延迟
  - `transport/`：发现端口与管理、UDP 公共常量
  - `codec/`：Opus 解码与 CSD 构造
  - `playback/`：PCM 丢包隐蔽
  - **协议与同步算法只在这里改一次**，两个 App 共用；对应单元测试在 `core/src/test/`。
- `app/`：主端应用模块（minSdk 29，`src/main/java/com/audiostream/minisync/`、`src/main/res/`、`src/test/`）
  - `core/`：会话状态机（含组播探测/回退）、音质档位、同步引擎
  - `sync/`：时钟同步、抖动缓冲（按 5ms/20ms 帧时长配置容量）、自适应延迟、播放调度/重采样、统计
  - `codec/`：Opus/ADPCM 编解码、PCM 无损直通（RawPcmCodec）与编码泵
  - `playback/`：接收播放管线、AudioTrack 封装与 PCM 丢包隐蔽
  - `capture/`、`source/`：系统内录与源端管线（无损档 5ms 拆分子帧）
  - `takeover/`：本机发声与音量接管
  - `transport/`：UDP（单播/组播）、发现、扇出
  - `service/`、`ui/`、`util/`：前台服务、Compose 界面、权限
- `app-lite/`：轻量接收端模块（minSdk 22，`src/main/java/com/audiostream/syncl/`、`src/main/res/`、`src/test/`）
  - `playback/`：接收播放管线、AudioTrack 封装（API 22 兼容）、输出延迟策略
  - `transport/`：仅接收所需的 UDP 收发与组播加入/离开
  - `codec/`：IMA ADPCM 解码
  - `receiver/`、`service/`、`compat/`：接收编排、前台服务、高版本 API 隔离
  - `README.md`：轻量端面向用户的说明
- **多语言**：`core/AppLanguage.kt` 统一持久化语言选择（跟随系统 / 中文 / English）；主端与轻量端各自提供 `res/values/strings.xml`（中文）与 `res/values-en/strings.xml`（英文），引擎/核心层产出的中文状态与错误文案由显示层 `TextLocalizer` / `Localizer` 映射到当前语言。
- `docs/`：架构说明、开发构建、发布流程与 README 截图
- `.gitignore` 已忽略 `build/`、`dist/`、`keystore/` 等本地目录与产物

## 构建

```bash
# Linux / macOS
./gradlew --no-daemon :app:assembleDebug :app:compileDebugUnitTestKotlin
./gradlew --no-daemon :app:assembleRelease
./gradlew --no-daemon :app-lite:assembleDebug :app-lite:compileDebugUnitTestKotlin
./gradlew --no-daemon :app-lite:assembleRelease
./gradlew --no-daemon :app:lintDebug :app-lite:lintDebug
```

```powershell
# Windows PowerShell
.\gradlew.bat --no-daemon :app:assembleDebug :app:compileDebugUnitTestKotlin
.\gradlew.bat --no-daemon :app:assembleRelease
.\gradlew.bat --no-daemon :app-lite:assembleDebug :app-lite:compileDebugUnitTestKotlin
.\gradlew.bat --no-daemon :app-lite:assembleRelease
.\gradlew.bat --no-daemon :app:lintDebug :app-lite:lintDebug
```

- 主端调试包：`app/build/outputs/apk/debug/app-debug.apk`；主端正式包：`app/build/outputs/apk/release/app-release.apk`（约 1.83 MB）
- 轻量端调试包：`app-lite/build/outputs/apk/debug/app-lite-debug.apk`；轻量端正式包：`app-lite/build/outputs/apk/release/app-lite-release.apk`（约 122 KB）
- 正式包可复制到已忽略的 `dist/` 目录归档或上传（如 `dist/audio-sync-v1.2.0.apk`、`dist/audio-sync-L-v1.2.0.apk`）
- release 启用 R8（`isMinifyEnabled = true`）与资源收缩（`isShrinkResources = true`）；当前无反射/序列化依赖，两个模块的 `proguard-rules.pro` 均无需额外 keep 规则；新增反射/序列化框架时需补充 keep 规则。

## 单元测试

```bash
./gradlew --no-daemon :core:testDebugUnitTest :app:testDebugUnitTest :app-lite:testDebugUnitTest
```

共 25 个测试类、202 项纯 JVM 单元测试（无需设备或模拟器）：

| 模块 | 测试类 | 项数 | 覆盖 |
|---|---|---|---|
| `core` | 12 | 102 | 协议 v2、发现、时钟同步、抖动缓冲、播放时间轴/调度、重采样、统计与建议延迟（含旧机输出延迟下限）、接收会话状态机、Opus CSD 头、丢包隐蔽、语言选择解析 |
| `app` | 10 | 86 | 音质档位、组播探测/回退与持续丢包回退（MulticastLoopbackTest、SourceSessionTest）、PCM 5ms 均匀发送与全编码统一丢包隐蔽、两段式慢降、延迟常量一致性、接管与音量 |
| `app-lite` | 3 | 14 | 输出延迟策略、ADPCM 解码、真实 UDP 回环（假源端握手 → 时钟同步 → 音频入缓冲 → 取出） |

若工程路径包含非 ASCII 字符（如中文目录）导致个别环境 Gradle test worker 报 `ClassNotFoundException`，可将工程放到纯 ASCII 路径后运行，或先用 `:core:compileDebugUnitTestKotlin :app:compileDebugUnitTestKotlin :app-lite:compileDebugUnitTestKotlin` 编译，再用 JUnitCore 直接运行已编译的测试类（本地脚本见 `.internal/run-tests.ps1`，该目录已忽略、不入库）。

## 签名

两个 App 各自使用独立签名（包名不同，互不覆盖）：

| 应用 | 签名属性文件 | keystore | alias |
|---|---|---|---|
| 主端 `:app` | `keystore/release-signing.properties` | `keystore/release.jks` | `audio-sync` |
| 轻量端 `:app-lite` | `keystore/lite-release-signing.properties` | `keystore/lite-release.jks` | `audio-sync-l` |

- 属性文件内容为 `storeFile`、`storePassword`、`keyAlias`、`keyPassword`；`storeFile` 使用相对仓库根目录的路径。
- `keystore/`、`*.jks` 与签名属性文件均在 `.gitignore` 中，**严禁提交到版本库**，请离线备份；丢失后无法发布同签名升级包。
- 缺少签名属性文件时 release 产物不会签名，不可对外分发。
- 早期 debug 签名与 release 签名不同：已装 debug 版旧包需先卸载（`adb uninstall com.audiostream.minisync` 或 `com.audiostream.syncl`）再装正式包；release 版本之间可直接覆盖升级（需 `versionCode` 递增）。

## 版本管理

- 使用 Git 管理（发布分支 `main`）；两个 App 各自维护版本线，`versionCode` 必须单调递增（否则无法覆盖安装）。
  - 主端 `:app`：当前 1.2.0（`versionCode = 6`，协议 v2，与 1.0 不兼容），标签 `vX.Y.Z`；
  - 轻量端 `:app-lite`：当前 1.2.0（`versionCode = 4`），标签 `lite/vX.Y.Z`（并入本仓库前的历史标签为 `lite/v0.1.0`、`lite/v0.1.1`，对应旧独立仓库的提交）。
- 轻量端只依赖 `core/` 的协议实现，与主端保持协议一致；升级轻量端时无需改动主端，反之亦然（除非协议字段变化，此时两端需一起发布）。
- 每次发布：更新对应模块的 `build.gradle.kts` 版本号 → 更新用户向 `CHANGELOG.md`（简短）与 `README.md` 必要信息 → 按 `docs/RELEASE.md` 构建、校验、归档 APK → 提交并打标签。
- 内部复核记录、详细验证日志等不适合公开的内容请保存在仓库外的本地目录或已忽略的 `.internal/` 中，不要提交。

## 文档规范

- `README.md`：面向用户的功能、安装、使用、网络要求、权限、常见问题、已知限制与工作原理简述。
- `CHANGELOG.md`：面向用户的更新日志，每个版本保持简短。
- `docs/ARCHITECTURE.md`：协议、算法、状态机、指标与真机验收清单等开发参考。
- `docs/RELEASE.md`：发布步骤与检查项。
- 本项目采用 GPLNC-1.0 许可（GPL-3.0-only 附加「拒用 Claude 条款」，见根目录 `LICENSE` 与中文译本 `LICENSE.zh-CN`），分发与修改需遵守该许可条款。
