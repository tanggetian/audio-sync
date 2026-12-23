# 协议与架构说明

> 面向用户的使用说明见根目录 `README.md`；版本历史见 `CHANGELOG.md`。

## 仓库模块

本仓库包含两个 App 与一个共享核心模块：

| 模块 | 类型 | minSdk | 说明 |
|---|---|---|---|
| `core/` | Android library | 22 | 协议 v2、发现编解码、时钟同步、抖动缓冲、播放调度/重采样、统计与建议延迟、接收会话、Opus 解码——两个 App 的**唯一实现来源** |
| `app/` | application | 29 | 音频同步（主端）：发送端 / 接收端双角色，Jetpack Compose 界面 |
| `app-lite/` | application | 22 | 音频同步 L：仅接收端的轻量版，纯原生 View 界面，不依赖 AndroidX / Compose |

- 协议字段、握手与状态机只在 `core/` 修改一次，两个 App 同时生效；改协议时必须同步更新本文档与 `core/` 的单元测试。
- `core/` 不引入 AndroidX / Compose，也不依赖发送端专属代码，因此轻量接收端正式包仍只有约 114 KB。
- 播放与传输的实现按系统版本分层：主端 `app/playback`、`app/transport`（API 29+），轻量端 `app-lite/playback`、`app-lite/transport`（API 22+ 适配，见下文「轻量接收端」）。

## 模块结构

- **源端**：`SyncEngine` 控制循环（约 20ms）驱动 `SourceSession` 与 `SourcePipeline`；`SystemAudioCapture`（MediaProjection + AudioPlaybackCapture）采集 48kHz/16bit/立体声/20ms 帧；按音质档位选择 `RawPcmCodec`（无损直通，5ms/960B 子帧）、`OpusEncoder`（高/标准/省流）或 `AdpcmAudioCodec`（兜底）；`UdpPort` 单发送线程按会话当前传输方式逐目标单播扇出或组播单发，`sendMulticast` 发送组播探测包；`SourceMonitor` + `LocalAudioMute` 负责本机发声接管（静音媒体流、闹钟流延迟播放、音量键/音量广播接管）。
- **接收端**：`UdpPort`（MulticastSocket，收包/组播加入与离开）→ `ReceiverSession`（协议 v2 握手/时钟同步/STATS v2/组播控制/抖动缓冲）→ `ReceiverPlayback`（5ms/20ms 参数、提前解码、调度、PCM 直通与 `PcmConceal` 丢包隐蔽、AudioTrack 提交）→ `AudioPlayer`；`DiscoveryManager`/`DiscoveryPort` 负责 57430 端口自动发现。
- **服务与界面**：`SyncService` 前台服务（主线程仅 startForeground/通知/stopSelf；会话启停、MediaProjection、锁操作在单线程 `SyncServiceWorker` 串行）；`SyncViewModel` + Jetpack Compose 界面（发送端音质/传输设置与接收端列表）。
- **线程模型**：会话/播放/编码/发送/收包/发现各自独立线程；共享状态用会话锁或 `@Volatile`；跨进程 AudioManager 调用与回调尽量在锁外执行。

## 协议概要（版本 2）

所有整数小端序。包头固定 32 字节：

| 偏移 | 长度 | 字段 | 说明 |
|---|---|---|---|
| 0 | 4 | magic | 0x4D534E43（"MSNC"） |
| 4 | 1 | version | 2 |
| 5 | 1 | type | 1 AUDIO / 2 HELLO / 3 HELLO_ACK / 4 PING / 5 PONG / 6 STATS / 7 SET_DELAY / 8 BEACON / 9 PROBE / 10 MCAST_PROBE / 11 MCAST_ACK / 12 SET_TRANSPORT |
| 6 | 2 | flags | AUDIO 帧类型：bit0=1 表示 ADPCM，bit1=1 表示 PCM；其他包为 0 |
| 8 | 8 | sessionId | 源端每次会话随机生成（非 0）；HELLO/PROBE 阶段为 0 |
| 16 | 2 | peerId | 源端固定 0；接收端由源端分配（1..65534）；未分配 0xFFFF |
| 18 | 2 | dstId | 目标 peerId；广播 0xFFFF |
| 20 | 4 | seq | AUDIO 为音频序号（每会话从 0 递增）；控制包为各自计数 |
| 24 | 8 | timestampUs | AUDIO：源端采集时刻（源 MonotonicClock，us）；控制包：发送时刻（us） |

### 负载格式

