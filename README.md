# 音频同步（Audio Sync）v1.0.0（正式版）

独立极简 Android App，只做一件事：**局域网 Wi-Fi 音频同步**。1 个发送端 + 多个接收端（接收端数量不设上限，由用户按网络与设备性能决定），发送端同时接管本机发声与音量，让发送端与所有接收端一起出声。

> 本工程是正式版主体。早期以「音频同步 Mini」名义内部迭代（Mini 1.0.0 / 1.0.1 / 1.0.2），现统一为「音频同步」；旧版 v0.24 工程已废弃并归档（见 `CHANGELOG.md`）。包名沿用 `com.audiostream.minisync`，便于在已安装设备上覆盖升级并保留既有配置。

- 包名：`com.audiostream.minisync`（沿用 Mini 期包名，便于覆盖升级）
- 应用名：音频同步
- 版本：versionName 1.0.0 / versionCode 4（正式版首版）
- 系统要求：Android 10+（minSdk 29），targetSdk / compileSdk 34
- 正式包：`app/build/outputs/apk/release/app-release.apk`（交付副本 `dist/音频同步-v1.0.0.apk`，**release 签名**）；调试包 `app/build/outputs/apk/debug/app-debug.apk`（debug 签名，仅供开发自测）

## 功能范围

- **单 APK 双角色**：发送端（本机采集并接管发声）/ 接收端（接收并同步播放），会话运行中禁止切换角色。
- **连接数量**：不设固定上限（已移除早期 16 台上限）；接收端数量由用户自行决定，仅受协议 peerId 空间（1..65534）限制。实际可稳定连接的数量取决于 Wi-Fi 空口、AP 转发能力与源端性能——**连接设备较多时可能出现卡顿、延迟抬升或丢帧**，建议使用 5GHz Wi-Fi、关闭 AP 隔离并先用多台设备实测。
- **发送端**
  - 采集：MediaProjection + AudioPlaybackCapture（系统内录），48kHz / 16bit / 立体声 / 20ms 整帧（3840 字节）。
  - 编码：MediaCodec Opus，256 kbps、VBR、complexity=10。初始化回退顺序：高质量配置 → 基础配置（同码率）→ 96 kbps Opus → ADPCM 384 kbps（协议 flags bit0=1 标记）。运行中编码器异常释放重建一次，再失败切 ADPCM。
  - 扇出：UDP 单播给每个活跃接收端（发送队列容量 32，满丢最旧并计数）。
  - 本机发声接管（会话启动且系统音频捕获授权成功后自动启用，无开关）：状态展示「等待媒体声… / 正在接管 / 已接管 / 无法接管或已恢复」。检测到媒体声后静音 STREAM_MUSIC，并用 USAGE_ALARM 低延迟播放同一采集音频，时间轴与接收端一致（captureTs + D − 输出延迟补偿）。若 ROM 在静音后切断了系统音频采集，立即恢复媒体音量并冷却 2s 后重新等待（最多 3 次验证失败后判定无法接管并停止接管）。
  - 音量接管：接管期间前台界面拦截音量加/减键并转调 STREAM_ALARM；后台监听 VOLUME_CHANGED_ACTION 把媒体档位变化换算到闹钟档位后立刻重新静音媒体流（含 ROM 静音清零档位保护）。**调节音量不会退出接管，媒体流持续保持静音，完全由闹钟流接管发声。**
- **接收端**
  - 发现：UDP 广播自动发现（显示源名称 + IP:端口，点击填入），支持刷新；发现被网络阻断时可手动输入 `IP` 或 `IP:端口`（默认 57421）。
  - 连接：每 300ms HELLO 直至收到 HELLO_ACK；立即 PING 建立时钟同步，时钟未就绪时每 50ms 补发 PING；时钟就绪后每秒 PING + STATS；已连接但 5s 内时钟始终未就绪则自动重连。
  - 时钟同步：NTP 公式 offset = ((t2 − t1) + (t3 − t4)) / 2，仅接受 RTT ≤ 1000ms 样本（常态上限 200ms；启动阶段连续 2 次因 RTT 超限被拒且尚未就绪时放宽到 1000ms 完成粗同步），最近 7 个样本取中位数并一阶平滑，2 个有效样本即可调度，>150ms 异常跳变丢弃。
  - 播放：抖动缓冲（默认 220 帧容量 ≈ 4.4s，覆盖 3000ms 最大延迟与抖动余量；按采集时间排序去重，拒绝越界/跳变异常序号，迟到容差 80ms）→ 提前约 30ms 解码 → 低延迟 AudioTrack（USAGE_MEDIA、FLAG_LOW_LATENCY）；≥30ms 偏差时以 ±0.1% 连续相位线性重采样做漂移校正，欠载时额外略微放慢（rate 上调）、播放队列积压时额外略微加快（rate 下调）形成双向校正；无帧可播时补 20ms 静音并计欠载；启动/重连执行快速对齐，快速对齐丢弃过期帧只计 expiredDrops 不计迟到帧；「已播放帧」按实际提交播放器计数。解码输出/播放器队列/就绪队列/抖动缓冲溢出丢弃均计入迟到统计可见。
  - 重连：2.5s 未收到源端有效包（AUDIO/PONG/SET_DELAY/HELLO_ACK）进入「重连中」，清空缓冲与时钟同步，每 300ms 重发 HELLO；源端重启（新 sessionId）后自动重新握手恢复播放。
  - 看门狗：AudioPlayer / OpusDecoder 异常自动重建（5s 内最多 2 次，超限退避 500ms 并报错）。
