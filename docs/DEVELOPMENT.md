# 开发与构建指南

> 用户使用说明见根目录 `README.md`；协议与算法说明见 `docs/ARCHITECTURE.md`；发布流程见 `docs/RELEASE.md`。

## 环境要求

- JDK 17（配置 `JAVA_HOME`）
- Android SDK（配置 `ANDROID_HOME` / `ANDROID_SDK_ROOT`）：Platform 34、Build-Tools 34.0.0（apksigner 也可使用已安装的 35.0.0）
- Gradle 8.9 wrapper（仓库自带，无需单独安装）
- Kotlin 1.9.24、Jetpack Compose（BOM 2024.06.00）、AGP 8.5.2

## 工程结构

- `app/`：应用模块（`src/main/java/com/audiostream/minisync/`、`src/main/res/`、`src/test/`）
  - `core/`：协议 v2、会话状态机（含组播探测/回退）、音质档位与传输策略、同步引擎
  - `sync/`：时钟同步、抖动缓冲（按 5ms/20ms 帧时长配置容量）、自适应延迟、播放调度/重采样、统计
  - `codec/`：Opus/ADPCM 编解码、PCM 无损直通（RawPcmCodec）与编码泵
  - `playback/`：接收播放管线、AudioTrack 封装与 PCM 丢包隐蔽
  - `capture/`、`source/`：系统内录与源端管线（无损档 5ms 拆分子帧）
  - `takeover/`：本机发声与音量接管
  - `transport/`：UDP（单播/组播）、发现、扇出
  - `service/`、`ui/`、`util/`：前台服务、Compose 界面、权限
- `docs/`：架构说明、开发构建、发布流程与 README 截图
- `.gitignore` 已忽略 `build/`、`dist/`、`keystore/` 等本地目录与产物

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
- 正式包输出：`app/build/outputs/apk/release/app-release.apk`（可复制到已忽略的 `dist/` 目录用于归档或上传）
- release 启用 R8（`isMinifyEnabled = true`）与资源收缩（`isShrinkResources = true`）；当前无反射/序列化依赖，`app/proguard-rules.pro` 无需额外 keep 规则；新增反射/序列化框架时需补充 keep 规则。

## 单元测试

```bash
./gradlew --no-daemon :app:testDebugUnitTest
```

共 19 个测试类、178 项纯 JVM 单元测试（无需设备或模拟器），覆盖协议 v2、音质档位、组播探测/回退与持续丢包回退（MulticastLoopbackTest、SourceSessionTest）、PCM 5ms 均匀发送与全编码统一丢包隐蔽、抖动缓冲序号排序、两段式慢降等。若工程路径包含非 ASCII 字符（如中文目录）导致个别环境 Gradle test worker 报 `ClassNotFoundException`，可将工程放到纯 ASCII 路径后运行，或先执行 `:app:compileDebugUnitTestKotlin` 再用 JUnitCore 直接运行已编译的测试类。

## 签名

- release 签名配置从本地文件 `keystore/release-signing.properties` 读取（`storeFile`、`storePassword`、`keyAlias`、`keyPassword`；`storeFile` 使用相对仓库根目录的路径，例如 `keystore/release.jks`）。
- `keystore/`、`*.jks` 与签名属性文件均在 `.gitignore` 中，**严禁提交到版本库**，请离线备份；丢失后无法发布同签名升级包。
- 缺少签名属性文件时 release 产物不会签名，不可对外分发。
- 早期 debug 签名与 release 签名不同：已装 debug 版旧包需先 `adb uninstall com.audiostream.minisync` 再装正式包；release 版本之间可直接覆盖升级（需 `versionCode` 递增）。

## 版本管理

- 使用 Git 管理（发布分支 `main`）；`versionCode` 必须单调递增（否则无法覆盖安装）；`versionName` 使用三段式。当前版本 1.1.0（`versionCode = 5`，协议 v2，与 1.0 不兼容）。
- 每次发布：更新 `app/build.gradle.kts` 版本号 → 更新用户向 `CHANGELOG.md`（简短）与 `README.md` 必要信息 → 按 `docs/RELEASE.md` 构建、校验、归档 APK → 提交并打标签。
- 内部复核记录、详细验证日志等不适合公开的内容请保存在仓库外的本地目录或已忽略的 `.internal/` 中，不要提交。

## 文档规范

- `README.md`：面向用户的功能、安装、使用、网络要求、权限、常见问题、已知限制与工作原理简述。
- `CHANGELOG.md`：面向用户的更新日志，每个版本保持简短。
- `docs/ARCHITECTURE.md`：协议、算法、状态机、指标与真机验收清单等开发参考。
- `docs/RELEASE.md`：发布步骤与检查项。
- 本项目采用 GPLNC-1.0 许可（GPL-3.0-only 附加「拒用 Claude 条款」，见根目录 `LICENSE` 与中文译本 `LICENSE.zh-CN`），分发与修改需遵守该许可条款。