| 类型 | 长度 | 字段（按顺序） |
|---|---|---|
| HELLO | 20B | deviceId[16] + localPort(u16) + preferredDelayMs(u16) |
| HELLO_ACK | 20B | assignedPeerId(u16) + delayMs(u16) + delayEpoch(u32) + audioFormat(u8) + frameDurationMs(u8) + bitrateKbps(u16) + transportPolicy(u8) + transportMode(u8) + multicastGroup(4B) + multicastPort(u16) |
| PING | 空 | — |
| PONG | 30B | echoT1(u64) + t2(u64) + t3(u64) + delayMs(u16) + delayEpoch(u32) |
| STATS | 18B | maxTransitMs(u16) + jitterMs(u16) + lateFrames(u16) + lossFrames(u16) + underruns(u16) + bufferedFrames(u16) + suggestedDelayMs(u16) + rttMs(u16) + multicastRxFrames(u16) |
| SET_DELAY | 6B | delayMs(u16) + delayEpoch(u32) |
| BEACON | 变长 | audioPort(u16) + nameLen(u8) + name(UTF-8 ≤32) |
| PROBE | 空 | — |
| MCAST_PROBE | 4B | probeSeq(u32)（包头 seq 与负载写同一递增序号） |
| MCAST_ACK | 4B | probeSeq(u32)（回显探测序号） |
| SET_TRANSPORT | 5B | transportMode(u8：0=UNICAST，1=MULTICAST) + epoch(u32) |

- **HELLO_ACK 字段语义**：
  - `audioFormat`：0=Opus、1=ADPCM、2=PCM；非无损档固定下发 0（Opus），若运行中回退 ADPCM 由 AUDIO 包 flags bit0 逐帧标记，接收端以 flags 为准；
  - `frameDurationMs`：5（无损 PCM）或 20（Opus/ADPCM），接收端仅接受 5，其余按 20 处理；
  - `bitrateKbps`：档位标称码率（1536/384/256/128）；
  - `transportPolicy`：0=自动（AUTO）、1=组播（MULTICAST）、2=单播（UNICAST）；`transportMode`：0=单播、1=组播（当前生效值）；策略/模式取值非法时整包解码失败；
  - `multicastGroup`：IPv4 按 a.b.c.d 字节顺序写入 4 字节（如 239.255.1.100 = EF FF 01 64），主机序 int 为 `0xEFFF0164`；`multicastPort` 固定 57421。策略为 UNICAST 时这两个字段填 0。
- **STATS 字段语义**：`rttMs` 为接收端最近测得的到源端 RTT（ms，未知填 0，跨窗口保持）；`multicastRxFrames` 为本 1 秒统计窗口内、组播模式下被抖动缓冲接受的音频帧数（窗口增量，结算后清零）；其余字段与版本 1 相同。
- **SET_TRANSPORT**：源端逐个单播下发给各接收端（控制面始终单播）；接收端忽略 epoch 小于本地值的过期指令，mode 非 0/1 时解码失败。
- **音频帧**：固定 48kHz / 立体声 / 16bit。
  - 无损档（flags bit1=1，bit0=0）：PCM 直通，每帧 5ms，负载固定 960 字节（整包 992 字节），忽略 `audioFormat` 协商值，约 1536kbps；
  - 高/标准/省流档（flags=0）：Opus 20ms 帧，码率按档位（384/256/128kbps）或回退后的实际码率；
  - ADPCM 兜底（flags bit0=1）：4:1 IMA ADPCM，20ms 帧，每帧 963 字节 = 3 字节状态头（predictor LE16 + index u8）+ 960 字节 nibble，384kbps，丢帧/重连后可独立重同步。
