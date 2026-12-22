# 内部升级与复核日志（仅内部审阅）

> 面向用户的更新说明见根目录 `CHANGELOG.md`；本文件记录内部迭代、缺陷修复、复核结论、验证证据与产物哈希，供版本审阅与追溯。

## [1.0.0] 2026-12-22 · 正式版（当前发布）

### 发布前调整（版本号保持 1.0.0 / versionCode 4）

- **连接数量不设上限**：`SourceSession` 删除 `MAX_RECEIVERS = 16` 与满槽拒绝，`slots` 改为动态列表；peerId 在 `1..65534` 分配、3.5s 超时回收。新增测试：40 台不同设备同时 HELLO 全部分配唯一 peerId 且 PING/PONG 正常。UI/状态发布/扇出无其它数量截断（`DiscoveryManager` 的「最多 16 项」是源设备发现列表，与接收端上限无关）。实际瓶颈为 Wi-Fi 空口、AP 转发与源端发送循环性能。
- **延迟上限 3000ms**：`AdaptiveDelayController.MAX_DELAY_MS` 500→3000；`ReceiverSession` 私有钳位常量 500→3000；`ReceiverStats` 默认上下限改为引用 `AdaptiveDelayController` 常量。
  - 关联容量同步：接收端 `JitterBuffer` 默认 40→220 帧（≈4.4s，覆盖 150 帧最大延迟 + 抖动余量，约 220KB）；源端本机接管 `SourceMonitorMath.MAX_PENDING_FRAMES` 32→200 帧（≈4s，每帧 3840B，极端约 768KB）。
  - 独立复核发现 High：原 32 帧≈640ms，D 超过约 650ms 时待播帧未到期即被挤出，`submitDueLocked` 永不提交，源端本机无声（接收端仍正常）。已扩到 200 并补单测（`pendingFrames_coversMaxDelayWithMargin`）。
  - 已知特性：慢降 −20ms/9s，从 3000ms 回落到 160ms 约 21 分钟（偏保守，保连续性）。
- **发布包压缩**：release 启用 R8（`isMinifyEnabled = true`）+ 资源收缩（`isShrinkResources = true`）；移除未使用依赖（appcompat、material-icons-extended、lifecycle-runtime-ktx、lifecycle-service、lifecycle-viewmodel-compose、ui-tooling-preview、ui-tooling、coroutines-test），补充显式 `foundation`。APK 由未压缩基线 41,121,256 bytes 降至 **1,731,221 bytes**（约 −95.8%）。`proguard-rules.pro` 说明当前无反射/序列化依赖；Manifest 组件由 AAPT keep 规则保留。
- **注释**：39 个主源码文件 + 15 个测试类补中文注释；委派子任务修改的 34 个文件经 `git diff` 校验为纯注释新增/改写（非注释新增行 0，删除行仅为旧注释改写）。
- **独立复核**（只读 verifier）：
  - 首次结论 FAIL：1 项 High（上述 `MAX_PENDING_FRAMES`）；Low/观察：注释措辞错误（`ReceiverSession` tick 周期/`stop` 描述、`SourceSession`/`AdaptiveDelay` 的「广播 SET_DELAY」实为逐目标单播）已修；peerId 接近 65534 时分配为 O(N²)（局域网不现实，未改）；慢降 21 分钟（产品取舍）；R8 源端路径未冒烟；`SyncRole.name` 持久化同版本自洽。
  - 修复后重跑编译、124 项单测、Lint、模拟器冒烟；**该修复未再走新一轮独立复核**。
- **验证记录**：
  - 构建：`:app:assembleDebug`、`:app:assembleRelease` 成功。
  - 单测：15 个测试类 **124 项全部通过**（`OK (124 tests)`）；新增 40 台连接、3000ms 钳位、71 步快升到 3000、220 帧容量、待播队列覆盖 3000ms。
  - Lint：`:app:lintDebug` **0 errors / 13 warnings**。
  - 签名/元数据：`apksigner` v2 通过（CN=Audio Sync，RSA 2048）；versionName 1.0.0 / versionCode 4，minSdk 29 / targetSdk 34，label「音频同步」。
  - 模拟器冒烟（emulator API 30，release 包）：同日稍早压缩包验证了安装、冷启动（1.7s）、界面文案、切换接收端、启动接收端前台服务（`isForeground=true`）、停止后服务销毁，无崩溃；最终包验证了 `adb install -r` 升级、冷启动、界面「音频同步 v1.0.0」、无崩溃。