- **会话级自适应延迟**：初值 160ms，范围 150–3000ms，由源端统一决策并下发给所有接收端与源端本机接管（详见下文）。
- **稳定性与系统集成**：前台服务（发送端 mediaProjection 类型 / 接收端 mediaPlayback 类型）、持续通知（仅在状态变化时更新）、PARTIAL_WAKE_LOCK + WifiLock(HIGH_PERF) + MulticastLock；会话启停/MediaProjection 操作在单线程 worker 串行执行不阻塞主线程；协议与各缓存队列全有界（丢旧 + 计数）；停止/异常释放全部资源；发现阶段单独持有 MulticastLock 且退后台自动停止发现，接收端启动失败自动恢复发现；进程被杀后启动时兜底恢复遗留媒体静音；后台线程异常捕获计数不崩溃。
- **非目标**：不做蓝牙/BLE、iOS、多发送端、接收端分组、录音/导出、加密与鉴权（局域网明文 UDP）、旧版 App 协议兼容；不引入 native/JNI 库（无 libopus / Oboe / SoundTouch）。参考 Snapcast 的设计思想（固定延迟 + 源端时间戳 + 客户端时钟同步），未复制其 GPL 源码。

## 协议概要（版本 1）

所有整数小端序。包头固定 32 字节：

| 偏移 | 长度 | 字段 | 说明 |
|---|---|---|---|
| 0 | 4 | magic | 0x4D534E43（"MSNC"） |
| 4 | 1 | version | 1 |
| 5 | 1 | type | 1 AUDIO / 2 HELLO / 3 HELLO_ACK / 4 PING / 5 PONG / 6 STATS / 7 SET_DELAY / 8 BEACON / 9 PROBE |
| 6 | 2 | flags | bit0=1 表示 ADPCM 音频帧 |
| 8 | 8 | sessionId | 源端每次会话随机生成（非 0）；HELLO/PROBE 阶段为 0 |
| 16 | 2 | peerId | 源端固定 0；接收端由源端分配（1..65534）；未分配 0xFFFF |
| 18 | 2 | dstId | 目标 peerId；广播 0xFFFF |
| 20 | 4 | seq | AUDIO 为音频序号（每会话从 0 递增）；控制包为各自计数 |
| 24 | 8 | timestampUs | AUDIO：源端采集时刻（源 MonotonicClock，us）；控制包：发送时刻（us） |

- 负载：HELLO 20B（deviceId[16] + localPort(u16) + preferredDelayMs(u16)）；HELLO_ACK 8B（assignedPeerId(u16) + delayMs(u16) + delayEpoch(u32)）；PONG 30B（echoT1(u64) + t2(u64) + t3(u64) + delayMs(u16) + delayEpoch(u32)）；STATS 16B（maxTransitMs, jitterMs, lateFrames, lossFrames, underruns, bufferedFrames, suggestedDelayMs, reserved 各 u16）；SET_DELAY 6B（delayMs(u16) + delayEpoch(u32)）；BEACON = audioPort(u16) + nameLen(u8) + name(UTF-8 ≤32)；PROBE 空负载。
- 音频：固定 48kHz / 立体声 / 20ms。Opus 256 kbps 为主；ADPCM 384 kbps 兜底（4:1 IMA ADPCM，由 flags bit0=1 判定；每帧 963 字节 = 3 字节状态头（predictor LE16 + index u8）+ 960 字节 nibble，丢帧/重连后可独立重同步）。
- 校验：长度不足/超限（MAX_PACKET_BYTES=1500）、magic/version 不匹配、sessionId/peerId/dstId 不匹配一律丢弃并计数；所有长度字段做上界与溢出检查。接收端按源 IP 过滤（忽略端口，兼容中继/多网卡），严格校验 sessionId / peerId / dstId，并且只对抖动缓冲接受的帧更新活跃时间与统计。源端按槽位源 IP 校验 PING/STATS，活跃槽位不允许其他 IP 以相同 deviceId 的 HELLO 顶替（超时后允许新 IP 重新加入）。
- 连接数量：不设固定上限（peerId 1..65534 动态分配，3.5s 超时回收槽位）；延迟字段 delayMs 为 u16，协议支持 150..3000ms。
- 源端槽位 3.5s 未收到 PING/STATS 判定接收端离线并从扇出移除；接收端 2.5s 无源包进入重连。

## 端口与网络要求

- 设备需连接**同一 Wi-Fi / 热点**；关闭路由器 **AP 隔离** 与 **VPN**（会阻断局域网广播与单播）。
- 端口：音频/控制 **UDP 57421**；发现 **UDP 57430**。系统/路由器防火墙需放行，否则自动发现或连接失败。
- 自动发现依赖 UDP 广播；若网络阻断广播，请在发送端界面查看「本机 IP」，在接收端手动输入 `IP`（默认端口 57421）或 `IP:端口`。
- 明文 UDP，无加密/鉴权，仅限可信局域网使用。

## 构建

环境（本机已验证）：

