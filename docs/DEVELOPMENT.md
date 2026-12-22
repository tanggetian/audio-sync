# 开发与构建指南（内部）

> 用户使用说明见根目录 `README.md`；协议与算法见 `docs/ARCHITECTURE.md`；发布流程见 `docs/RELEASE.md`；详细历史见 `docs/INTERNAL_CHANGELOG.md`。

## 环境

- JDK 17：`D:/tools/jdk/jdk-17.0.21+9`（设置 `JAVA_HOME`）
- Android SDK：`D:/tools/androidsdk`（设置 `ANDROID_HOME`、`ANDROID_SDK_ROOT`，需 platform 34 与 build-tools 34.0.0）
- Gradle 8.9 wrapper、Kotlin 1.9.24、Jetpack Compose（BOM 2024.06.00）、AGP 8.5.2
- 工程路径含中文，使用说明见下方「单元测试」

## 工程结构

- `app/`：应用模块（`src/main/java/com/audiostream/minisync/`、`src/main/res/`、`src/test/`）
  - `core/`：协议、会话状态机、同步引擎
  - `sync/`：时钟同步、抖动缓冲、自适应延迟、播放调度/重采样、统计
  - `codec/`：Opus/ADPCM 编解码与编码泵
  - `playback/`：接收播放管线与 AudioTrack 封装
  - `capture/`、`source/`：系统内录与源端管线
  - `takeover/`：本机发声与音量接管
  - `transport/`：UDP、发现、扇出
  - `service/`、`ui/`、`util/`：前台服务、Compose 界面、权限
- `scripts/run-tests.ps1`：JVM 单测运行脚本（见下）
- `docs/`：内部技术/流程文档
- `dist/`：交付 APK（不入库）
- `keystore/`：release 密钥与密码（不入库，必须离线备份）
- `.archive/`：旧版归档（不入库）

## 构建

```powershell
$env:JAVA_HOME='D:/tools/jdk/jdk-17.0.21+9'
$env:ANDROID_HOME='D:/tools/androidsdk'
$env:ANDROID_SDK_ROOT='D:/tools/androidsdk'
Set-Location 'D:/ai工作区/音频同步'

# 调试包 + 编译单测
.\gradlew.bat --no-daemon :app:assembleDebug :app:compileDebugUnitTestKotlin

# 正式包（R8 压缩 + release 签名，需要 keystore/release-signing.properties）
.\gradlew.bat --no-daemon :app:assembleRelease

# Lint
.\gradlew.bat --no-daemon :app:lintDebug
```

- 调试包输出：`app/build/outputs/apk/debug/app-debug.apk`
- 正式包输出：`app/build/outputs/apk/release/app-release.apk`（交付副本命名 `dist/音频同步-vX.Y.Z.apk`）
- release 已启用 R8（`isMinifyEnabled = true`）与资源收缩（`isShrinkResources = true`）；当前无反射/序列化依赖，`app/proguard-rules.pro` 无需额外 keep 规则；新增反射/序列化框架时必须补充 keep 规则。

## 单元测试

```powershell
# 不带参数运行全部 15 个测试类（124 项）
powershell -NoProfile -ExecutionPolicy Bypass -File '.\scripts\run-tests.ps1'

# 或指定类名
powershell -NoProfile -ExecutionPolicy Bypass -File '.\scripts\run-tests.ps1' -NamesCsv 'ProtocolTest,ClockSyncTest,PcmCodecTest'
```

说明：工程路径含中文，直接 `gradlew testDebugUnitTest` 会出现 test worker `ClassNotFoundException`，因此单测先 `compileDebugUnitTestKotlin`，再用 `scripts/run-tests.ps1` 通过 JUnitCore 直跑已编译类。

## 签名

- `keystore/release.jks`（alias `audio-sync`，RSA 2048，30 年）与 `keystore/release-signing.properties`（`storeFile`/`storePassword`/`keyAlias`/`keyPassword`）均在 `.gitignore` 中，**严禁入库**，请离线备份；丢失后无法发布同签名升级包。
- 缺少属性文件时 release 构建不会签名，不可对外分发。
- release 签名与早期 debug 包不同：已装 debug 版旧包需先 `adb uninstall com.audiostream.minisync` 再装正式包；release 版本之间可直接覆盖升级（需 `versionCode` 递增）。

## 版本管理

- 本地 Git（`main` 分支），当前无远程仓库；如需远程：`git remote add origin <url>` 后 `git push -u origin main --tags`。
- `versionCode` 必须单调递增（否则无法覆盖安装）；`versionName` 三段式。
- 每次发布：
  1. 更新 `app/build.gradle.kts` 版本号；
  2. 更新用户向 `CHANGELOG.md`（简短说明修复/新增即可）与 `README.md` 必要信息；
  3. 在 `docs/INTERNAL_CHANGELOG.md` 追加内部详细记录（验证命令、测试数、Lint、复核结论、APK 哈希、未验证项）；
  4. 按 `docs/RELEASE.md` 构建、校验、归档 APK，提交并打标签。

```powershell
git status
git add -A; git commit -m "release: vX.Y.Z"
git tag -a vX.Y.Z -m "音频同步 vX.Y.Z"
git log --oneline --decorate -5
```

## 文档规范

- `README.md`：只放用户关心的内容（功能、安装、使用、网络要求、权限、常见问题、已知限制、工作原理简述）。
- `CHANGELOG.md`：面向用户的更新日志，每个版本保持简短（1.0.0 视为初始版本）。
- `docs/ARCHITECTURE.md`：协议、算法、状态机、指标、验收清单等开发参考。
- `docs/RELEASE.md`：发布步骤与检查项。
- `docs/INTERNAL_CHANGELOG.md`：内部详细升级/复核/验证记录，自行审阅与追溯用。
- README 截图位于 `docs/images/`，界面改动后需重新截取替换；GitHub 推送、Release 附件上传与仓库信息设置见 `docs/RELEASE.md`。
- 本项目采用 GPL-3.0 许可证（见根目录 `LICENSE`），分发与修改需遵守 GPLv3 条款；公开仓库前确认是否保留内部文档 `docs/INTERNAL_CHANGELOG.md`。