- **校验**：长度不足/超限（MAX_PACKET_BYTES=1500）、magic/version 不匹配、sessionId/peerId/dstId 不匹配一律丢弃并计数；所有变长负载与固定负载严格校验精确长度，所有长度字段做上界与溢出检查。接收端按源 IP 过滤（忽略端口，兼容中继/多网卡），严格校验 sessionId / peerId / dstId，并且只对抖动缓冲接受的帧更新活跃时间与统计。源端按槽位源 IP 校验 PING/STATS/MCAST_ACK，活跃槽位不允许其他 IP 以相同 deviceId 的 HELLO 顶替（超时后允许新 IP 重新加入）。
- 连接数量：不设固定上限（`SourceSession` 动态槽位表；peerId 1..65534 动态分配，3.5s 超时回收；协议 peerId 空间耗尽时拒绝新 HELLO）。
- 延迟字段 `delayMs` 为 u16，协议支持 150..3000ms。
- 源端槽位 3.5s 未收到 PING/STATS/MCAST_ACK 判定接收端离线并从扇出移除；接收端 2.5s 无源包进入重连。单播模式下 2.5s 无音频帧也会触发重连；组播策略（AUTO/手动组播）下缺音频由源端判定并回退单播，接收端不按音频超时重连（控制面超时仍重连），避免反复重握手重置回退计数。
- 重连：接收端每 300ms 重发 HELLO；HELLO_ACK 建立新会话（递增 `sessionGeneration`、重置时钟/缓冲/统计，按协商值重配帧时长相关参数并清理组播探测去重状态）；时钟未就绪时每 50ms 补发 PING，已连接 5s 时钟仍未就绪则自动重连；重连/停止时离开组播组。

## 组播传输（协议 v2）

### 组地址与通道

- 组播组地址由会话 ID 派生：`group = 239.255.X.Y`，其中 `X = 1 + (((sessionId ushr 8) and 0xFF) % 254)`、`Y = 1 + ((sessionId and 0xFF) % 254)`（基址 239.255.0.0 = `0xEFFF0000`，X/Y 恒在 1..254，避开 0/255）；端口固定 `AUDIO_PORT = 57421`；发送 TTL=1（仅本网段可达）。地址按四字节直接构造，避免 DNS 解析。
- **控制面始终单播**：HELLO / HELLO_ACK / PING / PONG / STATS / SET_DELAY / SET_TRANSPORT / MCAST_ACK 均按接收端地址单播（源端槽位记录的地址，来自 HELLO 的 localPort 或源 IP+源端口）；**MCAST_PROBE 与组播模式下的 AUDIO 走组播组**。AUDIO 包头 dstId 仍为广播标记 0xFFFF。
- 接收端在收到 HELLO_ACK 后：策略为 AUTO / MULTICAST 时立即加入组播组（用于接收 MCAST_PROBE 与组播音频），UNICAST 不加入；收到 SET_TRANSPORT 时按新方式 join/leave 组播组；重连或停止时离开组播组。`UdpPort` 使用 MulticastSocket 加入/离开组播组，加入时记录网络接口供离开复用。
- 源端 `UdpPort` 在 MULTICAST 且已配置组地址时每帧只向组播组发送一次；否则按 `activeTargets` 逐目标单播（组播地址未配置时自动退回单播扇出）。
- 接收端仅在当前 `transportMode == MULTICAST` 时，把被抖动缓冲接受的音频帧计入 STATS 的 `multicastRxFrames`（窗口增量）；单播模式下始终为 0。

### 源端传输状态机（`SourceSession`）

- **策略**（会话级不可变）：
  - `MULTICAST`（手动组播）：初始即 `transportMode = MULTICAST`，不发探测；与 AUTO 相同，在宽限期后连续两个 STATS 窗口零接收或持续明显丢包时回退单播（回退后不再切回）；
  - `UNICAST`（强制单播）：初始即 `UNICAST`，不探测、HELLO_ACK 中组地址/端口填 0，忽略 MCAST_ACK 的模式切换；
  - `AUTO`（自动，默认）：初始单播，按以下流程探测、切换与回退。
- **AUTO 首次探测**：首个接收端 HELLO 后进入探测阶段（`probing=true`，记录 `probeStartedUs`，清空各槽位确认/零窗口状态）；探测中若有新设备 HELLO 加入，重置 `probeStartedUs` 重新计时。探测阶段每 100ms 组播发送 `MCAST_PROBE`（`probeSeq` 与包头 seq 同步递增）：
  - 全部活跃槽位都通过 MCAST_ACK 确认后，立即切到 `MULTICAST`：`transportEpoch++`，逐个单播 `SET_TRANSPORT(MULTICAST, epoch)`，并开始 1s 周期探测；
  - 距 `probeStartedUs` 达 **800ms** 仍未全部确认 → 判定组播不可用：固定单播（`transportResolvedUnicast=true`），`transportEpoch++`，逐个单播 `SET_TRANSPORT(UNICAST, epoch)`；**本会话不再探测**。