- JDK 17：`D:/tools/jdk/jdk-17.0.21+9`（设置 `JAVA_HOME`）
- Android SDK：`D:/tools/androidsdk`（设置 `ANDROID_HOME`、`ANDROID_SDK_ROOT`，需 platform 34 与 build-tools 34.0.0）
- Gradle 8.9 wrapper、Kotlin 1.9.x、Compose

命令（PowerShell）：

```powershell
$env:JAVA_HOME='D:/tools/jdk/jdk-17.0.21+9'
$env:ANDROID_HOME='D:/tools/androidsdk'
$env:ANDROID_SDK_ROOT='D:/tools/androidsdk'
Set-Location 'D:/ai工作区/音频同步'

# 构建调试 APK + 编译单测
.\gradlew.bat --no-daemon :app:assembleDebug :app:compileDebugUnitTestKotlin

# 构建正式包（需要 keystore/release-signing.properties）
.\gradlew.bat --no-daemon :app:assembleRelease

# 运行全部单元测试（15 个测试类，124 项）
powershell -NoProfile -ExecutionPolicy Bypass -File '.\scripts\run-tests.ps1' -NamesCsv 'ProtocolTest,DiscoveryTest,ClockSyncTest,PlaybackTimelineTest,JitterBufferTest,PlaybackSchedulerTest,ResamplerTest,AdaptiveDelayControllerTest,ReceiverStatsTest,SourceMonitorMathTest,EncoderPumpTest,PcmCodecTest,MultiReceiverLoopbackTest,ReceiverSessionTest,SourceSessionTest'
```

说明：工程路径含中文，直接 `gradlew testDebugUnitTest` 会出现 test worker ClassNotFoundException，因此单测用 `scripts/run-tests.ps1`（JUnitCore 直跑 `app/build/classes/kotlin/test` 与 `debugUnitTest` 类目录）执行。

APK 输出：调试包 `app/build/outputs/apk/debug/app-debug.apk`；正式包 `app/build/outputs/apk/release/app-release.apk`（交付副本：`dist/音频同步-v1.0.0.apk`）。

release 包启用 R8 代码裁剪/混淆与资源收缩（`isMinifyEnabled = true`、`isShrinkResources = true`），并移除了未使用的依赖（appcompat、material-icons-extended、未用的 lifecycle/测试协程包等），体积较未压缩版本明显减小。

### 签名

- 正式包使用 `keystore/release.jks`（alias `audio-sync`，RSA 2048，有效期 30 年）签名。
- 密码保存在 `keystore/release-signing.properties`（`storeFile` / `storePassword` / `keyAlias` / `keyPassword`）。**`keystore/` 已加入 `.gitignore`，严禁入库**；换机或重装系统前请单独备份 keystore 与属性文件，丢失后无法再发布同签名升级包。
- 缺少 `keystore/release-signing.properties` 时 release 产物不会带签名，请勿对外分发。
- release 签名与早期 debug 签名不同：**手机上若仍装着 debug 签名的 1.0.2，必须先 `adb uninstall com.audiostream.minisync` 再安装正式包**（卸载会清除本机保存的角色偏好与静音恢复状态）。

## 版本管理

- 仓库：本地 Git（`main` 分支），暂不配置远程；发布记录见 `CHANGELOG.md`，发布流程见 `docs/RELEASE.md`。
- 常用命令：

```powershell
git status                                  # 查看改动
git add -A; git commit -m "feat: ..."       # 提交
git tag -a v1.0.1 -m "v1.0.1 ..."         # 打版本标签
git log --oneline --decorate                # 查看历史与标签
```

- 约定：`versionCode` 单调递增（发布新包必须大于已发布版本，否则无法覆盖安装）；`versionName` 三段式；每次发布同步更新 `CHANGELOG.md`、README 版本信息并打 Git 标签。

## 安装与使用

1. 安装 APK（`adb install -r 音频同步-v1.0.0.apk`，或把 APK 发到手机直接安装，需允许未知来源）。若手机上仍是 debug 签名的 1.0.2，请先执行 `adb uninstall com.audiostream.minisync` 再安装。
2. **发送端**：打开 App → 角色选「发送端：本机采集并接管发声」→ 点「开始会话」→ 首次会依次申请录音/通知权限并弹出系统「开始录制或投射」授权框（Android 14 每次会话都需确认）→ 授权成功后显示「已启动 · 接收端 N」「本机发声接管：等待媒体声…」「当前延迟 D」「编码：Opus 256 kbps」。
3. 在发送端手机上播放任意音乐/视频（未被 DRM 保护且允许内录的 App）；检测到媒体声后接管状态变为「正在接管」→「已接管」，此时发送端媒体流被静音、由闹钟流延迟发声，调节音量键或音乐 App 内音量条只改变音量大小，不会退出接管。
4. **接收端**：另一台手机打开 App → 角色选「接收端：接收并同步播放」→ 在自动发现列表点选源设备（或输入发送端界面显示的 IP / IP:端口）→ 点「开始会话」（Android 13+ 首次会先申请通知权限，拒绝仍可连接，仅通知栏不显示）→ 状态「已连接 · 同步中」，指标实时刷新（当前 D、RTT、缓冲帧数、端到端延迟、同步误差等）。
5. 多台接收端重复第 4 步即可（接收端数量不设上限）。**连接设备较多时可能卡顿**：受 Wi-Fi 空口、AP 转发与源端性能影响，建议使用 5GHz 并关闭 AP 隔离，必要时先减少同时连接数排查网络瓶颈。每台设备只能选一个角色，同一设备不能同时开源/收。
6. 点「停止会话」结束，发送端自动恢复媒体音量，双方释放前台服务、通知与锁。
7. 建议两台设备都在系统设置里允许后台运行/关闭电池优化（App 底部提供「关闭电池优化（推荐）」入口），降低锁屏或切后台时被系统限制采集/播放的概率。

