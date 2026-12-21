# 更新日志

本项目采用 [语义化版本](https://semver.org/lang/zh-CN/)。每次发布同步更新本文件、README 的版本信息与 Git 标签。

## [1.0.0] - 2026-12-22（正式版）

首个正式版，由「音频同步 Mini」内部迭代线转正而来。

### 变更

- 身份正式化：应用名由「音频同步 Mini」改为「音频同步」；包名保持 `com.audiostream.minisync`（便于在已安装设备上覆盖升级并保留既有配置）。
- 版本号：versionName `1.0.0` / versionCode `4`（大于已发布的 1.0.2 / 3，可覆盖安装）。
- 工程结构：工程根目录即仓库根（`app/`、`scripts/`、`gradlew` 等）；旧版 v0.24 工程（`com.audiostream.sync`）已废弃并删除，源码与工程文件归档在 `.archive/`（系统回收站亦可还原）。
- 发布签名：新增 release keystore（`keystore/release.jks`，alias `audio-sync`，RSA 2048 / 30 年），正式包 `dist/音频同步-v1.0.0.apk`；keystore 与密码文件均在 `.gitignore` 中。
- 版本管理：建立本地 Git 仓库（`main` 分支）、`.gitignore`、`CHANGELOG.md`、`docs/RELEASE.md`，并打 `v1.0.0` 标签。
- 功能与修复：沿用 Mini 1.0.2 的全部能力与修复（见下方 Mini 1.0.2 条目），本正式版未改动同步协议与播放逻辑。

### 验证

- 构建：`:app:assembleRelease`、`:app:assembleDebug`、`:app:compileDebugUnitTestKotlin` 均成功。
- 单元测试：15 个测试类共 120 项全部通过（`OK (120 tests)`）。
- Android Lint：`:app:lintDebug` → 0 errors / 13 warnings。
- 正式包：`dist/音频同步-v1.0.0.apk`，41,121,256 bytes，SHA256 `D1D3F797CC67233CFDFD3D5EABEBC381C89AA22DC0C8741F0810A4D7B04BD68A`；经 `apksigner verify` 校验通过（v2 签名方案，签名者 CN=Audio Sync）；APK 元数据 versionName 1.0.0 / versionCode 4，minSdk 29 / targetSdk 34，label「音频同步」。
- 真机：用户实机验证通过（同步与本机接管表现正常）。

## [Mini 1.0.2] - 2026-12-21（内部迭代，正式版前身）

全量缺陷修复，按「能修的全修」执行。

- 修复 3 项 High：自适应延迟慢降阈值不可达；快速对齐过期丢弃污染迟到统计导致 D 被抬高；ADPCM 帧无状态头丢帧后永久失真。
- 修复 11 项 Medium：接管验证失败一次性放弃并新增重武装；漂移校正单方向不可达；播放/缓冲丢帧统计不可见与已播放虚高；时钟同步无退化/超时路径；前台服务主线程同步启停 ANR 风险与启动中状态；发现阶段 MulticastLock；Android 13+ 通知权限入口；进程被杀静音恢复与接管中 Activity 重建误恢复；STATS 窗口跨 SET_DELAY 多抬 D；系统采集短读/持续读取错误/采样率校验/停止顺序；未认证 AUDIO 毒化序号高水位与缺口溢出。
- 修复 10 项 Low：stop/prepareTakeover 竞态遗留静音；SourceMonitor 锁内 AudioManager binder；applyDelay 丢帧未传 sinkLatency；接收端启动失败发现不恢复；RECORD_AUDIO 永久拒绝设置入口；源端地址绑定与 HELLO 顶替；发现回调乱序；通知每 500ms 无条件更新；管线 stop/handleBroken 竞态泄漏编码器；接收端退后台发现线程不停。
- 修复 lint 5 errors（dispatchKeyEvent RestrictedApi 等）；lint 归零到 0 errors / 13 warnings。
- 按用户要求跳过：L4（ROM 音量键映射边界，留待真机确认）、L12（未使用依赖清理 / minify / dex 压缩，「先不着急压缩」）。
- 三轮只读独立复核（核心逻辑、Android 集成层、最后补修批）均 PASS，无阻断或中高严重度问题。

## [Mini 1.0.1] - 2026-12-20（内部迭代）

修复接收端完全无声：Opus 解码器误用输入时间戳 FIFO，空输出不弹栈导致时间戳错位约 140ms，所有帧被判迟到丢弃。改为直接使用 `bufferInfo.presentationTimeUs`，并忽略 0 字节预跳输出。

## [Mini 1.0.0] - 2026-12-18（内部迭代）

首个可运行版本：1 源 + 多接收端局域网同步、Opus 编码与 ADPCM 兜底、会话级自适应延迟 D、本机发声与音量接管、前台服务与自动发现。双模拟器全链路验证通过。

## 已废弃

- **旧版 v0.24（包名 `com.audiostream.sync`）**：与本项目协议独立、架构不同，已于 2026-12-22 删除；源码归档见 `.archive/旧版v0.24-app-src.zip` 与 `.archive/旧版v0.24-工程文件.zip`。