- **AUTO 组播阶段**：每 1s 组播发送一次 `MCAST_PROBE`（用于让新加入的接收端确认组播可达）；接收端同一 `probeSeq` 只回一次 MCAST_ACK。新接收端 HELLO / 重新握手时重置该槽位的 `joinedAtUs`、`mcastConfirmed` 与零接收窗口计数。
- **组播异常回退（AUTO 与手动 MULTICAST）**：处理 STATS 时，若当前处于组播模式且距该接收端加入已超过 **1.5s 宽限期**（`MCAST_GRACE_US`）：
  - `multicastRxFrames > 0` → 标记该槽位确认并清零零窗口计数；本窗口 `lossFrames ≥ 3`（`MCAST_LOSS_FALLBACK_FRAMES`）则丢包窗口计数 +1，否则清零；
  - `multicastRxFrames == 0` → 丢包窗口计数清零、零窗口计数 +1；
  - 任一接收端连续 **2 个 STATS 窗口**（`MCAST_FALLBACK_WINDOWS`）零接收或持续明显丢包（≥3 帧/窗口）→ 回退单播：`transportMode = UNICAST`、`transportFallback = true`、`transportEpoch++`，逐个单播 `SET_TRANSPORT(UNICAST, epoch)`；**本会话不再切回组播**（`transportFallback` 同会话保持 true）。
- 切换/回退后旧 epoch 的 SET_TRANSPORT 被接收端忽略；控制面/探测包丢失由 1s 周期探测和持续 STATS 兜底，HELLO_ACK 始终携带当前 `transportMode`，新加入接收端可直接按当前模式工作。
- 发送端界面「传输方式」：强制单播→「单播」；组播生效→「组播 组地址:端口」；自动模式尚未切入组播→「单播（自动探测中）」；组播异常回退→「单播（自动回退）」。

## 编码与播放

- **音质档位**（`AudioQuality`，发送端会话级选择，默认 STANDARD）：
  - `LOSSLESS` 无损：PCM 直通，48kHz/16bit/立体声，帧时长 5ms，负载 960B（整包 992B），标称 1536kbps；
  - `HIGH` 高：Opus 384kbps，20ms；
  - `STANDARD` 标准：Opus 256kbps，20ms；
  - `LOW` 省流：Opus 128kbps，20ms。
- **采集时间戳**：`SystemAudioCapture` 读满整帧后使用样本时钟单调时间戳（首帧对齐墙钟，之后严格每帧 +20ms；与墙钟偏差超过 200ms 才重新对齐），避免采集线程读抖动造成相邻 20ms 帧时间戳重叠/回退；PCM 子帧在其基础上 `+i×5ms`，时间戳严格单调递增。
- **发送端编码**：
  - 采集队列容量：PCM 5ms 档 80 子帧（约 400ms，编码循环 1ms 喂入），其他档 16 帧（编码循环 2ms）；队满丢最旧并计 `captureDropped`；PCM 子帧按 5ms 间隔均匀喂入编码器（队列积压 ≥12 子帧约 60ms 时短暂追赶至 ≤4 帧后恢复节流），避免每 20ms 突发 4 个组播包；
  - 无损档创建 `RawPcmCodec`（不压缩、不缓存跨帧状态，输出队列上限 8 帧，丢弃计 `outputBacklogDropped`）；`SourcePipeline` 负责把每个 20ms 采集帧（3840B）拆成最多 4 个 960B 子帧，逐个 feed 并打时间戳 `captureTsUs + i * 5ms`，不足 960B 的残片不产出；
  - 其余档创建 `OpusEncoder`（期望帧长固定 20ms），码率尝试顺序 `requested → 256k（仅当低于请求时）→ 96k`：384k→[384,256,96]、256k→[256,96]、128k→[128,96]；每个候选先尝试高质量 VBR（complexity=10）配置，失败再尝试基础配置；全部候选失败则 `SourcePipeline` 释放并回退 `AdpcmAudioCodec`（384kbps）；
  - 运行中编码器异常释放重建一次，再失败切 ADPCM；界面显示的编码名/码率/帧时长取实际生效值（回退后显示实际码率，如 256/96/ADPCM 384）。