## 权限说明

| 权限 | 用途 |
|---|---|
| RECORD_AUDIO | 系统音频捕获（AudioPlaybackCapture）前置条件 |
| POST_NOTIFICATIONS | Android 13+ 显示前台服务通知 |
| FOREGROUND_SERVICE / FOREGROUND_SERVICE_MEDIA_PROJECTION / FOREGROUND_SERVICE_MEDIA_PLAYBACK | 前台服务保活（发送/接收） |
| INTERNET、ACCESS_NETWORK_STATE、ACCESS_WIFI_STATE、CHANGE_WIFI_MULTICAST_STATE | UDP 通信、发现广播、MulticastLock |
| WAKE_LOCK、MODIFY_AUDIO_SETTINGS | 防休眠、音频流静音/音量接管 |

此外 AndroidX 会自动合并签名级内部权限 `com.audiostream.minisync.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`（仅本应用可用，用于限制动态广播接收器，无需用户授权）。不申请定位、蓝牙、存储权限；无云端/后台静默采集，数据只在局域网内传输。

## 自适应延迟说明

范围 150–3000ms，初值 160ms，**会话级统一**（源端决策，本机接管与所有接收端共用同一个 D）。延迟上限放宽到 3000ms 用于高抖动/多接收端/弱网场景保连续性；D 越大端到端延迟越高，且抖动缓冲占用随 D 增大（默认容量 220 帧 ≈ 4.4s）。

- 接收端每秒上报 STATS（1 秒窗口增量）：
  - `maxTransitMs`：本窗口 AUDIO 帧 `(到达本地时刻 − (captureTsUs − offset))` 的最大值；
  - `jitterMs`：相对窗口最小值的最大偏离；
  - `lateFrames` / `lossFrames` / `underruns` / `bufferedFrames`；
  - `suggestedDelayMs = clamp(maxTransitMs + 90, 150, 3000)`；若本窗口 `lateFrames > 0` 或 `underruns > 0`，则取 `max(suggestedDelayMs, 当前 D + 40)`；否则若 `lossFrames > 0`，取 `max(suggestedDelayMs, 当前 D + 20)`。
- 源端 `AdaptiveDelayController` 聚合所有活跃接收端取最差：
  - **快升**：`needed > 当前 D` 且距上次抬升 ≥1s → `newD = min(3000, min(needed, D + 40))` 立即生效，epoch+1（每秒最多抬一次，可连续抬升直到满足；从 160ms 升到 3000ms 最多约 71 秒）；
  - **慢降**：所有接收端 `suggested ≤ max(150, 当前 D − 60)` 且迟到/欠载/丢包均为 0 连续达 9 秒 → `newD = max(150, D − 20)`，epoch+1 并重置稳定计时；D 变化后接收端清空当前 STATS 窗口事件计数，避免旧窗口事件继续抬高延迟；
  - 其余情况保持 D 不变。
- 变化时源端立即向所有接收端单播 SET_DELAY(delayMs, delayEpoch)，同时 HELLO_ACK 与 PONG 都携带当前 D/epoch，丢包也能自动收敛；接收端仅接受 epoch ≥ 本地的更新。
- 接收端：D 增大时后续帧最多多等 40ms（可能一次短暂间隙，无爆音）；D 减小时丢弃已过期缓冲帧，不补播、不倒灌。

## 指标含义

发送端：
- **状态**：未启动 / 已启动 · 接收端 N
- **本机发声接管**：等待媒体声… / 正在接管 / 已接管 / 无法接管或已恢复
- **当前延迟 D**：会话级自适应延迟（ms）
- **编码**：Opus 256 kbps 或 ADPCM 384 kbps（兜底）
- **已发送帧 / 丢帧**：编码输出并进入发送队列的帧数；采集队列/编码队列/发送队列丢弃帧数之和
- **本机 IP**：发送端局域网 IPv4（手动连接时填写给接收端）

接收端：
- **状态**：连接中 / 已连接 · 同步中 / 重连中
- **当前延迟 D**：会话级自适应延迟（ms）
- **建议延迟**：接收端最近一个统计窗口上报的 `suggestedDelayMs`
- **RTT**：最近时钟同步往返时延（ms）
- **缓冲帧数**：抖动缓冲中当前等待播放的帧数（每帧 20ms）
- **端到端延迟**：已连接时为当前 D（估算），未连接为 0
- **同步误差**：自会话开始（重连/重置后清零）累计的调度误差平均值：帧实际提交时刻相对理想播放时刻的绝对偏差（ms）
- **已接收 / 已播放 / 迟到 / 丢包 / 欠载**：会话累计计数（已播放 = 实际提交给播放器的帧；迟到 = 超过 80ms 容差或播放/缓冲溢出被丢弃的帧；丢包 = 按 seq 缺口估算，单次缺口封顶 200 帧；欠载 = 连续空档欠载次数）

## 真机验收清单（设计 §10.3 全文）

以下场景无法在模拟器中完成真实验证，需在真机上逐项验收：