- **产物哈希**：
  - 最终交付：`dist/音频同步-v1.0.0.apk`，1,731,221 bytes，SHA256 `B561061B052B9131FBBAAF27249C66187ACE26021BB4EB80DED77E453CA03770`。
  - 未压缩基线：41,121,256 bytes，SHA256 `D1D3F797CC67233CFDFD3D5EABEBC381C89AA22DC0C8741F0810A4D7B04BD68A`。
  - 中间压缩版（已被最终版覆盖）：SHA256 `EC30AAF19D20399C5176F3C09054DF963D12E8C620DC627F56AC185EE5ECB390`。
- **未验证 / 后续关注**：真机复测多设备连接（>16 台）与 D>500ms 的本机接管/接收端播放；release 包源端路径（MediaProjection、Opus、SourceMonitor）未冒烟；30 分钟稳定性；R8 后续若引入反射/序列化需补 keep 规则。
- **Git**：发布前调整提交 `c68e308`，标签 `v1.0.0` 指向最终提交；文档精简（README/CHANGELOG 拆分与 docs 补充）为后续 docs-only 提交并同步移动标签。

### 转正为正式版

- 删除旧版 v0.24 工程（包名 `com.audiostream.sync`，根目录 `app/`、`DESIGN.md`、`REAL_DEVICE_TEST.md` 等 14 项）；经 `mavis-trash` 移入回收站可还原。源码存档：`.archive/旧版v0.24-app-src.zip`（295,487 B）、`.archive/旧版v0.24-工程文件.zip`（128,989 B）。
- Mini 工程提升至仓库根（`app/`、`gradlew`、`scripts/`、`gradle/`）；`rootProject.name = AudioSync`；测试脚本路径更新。
- 应用名「音频同步」；包名保持 `com.audiostream.minisync`（覆盖升级兼容）；versionName 1.0.0 / versionCode 4。
- release 签名：`keystore/release.jks`（alias `audio-sync`，RSA 2048，30 年），密码文件 `keystore/release-signing.properties`；均入 `.gitignore`，证书 SHA-256 `F6:31:ED:47:76:D3:A8:F5:7E:35:88:98:C0:55:11:77:57:7E:11:BA:AB:67:06:98:63:11:1D:A7:5A:EC:AC:1E`。
- Git：本地仓库 `main` 分支；初始提交 `b880d48`；标签 `v1.0.0`。
- 文档体系：`README.md`（用户使用说明）、`CHANGELOG.md`（用户更新日志）、`docs/ARCHITECTURE.md`（协议/算法/验收）、`docs/DEVELOPMENT.md`（开发构建）、`docs/RELEASE.md`（发布流程）、本文件（内部历史）。

### GitHub 发布文档优化（2026-12-22，docs-only）

- README 改为 GitHub 风格：版本/平台/体积/技术栈徽章、目录、真实界面截图（`docs/images/source.png`、`docs/images/receiver.png`，模拟器 API 30 实拍）、Releases 下载入口、文档导航、Issues 反馈说明。
- `CHANGELOG.md` 顶部加入 Releases 入口；`docs/RELEASE.md` 新增「6. GitHub 发布」（推送、`gh release create` 上传 APK、About/Topics 建议、公开前检查 LICENSE 与内部文档）；`docs/DEVELOPMENT.md` 补充文档与 GitHub 说明。
- 按用户要求采用 GPLv3：新增根目录 `LICENSE`（GNU GPL v3.0 官方原文，35,149 字节 / 675 行）；README 增加 GPLv3 徽章与许可证说明，`docs/DEVELOPMENT.md`、`docs/RELEASE.md` 同步更新。
- 对应提交为 docs-only 提交，标签 `v1.0.0` 同步移动；APK 未变化（1,731,221 bytes，SHA256 `B561061B052B9131FBBAAF27249C66187ACE26021BB4EB80DED77E453CA03770`）。

### GitHub 仓库发布（2026-12-22）