- **发送队列**：扇出队列容量 64 帧，满丢最旧并计 `droppedFrames`；UDP socket 收发缓冲 256KB 以吸收 5ms 档高包率与接收调度抖动；无活跃接收端时所有模式丢弃音频帧；单播时源端按 `activeTargets` 逐目标单播，组播模式只发一份；AUDIO 包 flags 按编码器实际类型标记（PCM→bit1，ADPCM→bit0，Opus→0）。
- **接收端时钟同步**：NTP 公式 `offset = ((t2 − t1) + (t3 − t4)) / 2`，仅接受 RTT ≤ 1000ms 样本（常态上限 200ms；启动阶段连续 2 次因 RTT 超限被拒且尚未就绪时放宽到 1000ms 完成粗同步），最近 7 个样本取中位数并一阶平滑，2 个有效样本即可调度，>150ms 异常跳变丢弃；有效样本会打断连续超限计数。
- **抖动缓冲**：容量与序号跳变上限按协商帧时长配置（`JitterBuffer.configure`，新会话时清空缓冲并重置序号高水位）：
  - `maxFrames = max(220, ceil(4000ms / 帧时长))`：20ms 档 220 帧（≈4.4s，覆盖 3000ms 最大延迟与抖动余量），5ms 档 800 帧（≈4s）；
  - `maxSeqJump = max(500, 10_000ms / 帧时长)`：20ms 档 500 帧，5ms 档 2000 帧；
  - 按 **seq 升序**排序（seq 为发送端递增的真实播放顺序；captureTs 仅用于播放排程，不作为排序键，避免采集时间戳抖动/重叠打乱顺序），同 seq 去重；拒绝越界/跳变异常序号，满则丢最旧（保新弃旧）；迟到容差 80ms；启动/重连执行快速对齐，快速对齐与 D 减小丢弃的过期帧只计 `expiredDrops` 不计迟到帧。
- **播放管线（`ReceiverPlayback`）**：5ms 档 2ms、20ms 档 4ms 循环，帧格式参数按 `receiver.frameDurationMs()` 派生（5ms 或 20ms，其他值回落 20ms；帧长变化时清空状态并重建播放器）：
  - 提前约 30ms 解码 → low-latency AudioTrack（USAGE_MEDIA、FLAG_LOW_LATENCY）；每轮可批量取出并提交多个到期帧（单轮最多 16 帧），避免 5ms 档 200 帧/秒受单帧/轮限制；
  - readyQueue 容量：20ms 档 8 帧、5ms 档 40 帧；提交节流：20ms 档 ≥15ms、5ms 档不节流（按到期时刻批量提交并由播放器队列深度限流）；播放器队列容量 20ms 档 4 帧、5ms 档 8 帧，背压阈值 20ms 档 2 帧、5ms 档 6 帧；欠载静音补帧提交间隔等于单帧时长（20ms/5ms），并按时间差补齐欠下的静音帧，静音帧大小随帧字节数（3840B/960B）；
  - ≥30ms 偏差时以 ±0.1% 连续相位线性重采样做漂移校正；欠载时略微放慢、播放队列积压时略微加快（双向 ±0.0002）；无帧可播时补静音并计欠载；解码输出/播放器队列/就绪队列/抖动缓冲溢出丢弃均计入迟到统计；「已播放帧」按实际提交播放器计数。
  - **统一丢包隐蔽（PCM / Opus / ADPCM 通用）**：从抖动缓冲取出的帧若与上一帧 seq 不连续，按缺口帧数（最多 8 帧）用 `PcmConceal` 生成隐蔽帧并插入 readyQueue，时间戳按 `frame.captureTsUs − missing × frameDurationUs + (i−1) × frameDurationUs` 回推：第 1 帧 ×1/4（16bit 样本算术右移 2 位）、第 2 帧 ×1/16（右移 4 位）、第 3–8 帧静音；超过 8 帧的缺口只补 8 帧（PCM 40ms / 20ms 档 160ms）。PCM 直通（flags bit1）仅跳过解码直接入 readyQueue；快速对齐/会话重置/帧长变化时清空连续性状态，避免补出虚假隐蔽帧。
- **看门狗**：AudioPlayer / OpusDecoder 异常自动重建（5s 内最多 2 次，超限退避 500ms 并报错）。

## 会话级自适应延迟

范围 150–3000ms，初值 160ms，**会话级统一**（源端决策，本机接管与所有接收端共用同一个 D）。

- 接收端每秒上报 STATS（1 秒窗口增量）：
  - `maxTransitMs`：本窗口 AUDIO 帧 `(到达本地时刻 − (captureTsUs − offset))` 的最大值；
  - `jitterMs`：相对窗口最小值的最大偏离；
  - `lateFrames` / `lossFrames` / `underruns` / `bufferedFrames` / `rttMs` / `multicastRxFrames`；
  - `suggestedDelayMs = clamp(maxTransitMs + 90, 150, 3000)`；若本窗口 `lateFrames > 0` 或 `underruns > 0`，取 `max(suggestedDelayMs, 当前 D + 40)`；否则若 `lossFrames ≥ 3`（成批丢包），取 `max(suggestedDelayMs, 当前 D + 20)`；最终再钳制到 150..3000。孤立少量丢包（<3 帧/窗口）不抬 D。