- 发送端 + 1 接收端：接管后两端同时出声，听感无明显回声/错位；音量加/减（前台与后台音乐 App 前台）只改变音量、不退出接管；停止会话恢复媒体音量。
- 1 源 + 2/3 接收端：多端同步，稳态调度偏差 ≤ 20ms（UI 指标）；再逐步增加连接数（如 8–16 台）观察是否出现卡顿、延迟抬升或丢帧（连接设备较多时可能卡顿，属现场 Wi-Fi/性能限制）。
- 弱网/抖动：人为制造 Wi-Fi 干扰或距离，观察 D 自动抬升与回落，音频不中断或快速恢复；高抖动下确认 D 可超过 500ms 直至 3000ms 上限。
- 稳定性：连续播放 30 分钟无崩溃、无持续卡顿；锁屏/切后台正常；接收端断 Wi-Fi 后 3 秒内重连；源端重启后接收端自动恢复；停止/重开多次不泄漏不静音残留。

## 已知限制

- 同一台设备只能运行一个角色，不能同时开源/收。
- 接收端数量不设硬上限，但**连接设备较多时可能卡顿**：Wi-Fi 空口（源端→AP→各接收端）与 AP 转发压力、单接收端抖动都会随连接数放大，并可能把会话级延迟 D 整体抬高；实际稳定数量需按现场网络与设备实测。
- 延迟上限放宽到 3000ms 后，弱网/拥塞时 D 可能被自动抬到较大值（端到端延迟增加、缓冲占用增大到最长约 4.4s）；若不需要高延迟，可改善 Wi-Fi 环境让 D 自动慢降。
- DRM 保护内容、或 App 设置了 `allowAudioPlaybackCapture=false` 时系统不允许内录，发送端会停留在「等待媒体声…」或判定「无法接管或已恢复」（系统限制，无法绕过）。
- 明文 UDP 无加密与鉴权，仅供可信局域网使用；同网段设备可收发/干扰流量。
- 自动发现依赖广播；AP 隔离、VPN、部分企业网络会阻断广播，需手动输入 IP。
- 音量接管依赖 ROM 行为（静音 STREAM_MUSIC 后系统内录仍继续）；若 ROM 静音即切断采集，会自动判定无法接管并恢复媒体音量。
- Opus 编码依赖设备内置 MediaCodec `audio/opus` 编码器；缺失或初始化失败的设备自动回退 ADPCM 384kbps（音质低于 Opus，但链路仍可用）。
- 正式包已改用 release 签名；调试包仍为 debug 签名，两者签名不同，不能互相覆盖安装。
- 模拟器无法验证真实声学同步与音量接管等真机项（见下方验证记录）。

## 验证记录

### v1.0.0 正式版（转正：工程整理 + release 签名 + 版本管理基线）

- 身份：应用名改为「音频同步」；包名保持 `com.audiostream.minisync`；versionName 1.0.0 / versionCode 4（大于已发布的 1.0.2 / 3，可覆盖安装）。
- 发布前调整（版本号不变）：① 接收端连接数量移除 16 台上限，改为动态槽位（受协议 peerId 1..65534 约束；连接较多时可能卡顿，已写入发布说明）；② 会话级延迟上限由 500ms 放宽到 3000ms，接收端抖动缓冲扩大到 220 帧（≈4.4s）、源端本机接管待播队列由 32 帧扩大到 200 帧（覆盖 3000ms + 1s 余量，避免大延迟时本机无声）；③ release 启用 R8 代码裁剪与资源收缩并移除未使用依赖，正式包体积由 41.1MB 降至 1.73MB（约 -95.8%）；④ 全部主源码与测试补充中文注释（39 个主源码文件、15 个测试类均有文件/类/函数级注释）。
- 工程：工程根目录即本仓库（`app/`、`scripts/`、`gradlew` 等）；旧版 v0.24 工程已删除，源码与工程文件归档在 `.archive/`（系统回收站亦可还原）。
- 签名：新增 release keystore（`keystore/release.jks`，alias `audio-sync`），正式包 `dist/音频同步-v1.0.0.apk`；keystore 与密码文件不入库。
- 版本管理：建立本地 Git 仓库（`main`）、`.gitignore`、`CHANGELOG.md`、`docs/RELEASE.md`，并打 `v1.0.0` 标签。
- 验证：`:app:assembleRelease` 与 `:app:assembleDebug` 成功；15 个测试类 **124 项** JVM 单测全部通过（`OK (124 tests)`，新增无上限连接、3000ms 延迟钳位/快升、220 帧缓冲容量等用例）；`:app:lintDebug` 0 errors / 13 warnings；正式包经 `apksigner verify` 校验通过。
- 模拟器冒烟（emulator API 30，release 包）：安装成功、冷启动 1.7s、界面显示「音频同步 v1.0.0」、切换接收端、启动接收端前台服务（`isForeground=true`）、停止会话后服务销毁，全程无崩溃（仅验证 R8 压缩后的运行链路，不代表真机声学同步结论）。
- 正式包：`dist/音频同步-v1.0.0.apk`（**1,731,221 bytes**，SHA256 `B561061B052B9131FBBAAF27249C66187ACE26021BB4EB80DED77E453CA03770`，release 签名，versionName 1.0.0 / versionCode 4，label「音频同步」，`apksigner verify` 通过；未压缩基线为 41,121,256 bytes）。
- 真机：沿用 Mini 1.0.2 的真机验收结论（用户实机验证通过：同步与接管表现正常）。