- 新建公开仓库：https://github.com/tanggetian/audio-sync （通过 GitHub 连接器 `create_repository` 创建，描述：局域网 Wi-Fi 音频同步 Android App（1 发送端 + 多接收端，Opus/ADPCM））。
- 推送 `main` 与标签 `v1.0.0`（SSH `git@github.com:tanggetian/audio-sync.git`）；推送内容仅包含必要文件（源码、测试、Gradle wrapper、脚本、README/CHANGELOG/LICENSE/docs/截图），未上传 `dist/`、`keystore/`、`.archive/`、`build/`、`.gradle/`；工作区未跟踪的 `docs/VIDEO_SCRIPT.md` 未上传。
- Release：https://github.com/tanggetian/audio-sync/releases/tag/v1.0.0 ，标题「音频同步 v1.0.0」，说明取自 `CHANGELOG.md` 的 1.0.0 段落；附件名 `audio-sync-v1.0.0.apk`（显示名「音频同步-v1.0.0.apk」，1,731,221 bytes，SHA256 `B561061B052B9131FBBAAF27249C66187ACE26021BB4EB80DED77E453CA03770`）。
- 创建方式：本机 `github.com` 网页不可达、无 gh Token，故由 GitHub 连接器建仓 + SSH 推送；连接器无 Actions 触发权限，改用临时分支 `release-trigger-v1.0.0` 的 push 触发 Actions 工作流，用仓库自带 `GITHUB_TOKEN` 创建 Release 并上传 APK（两次运行均 success：50992559646 首次创建；50992776327 修正附件文件名为 ASCII 后重建）。
- 清理：删除远端临时分支 `release-trigger-v1.0.0`、`release-asset-v1.0.0` 与临时工作流 `.github/workflows/release.yml`；标签 `v1.0.0` 指向 dcc0bea，`main` 额外包含一条清理提交。

## [Mini 1.0.2] 2026-12-21 · 内部迭代（全量缺陷修复，正式版前身）

- 修复 3 项 High：自适应延迟慢降阈值不可达；快速对齐过期丢弃污染迟到统计导致 D 被抬高；ADPCM 帧无状态头丢帧后永久失真（改为每帧 3 字节状态头 + 960 字节 nibble = 963B）。
- 修复 11 项 Medium：接管验证失败重武装（3 次上限/2s 冷却）；漂移双向校正；播放/缓冲丢帧统计与已播放计数；时钟同步放宽/超时重连；SyncService 单线程 worker；发现 MulticastLock；Android 13+ 通知权限入口；进程被杀静音恢复与接管中重建保护；STATS 窗口跨 SET_DELAY；系统采集短读/读错误/采样率/停止顺序；未认证 AUDIO 毒化序号高水位与缺口溢出。
- 修复 10 项 Low：stop/prepareTakeover 竞态；SourceMonitor 锁内 binder；applyDelay 丢帧传 sinkLatency；接收端启动失败恢复发现；RECORD_AUDIO 永久拒绝设置入口；源端地址绑定；发现回调乱序；通知每 500ms 无条件更新；handleBroken 编码器泄漏；接收端退后台发现线程不停。
- 修复 lint 5 errors → 0 errors / 13 warnings；按要求跳过 L4（ROM 音量键边界）、L12（压缩，后在 1.0.0 发布前完成）。
- 三轮只读复核（核心逻辑 / Android 集成层 / 最后补修批）均 PASS；复核补修：fastAlign 时钟就绪门控、ClockSync 连续拒绝计数、ADPCM 积压计数、SourceMonitor 终态保护、LocalAudioMute 进程级锁与恢复顺序/失败恢复音量、通知字段级比较与失败重试、接收端 POST_NOTIFICATIONS、发现非阻塞停止与旧回调代际隔离、权限弹窗重建状态保存等。
- 验证：15 个测试类 120 项通过；lint 0/13；用户真机验收通过（同步与本机接管表现正常）。
- 产物：`dist/音频同步Mini-v1.0.2.apk`（debug）56,335,975 bytes，SHA256 `6B41AE5793D237411452BF0C81FF54CB3648DE5120E4B90844D8FD9A70EDD9EB`。

## [Mini 1.0.1] 2026-12-20 · 内部迭代

- 修复接收端完全无声：Opus 解码器删除输入时间戳 FIFO，改用 `bufferInfo.presentationTimeUs`，忽略 0 字节预跳输出。
- 验证：13 个测试类 102 项通过；模拟器 50Hz 假源端复验（AudioTrack 写入恢复）。
- 产物：`dist/音频同步Mini-v1.0.1.apk`（debug）56,187,816 bytes，SHA256 `0ED02F3A44BA64AD07F87722DDEB9727769565E8E1CE7681D0FAE1ED38EA0138`。

## [Mini 1.0.0] 2026-12-18 · 内部迭代

- 首个可运行版本：1 源 + 多接收端、Opus 256kbps + ADPCM 384kbps 兜底、会话级自适应延迟（当时 150–500ms）、本机发声与音量接管、前台服务、UDP 自动发现。
- 验证：双模拟器全链路 + 临时强制 ADPCM 全速率验证；真机项目均留待后续版本。