- 源端 `SourceSession` 每 1s 评估一次（`EVAL_INTERVAL_US`），聚合活跃接收端报告取最差：任一报告有迟到/欠载、成批丢包（≥3 帧）或建议值 > 当前 D 时使用当前 D 变更后的新鲜报告；否则要求全部活跃接收端都有新鲜报告，否则传空报告（仅重置慢降计时，不改 D）。
- 源端 `AdaptiveDelayController` 决策：
  - **快升**：`needed = max(suggested, 有迟到/欠载 ? D+40 : 窗口聚合 lossFrames≥3 ? D+20 : 0)`，`needed > D` 且距上次抬升 ≥1s → `newD = min(3000, min(needed, D+40))` 立即生效，epoch+1（每秒最多抬一次，从 160ms 升到 3000ms 最多约 71 秒）；被 1s 限流时保持 D 并重置慢降计时；
  - **两段式慢降**：所有接收端 `suggested ≤ max(150, D − 60)` 且迟到/欠载为 0、无成批丢包（阈值 3 帧）时开始计时（孤立零星丢包不阻断慢降）：
    - 首次（或任何打断后）连续干净满 **9 秒** → `newD = max(150, D − 20)`，epoch+1，进入连续慢降阶段；
    - 连续慢降阶段中保持干净，每 **3 秒** 再降 20ms，epoch+1；
    - 一旦出现脏/低/缺失报告或被快升打断，重置计时并要求重新连续 9 秒；到达 150ms 下限后也重新按 9 秒计时；
    - 从 3000ms 回落到 160ms 约需 7.2 分钟（首步 9 秒 + 后续 141 步 × 3 秒）。
  - 其余情况保持 D 不变。
- D 变化时源端向所有活跃接收端逐个单播 `SET_DELAY(delayMs, delayEpoch)`，同时 HELLO_ACK 与 PONG 都携带当前 D/epoch，丢包也能自动收敛；接收端仅接受 epoch ≥ 本地的更新；D 变化后接收端清空当前 STATS 窗口的事件计数，避免旧窗口事件继续抬高延迟。
- 接收端行为：D 增大时后续帧最多多等 40ms（可能一次短暂间隙，无爆音）；D 减小时丢弃已过期缓冲帧，不补播、不倒灌。

## 本机发声接管

- 会话启动并取得系统音频采集授权后自动启用，无开关。状态：等待媒体声… / 正在接管 / 已接管 / 无法接管或已恢复（ALARM_SILENT、CANNOT_MUTE、CAPTURE_SILENCED、FAILED 等）。
- 本机接管始终按采集侧 20ms 帧（3840B）调度，不受无损档网络侧 5ms 分包影响。
- 检测到媒体声（连续 3 帧 RMS 达阈值）后：初始化延迟播放器（闹钟流）、静音 STREAM_MUSIC、进入验证阶段；验证静音后系统内录仍有声（连续 3 帧非静音）则进入 ACTIVE，否则验证失败。
- 延迟播放时间轴：`captureTs + D − 输出延迟补偿`（与接收端一致）；待播队列 `MAX_PENDING_FRAMES = 200` 帧（覆盖 3000ms 最大延迟 + 1s 余量，避免大延迟时待播帧被挤出导致本机无声）；超过 60ms 迟到容差的帧丢弃。
- 验证失败重武装：最多 3 次，前两次 2s 冷却后回到等待媒体声，第 3 次终态 CAPTURE_SILENCED 并停止接管；失败路径回滚播放器并恢复媒体音量。
- 音量接管：前台拦截音量加/减键转调 STREAM_ALARM；后台监听 `VOLUME_CHANGED_ACTION` 换算媒体档位变化到闹钟档位并重新静音媒体流（含 ROM 静音清零档位保护）；调节音量不退出接管。
- `LocalAudioMute`：静音/恢复/遗留恢复共用进程级锁；先置进程内标记再持久化；恢复并清理持久化后再清标记；恢复失败保留持久化标记供下次启动/界面重建重试；静音失败无法确认时恢复原音量并清理标记。`MiniSyncApp` 启动时兜底恢复上次进程被杀遗留的媒体静音。

## 稳定性与系统集成