### Mini 1.0.2（全量缺陷修复，按「能修的全修」，正式版前身）

- 修复范围：3 项 High（自适应延迟慢降阈值不可达；快速对齐过期丢弃污染迟到统计导致 D 被抬高；ADPCM 帧无状态头丢帧后永久失真）、11 项 Medium（接管验证失败一次性放弃并新增重武装；漂移校正单方向不可达；播放/缓冲丢帧统计不可见与已播放虚高；时钟同步无退化/超时路径；前台服务主线程同步启停 ANR 风险与启动中状态；发现阶段 MulticastLock；Android 13+ 通知权限入口；进程被杀静音恢复与接管中 Activity 重建误恢复；STATS 窗口跨 SET_DELAY 多抬 D；系统采集短读/持续读取错误/采样率校验/停止顺序；未认证 AUDIO 毒化 maxRemovedSeq 与 seq 缺口溢出）、10 项 Low（stop/prepareTakeover 竞态遗留静音；SourceMonitor 锁内 AudioManager binder；applyDelay 丢帧未传 sinkLatency；接收端启动失败发现不恢复；RECORD_AUDIO 永久拒绝设置入口；源端地址绑定与 HEAL 顶替；发现回调乱序；通知每 500ms 无条件更新；管线 stop/handleBroken 竞态泄漏编码器；接收端退后台发现线程不停）以及 lint 5 errors（dispatchKeyEvent RestrictedApi 等）。
- 按要求跳过：L4（音量键映射 ROM 边界，需真机确认，不改动未验证的 ROM 行为）；L12（未使用依赖清理 / minify / dex 压缩，按用户「先不着急压缩」暂缓）。
- 独立复核后补修（多轮只读复核：核心逻辑、Android 集成层、最后补修批均 PASS，未发现阻断或中高严重度问题；以下为复核指出的低风险项与自查项，均在交付前修复）：
  - `consumeFastAlign` 改为时钟就绪后才消费，避免新会话握手竞态下快速对齐标志被提前清空；
  - `ClockSync` 放宽计数改为真正的连续超限计数（有效样本打断计数），并补 RTT>1s 仍拒绝与 reset 清零用例；
  - ADPCM 兜底编码器输出积压丢弃纳入 `outputBacklogDropped` 统计（源端丢帧计数与 Opus 路径一致）；
  - `SourceMonitor` 终态 `CAPTURE_SILENCED` 不覆盖 `stop()` 已写入的 `DISABLED`；
  - `LocalAudioMute` 静音/恢复/遗留恢复共用进程级锁，先置进程内标记再持久化、恢复并清理持久化后再清标记；无法确认静音时恢复原音量；
  - 前台通知仅比较实际展示字段（角色/状态文案/消息）再更新，不再因统计计数每 500ms 重发；
  - Android 13+ 接收端启动前非阻塞申请 `POST_NOTIFICATIONS`（拒绝仍继续启动）；
  - 发现停止时主线程不对 ticker/收包线程 `join`（同步关闭 socket 释放端口），并用代际号丢弃旧发现线程晚到回调；
  - 权限弹窗结果回传前 Activity 重建时通过实例状态保存待续的发送端/接收端启动标记，避免授权回调后不启动会话；
  - `SourceMonitor.cleanupTakeover` 与验证失败终态相同，不覆盖 `stop()` 已写入的 `DISABLED`；
  - 通知仅在 `notify()` 提交成功后记录已通知 key，失败时保留旧 key 由 500ms updater 重试；
  - `LocalAudioMute.restore()` 恢复音量失败时保留持久化静音标记，供下次启动/界面重建继续兜底恢复。
- 未做任何真机验证；以下“已通过”仅指 JVM 单测、编译与 Android Lint。
- 构建：`gradlew --no-daemon :app:assembleDebug :app:compileDebugUnitTestKotlin` 成功。
- 单元测试：15 个测试类共 **120 项全部通过**（`OK (120 tests)`），新增 `ReceiverSessionTest`、`SourceSessionTest` 与 H1/H2/H3/M2/M3/M4/M9/M11 回归用例，以及复核后补修的 fastAlign 时钟就绪门控、时钟连续拒绝计数、ADPCM 积压计数与短帧边界用例。
- Android Lint：`:app:lintDebug` 成功，**0 errors / 13 warnings**（原 v1.0.1 为 5 errors / 16 warnings；现剩余告警均为非阻断项：ApplySharedPref×4（为保证静音状态落盘同步性保留 commit）、InlinedApi×2、LockedOrientation/DiscouragedApi、WakelockTimeout、ObsoleteSdkInt（mipmap-anydpi-v26 目录）、StaticFieldLeak 误报、MonochromeLauncherIcon×2）。
- APK：`dist/音频同步Mini-v1.0.2.apk`（56,335,975 bytes，SHA256 `6B41AE5793D237411452BF0C81FF54CB3648DE5120E4B90844D8FD9A70EDD9EB`，debug 签名，versionName 1.0.2 / versionCode 3）。
- 真机待验收（不因本轮修复改变）：实际出声/听感与声学同步、前台按键与后台广播音量接管（含 L4 ROM 音量档位边界）、停止/强杀恢复、MediaProjection/厂商 Opus 解码、多接收端真实 Wi‑Fi、自动发现广播、30 分钟稳定性；接手重武装（最多 3 次、2s 冷却）、音频采集读取错误提示与源端地址校验等 Android 行为类修复仅通过编译、Lint 与静态复核验证，未跑 instrumented 测试。