- 前台服务（发送端 `mediaProjection` 类型 / 接收端 `mediaPlayback` 类型）、持续通知（仅比较角色/状态文案/消息，变化才更新；提交失败保留旧 key 由 500ms updater 重试）、PARTIAL_WAKE_LOCK + WifiLock(HIGH_PERF) + MulticastLock；发现阶段单独持有 MulticastLock，退后台自动停止发现（主线程不 join，代际号丢弃旧回调）。
- 协议与各缓存队列全有界（丢旧 + 计数）；停止/异常释放全部资源；后台线程异常捕获计数不崩溃。
- 权限弹窗结果回传前 Activity 重建时通过实例状态保存待续启动标记。
- 发布包启用 R8 代码裁剪/混淆与资源收缩（见 `docs/DEVELOPMENT.md`）。

## 端口与网络要求

- 设备需连接同一 Wi-Fi / 热点；关闭路由器 AP 隔离与 VPN；发送端与所有接收端需为协议 v2（App 1.1.x），不兼容 1.0。
- 端口：音频/控制 UDP 57421（单播与组播组 239.255.X.Y 共用）；发现 UDP 57430。防火墙需放行，否则自动发现或连接失败。
- 自动发现依赖 UDP 广播；被阻断时可在发送端查看「本机 IP」，接收端手动输入 `IP`（默认 57421）或 `IP:端口`。
- 组播依赖路由器/AP 的组播（IGMP）支持；不支持、开启 AP 隔离/组播过滤或 IGMP Snooping 异常时，自动模式会回退单播，也可手动选择单播。
- 无损档约 1.54Mbps/接收端；多设备或无损档建议 5GHz Wi-Fi。
- 部分手机系统锁屏后会进入 Wi-Fi 挂起并停收组播（同 socket 单播仍可达）；此时组播回退单播约有 2–3 秒切换间隙，或直接使用单播模式。
- 明文 UDP，无加密/鉴权，仅限可信局域网使用。

## 轻量接收端（Android 5.1+，app-lite）

主端与轻量端共用 `core/` 的协议与同步算法；差异集中在与系统版本相关的播放、传输与服务层。

- **依赖与界面**：`minSdk=22`、`targetSdk=34`；纯原生 Activity + View + XML，不引入 AndroidX / Compose，仅依赖 Kotlin 标准库；R8 裁剪后正式包约 114 KB。
- **AudioTrack**：API 26+ 用 `AudioTrack.Builder` + `PERFORMANCE_MODE_LOW_LATENCY`；API 22–25 用 API 21 引入的 `AudioTrack(AudioAttributes, AudioFormat, bufferSize, MODE_STREAM, 0)` 构造，不调用旧系统没有的 Builder / 性能模式方法；`getBufferSizeInFrames()` 是 API 23+，仅在 `SDK_INT >= 23` 时查询，API 22 用请求缓冲字节数换算采样帧。
- **系统输出延迟测量与补偿（旧机对齐的关键）**：
  - 语义与 `AudioManager.PROPERTY_OUTPUT_LATENCY` 一致（`afLatency`，不含应用层排队），补偿上限 500ms；
  - `AudioPlayer.queryOutputLatencyMs(context)` 先读该属性；缺失或为 0 时（Android 5.1 模拟器实测为 0），API 28 以下反射隐藏方法 `AudioManager.getOutputLatency(STREAM_MUSIC)`；仍不可得时反射隐藏 `AudioTrack.getLatency()` 减去缓冲时长估算基础延迟，并以缓冲时长兜底（`OutputLatencyPolicy.legacyFallbackMs`）；
  - 播放排程每 tick 刷新实测值并上报 `ReceiverSession.noteSinkLatencyUs`；当会话延迟 D 仍小于实测输出延迟时，有效补偿取 `min(实测, D − 30ms)`，避免整批帧被判迟到丢弃，D 抬升到位后自动使用完整补偿。
  - **计入建议延迟下限**：`ReceiverStats.endWindow(delayMs, sinkLatencyMs)` 在 `sinkLatencyMs > 0` 时取 `max(suggested, maxTransit + min(sink,500) + 40)`（40ms = 30ms 解码提前量 + 10ms 调度余量）。该开关由 `ReceiverSession` 构造参数 `reportSinkLatencyInStats` 控制：**主端默认关闭**（保持既有行为），**轻量端开启**。否则发送端会把 D 降到低于旧机物理输出延迟，导致旧机始终慢于其他接收端。
- **Opus 解码**：API 29+ 用 AOPUS 统一 CSD（`csd-0` = AOPUSHDR/OpusHead(预跳 312)/AOPUSDLY(6.5ms)/AOPUSPRL(80ms)）+ `KEY_ENCODER_DELAY`，输出 PTS 取 MediaCodec 继承的输入时间戳；API 22–28 的 `OMX.google.opus.decoder` 用标准三件套 CSD（`csd-0` = 纯 OpusHead 且 pre-skip 置 0，`csd-1`/`csd-2` = 8 字节小端 0，配置失败回退仅 `csd-0`），旧解码器 PTS 行为因 ROM 而异，改用输入时间戳 FIFO 与输出帧一一映射。
- **高版本 API 隔离**：`app-lite/compat/ApiCompat.kt` 中 `Api26`（通知渠道、`startForegroundService`）、`Api29`（前台服务类型 `MEDIA_PLAYBACK`）、`Api33`（`POST_NOTIFICATIONS` 运行时权限）各自独立，旧系统运行路径不会加载这些类。
- **网络接口**：不使用 API 23+ 的 `ConnectivityManager.activeNetwork`；改用 `DatagramSocket.connect(target)` 查看到源地址的路由出口 IPv4 并匹配 `NetworkInterface`，失败时按接口名前缀评分回退；组播用 `MulticastSocket.joinGroup(SocketAddress, NetworkInterface)` 兼容旧系统。
- **前台服务与通知**：API 26+ 用 `startForegroundService` + 通知渠道，API 22 用 `startService` + 无渠道 `Notification.Builder`；`PendingIntent.FLAG_IMMUTABLE` 仅 API 23+ 追加；会话期间持有 `PARTIAL_WAKE_LOCK`、`WIFI_MODE_FULL_HIGH_PERF`、`MulticastLock`，停止时释放。
- **只做接收**：不含系统内录、本机发声接管与发送端角色；`app-lite` 的 `ReceiverEngine` 构造 `ReceiverSession` 时打开 `reportSinkLatencyInStats`。

## 真机验收清单

- 发送端 + 1 接收端：接管后两端同时出声，听感无明显回声/错位；音量加/减（前台与后台音乐 App 前台）只改变音量、不退出接管；停止会话恢复媒体音量。
- 音质档位：分别验证无损（PCM 5ms，约 1.54Mbps）、高 384k、标准 256k、省流 128k 的听感、界面「编码/码率」与实际带宽；验证 Opus 不支持时自动降级（384→256→96→ADPCM）界面显示实际值。
- 组播：确认路由器/AP 支持组播时自动模式切入「组播 239.255.x.y:57421」、接收端正常播放且发送端只发一份；人为关闭/过滤组播确认首次探测超时固定单播与组播中途零接收/持续丢包回退「单播（自动回退）」均出声正常且同会话不再切回；验证手动「组播」在零接收/明显丢包/锁屏停收组播时自动回退单播，手动「单播」始终单播。
- 1 源 + 2/3 接收端：多端同步，稳态调度偏差 ≤ 20ms（UI 指标）；再逐步增加连接数（如 8–16 台）观察是否出现卡顿、延迟抬升或丢帧；接收端列表的 RTT/丢帧/迟到/缓冲/组播状态与实际一致。
- 弱网/抖动：人为制造 Wi-Fi 干扰或距离，观察 D 自动抬升与回落（首步 9s、之后每 3s −20ms），音频不中断或快速恢复；高抖动下确认 D 可超过 500ms 直至 3000ms 上限，且源端本机接管仍正常出声。
- PCM 丢包隐蔽：无损档人为丢包，确认短时丢包有衰减过渡、无严重爆音，长丢包后能恢复同步。
- 稳定性：连续播放 30 分钟无崩溃、无持续卡顿；锁屏/切后台正常（单播持续播放；组播锁屏停收时自动回退单播）；接收端断 Wi-Fi 后 3 秒内重连并重新加入组播组；源端重启后接收端自动恢复；停止/重开多次不泄漏不静音残留。

## 非目标与参考

- 不做蓝牙/BLE、iOS、多发送端、接收端分组、录音/导出、加密与鉴权、旧版 App（1.0）协议兼容；不引入 native/JNI 库。
- 设计思路参考 Snapcast（固定延迟 + 源端时间戳 + 客户端时钟同步），未复制其 GPL 源码。
- 使用 AndroidX / Jetpack Compose（Apache-2.0）与 Android 平台能力（MediaCodec、AudioTrack、AudioPlaybackCapture、MulticastSocket）。