### Mini 1.0.1（修复：接收端无声）

- 构建：`gradlew --no-daemon :app:assembleDebug :app:compileDebugUnitTestKotlin` 成功。
- 单元测试：13 个测试类共 **102 项全部通过**（`OK (102 tests)`），含真实 UDP 回环的 `MultiReceiverLoopbackTest`（1 源 + 3 接收端扇出、定向控制隔离、会话隔离、后加入快速对齐、SET_DELAY 传播、源重启重连）。
- APK 元数据（aapt2 badging）：package `com.audiostream.minisync`、versionName 1.0.1 / versionCode 2、minSdk 29、targetSdk 34、label「音频同步 Mini」；权限与 v1.0.0 相同（无蓝牙/定位权限，含 AndroidX 自动合并的签名级内部权限 `com.audiostream.minisync.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`）。
- 模拟器复现与修复验证（emulator-5556 API 34 接收端；宿主机 Python 假源端按 50 Hz 重放从模拟器发送端抓取的 200 个真实 Opus 帧，连接地址 `10.0.2.2:57421`，D=300ms）：
  - 修复前（临时诊断日志）：Opus 软件解码器启动阶段连续输出 7 个 0 字节缓冲（消费了输入但不产生 PCM），旧 `inputTsQueue` FIFO 对这些空输出不弹时间戳，导致首个 PCM 输出的映射时间戳滞后约 140ms；所有解码帧均被判超过 80ms 迟到容差并丢弃，诊断计数 `submit=0`、`hasStarted=false`、`underruns=0`、`avgErrUs=0`，而「已播放帧」计数仍随轮询增长——与真机截图（已接收帧/已播放帧持续增长、同步误差 0ms、欠载 0、丢包 0，但完全无声）现象一致。
  - 修复后（临时诊断日志）：`submit>0`、`hasStarted=true`、写入 AudioTrack 的字节数持续增长；解码输出 PCM 的 PTS 与输入 `captureTs` 一致（200ms 慢速重放时间隔约 200ms，无固定滞后）；logcat 出现 `AudioTrack: restartIfDisabled ... disabled due to previous underrun, restarting`，证明 PCM 已实际写入 AudioTrack。
  - 最终 v1.0.1 APK（已清理全部诊断代码）安装到 emulator-5556，用 50 Hz 假源端（40s，D=300ms）终验：UI 显示版本 v1.0.1、地址 10.0.2.2:57421、「已连接 · 同步中」、D=300ms、建议延迟 340ms、RTT 41ms、缓冲帧数 24、端到端延迟 300ms；logcat 持续出现 AudioTrack 写入/欠载重启日志；停止会话后前台服务无残留、`logcat -b crash` 无崩溃、UI 回到未启动（D=160ms）。
  - 未验证 / 环境限制：模拟器上软件 Opus 解码器实测仅约 4–6 帧/s，远低于实时 50 帧/s，因此 50 Hz 重放时模拟器仍会出现大量因解码产能不足导致的迟到/欠载；本次模拟器验证只证明「握手 → 解码 → 提交 → AudioTrack 写入」链路已打通，不能证明实时流畅播放。模拟器无真实音频输出，无法验证真实声学同步与听感；真机上的 Opus 实时解码、声学同步、本机发声与音量接管（WAITING→ACTIVE/VERIFYING）、Android 14 真机 MediaProjection/厂商解码器行为、多接收端真实 Wi‑Fi 场景均需用 v1.0.1 在真机验收。

### Mini 1.0.0（双模拟器全链路与临时 ADPCM 验证，供参考）

- 构建：`gradlew --no-daemon :app:assembleDebug :app:compileDebugUnitTestKotlin` 成功。
- 单元测试：13 个测试类共 **102 项全部通过**（`OK (102 tests)`），含真实 UDP 回环的 `MultiReceiverLoopbackTest`（1 源 + 3 接收端扇出、定向控制隔离、会话隔离、后加入快速对齐、SET_DELAY 传播、源重启重连）。
- APK 元数据（aapt2 badging）：package `com.audiostream.minisync`、versionName 1.0.0 / versionCode 1、minSdk 29、targetSdk 34、label「音频同步 Mini」；权限为上表各项，另含 AndroidX 自动合并的签名级内部权限 `com.audiostream.minisync.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`（仅本应用可用）；无蓝牙/定位权限。
- 模拟器（emulator-5554 API 30 源端 / emulator-5556 API 34 接收端，经宿主机 UDP 中继以手动地址 `10.0.2.2:57450` 连接）：
  - 已验证（最终 APK，含两次独立复验）：
    - 安装与启动、接收端角色持久化、RECORD_AUDIO 与 MediaProjection 授权流程；
    - 手动地址 `10.0.2.2:57450` 握手：源端「已启动 · 接收端 1」「Opus 256 kbps」「等待媒体声…」；接收端「已连接 · 同步中」，RTT、建议延迟、缓冲帧数（本版本模拟器上 0–1 帧波动）、端到端延迟刷新；
    - 两端前台服务与通知：`dumpsys activity services` 显示 `isForeground=true`，`dumpsys notification` 有对应 NotificationRecord；
    - 停止源端会话后 3.6s 内检查接收端界面为「重连中」（D 重置 160ms、缓冲/RTT 清零），源端服务已销毁；
    - 重新启动源端并授权后，接收端自动恢复「已连接 · 同步中」，源端恢复「已启动 · 接收端 1」；
    - 停止两端后 `dumpsys activity services` 与 `dumpsys notification` 均无该应用残留，UI 回到「未启动」、D 160ms、计数清零；两端 `logcat -b crash` 无 FATAL/崩溃。
    - 说明：最终 APK 走 Opus 路径，在该模拟器上软件 Opus 编码器过慢（见下），接收端缓冲帧数基本为 0–1、无法形成实际播放，因此「实时音频播放 / 同步误差刷新 / 自适应延迟回落」未在最终 APK 的模拟器测试中覆盖。
  - 已验证（临时强制 ADPCM 构建，仅用于模拟器全速率验证，未包含在最终 APK 中）：接收端全速率解码/播放管线（rx≈48 帧/s、played≈47 帧/s、loss=0；启动阶段 under=1；接收端界面在前台软件渲染时约 10 帧/s 迟到，切到后台后 11s 内仅约 9 帧迟到，即 <1 帧/s）、自适应延迟由 160ms 快速抬升到当时上限 500ms、界面指标刷新（同步误差读数约 65ms）、中继断流后重连重新握手、停止会话后资源释放。
  - 未验证 / 环境限制：模拟器无真实音频输出与扬声器，无法验证真实声学同步与听感；该模拟器上软件 Opus 编码器（`c2.android.opus.encoder`，complexity=10）单帧耗时约 50ms+（仅约 15 帧/s，远低于实时的 50 帧/s），且无音频设备时采集时钟约 40 帧/s，因此在模拟器上 Opus 路径只能验证握手/时钟同步/状态/重连与停止清理，实时流畅播放、稳定 ≤20ms 同步误差与自适应延迟「慢降」回落需真机验收（模拟器源端会因此出现较多「丢帧」计数，属环境性能所致）；双模拟器经中继无法验证 UDP 广播自动发现（改用中继手动地址）；真机 Opus 实时编码/解码、本机发声与音量接管（WAITING→ACTIVE/VERIFYING）、Android 14 真机 MediaProjection/解码器行为、多接收端真实 Wi‑Fi 场景均留待真机验收。
- v1.0.0 / v1.0.1 修复的真实缺陷：
  1. **Opus 编码器输出 PTS 不可信**：诊断发现源端 `c2.android.opus.encoder` 输出 `bufferInfo.presentationTimeUs` 按“首帧 + 20ms×输出序号”合成，与真实采集时间脱节且编码偏慢时持续漂移，导致接收端 transit 巨大、全部判迟到。修复：`OpusEncoder` 使用输入时间戳 FIFO，按顺序把真实采集时间回填给输出帧，FIFO 为空时回退 codec PTS；`OpusDecoder` 不使用 FIFO，直接使用 MediaCodec 解码输出继承的输入 PTS（见第 4 条）。
  2. **发现端口自回环风暴**：源端曾对发往 57430 的任意包（包括自身广播回环回来的 BEACON）单播回复 BEACON，形成无限自回包风暴占满 CPU 并触发 GC 风暴。修复：源端只对 PROBE 单播回复 BEACON。
  3. **ADPCM 解码热循环分配**：`AdpcmDecoder.decode` 原先每字节分配一个 `intArrayOf(低, 高)`，每帧约 960 次分配。修复：改为零分配循环（保持低半字节先、高半字节后的位流顺序，单测通过）。
  4. **v1.0.1 修复：Opus 解码器时间戳 FIFO 错位导致接收端无声**：v1.0.0 为与编码器对称，给 `OpusDecoder` 也加了输入时间戳 FIFO，并且只在输出非空时弹出 FIFO 队首。但 MediaCodec Opus 解码器在启动预跳阶段可能先输出若干个 0 字节缓冲（模拟器实测 7 个，消费输入但不产生 PCM），这些空输出不弹 FIFO，使 FIFO 与输出从此相差 7 帧（约 140ms）；在模拟器复现中，之后每个真实 PCM 输出都被贴上滞后 140ms 的时间戳，超过 80ms 迟到容差而全部被调度器丢弃（诊断计数 `submit=0`、`underruns=0`、`avgErrUs=0`，无 PCM 提交给 AudioTrack），这与真机截图「已连接 · 同步中」、已接收/已播放帧持续增长、同步误差 0ms、欠载 0、丢包 0 但完全无声的现象一致。修复：删除 `OpusDecoder` 的输入时间戳 FIFO，改为直接使用 `bufferInfo.presentationTimeUs`（MediaCodec 解码输出会继承对应输入的 PTS，与旧版 v0.24 已验证实现一致），0 字节预跳输出直接忽略。

## 开源与许可

- AndroidX / Jetpack Compose（Apache-2.0）；Android MediaCodec / AudioTrack / AudioPlaybackCapture（AOSP 平台能力）。
- 设计思想参考 Snapcast（固定延迟 + 源端时间戳 + 客户端时钟同步），不复制其 GPL 源码。
- 复用本项目旧版「音频同步」v0.24 中已验证的自研算法与修复，不引入 native 库。
