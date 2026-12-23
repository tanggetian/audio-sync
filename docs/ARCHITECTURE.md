# 架构与协议说明（audio-sync-L）

> 面向用户的使用说明见根目录 `README.md`；版本历史见 `CHANGELOG.md`。
> 本应用是「音频同步（Audio Sync）」协议 v2 的**仅接收**轻量实现，目标运行环境为 Android 5.1（API 22）及以上。

## 模块结构

- `core/`：协议 v2（`Protocol.kt`）、发现编解码（`Discovery.kt`）、接收端会话状态机（`ReceiverSession.kt`）、传输枚举、单调时钟、日志门面、序号缺口检测。
- `sync/`：时钟同步（`ClockSync`）、抖动缓冲（`JitterBuffer`）、播放时间轴（`PlaybackTimeline`）、漂移调度（`PlaybackScheduler`）、流式重采样（`StreamResampler`）、统计与建议延迟（`ReceiverStats`）。
- `codec/`：Opus CSD 构造（`OpusHeaders`）、MediaCodec Opus 解码（`OpusDecoder`）、IMA ADPCM 解码（`AdpcmDecoder`）。
- `playback/`：`AudioPlayer`（AudioTrack 封装与变速输出）、`ReceiverPlayback`（解码/调度/隐蔽/看门狗）、`PcmConceal`、`OutputLatencyPolicy`（输出延迟上限与旧系统回退估算）。
- `transport/`：`UdpPort`（仅接收端所需的收包 + 控制包发送 + 组播加入/离开）、`DiscoveryPort`、`DiscoveryManager`。
- `receiver/`：`ReceiverEngine`（Android 侧编排）、`ReceiverStatus`、`ReceiverRuntime`（进程内状态总线）。
- `service/`：`ReceiverService` 前台服务（唤醒 / Wi-Fi / 组播锁、常驻通知与停止动作）。
- `compat/`：`Api26` / `Api29` / `Api33` 高版本 API 隔离对象。
- 根包：`MainActivity`（纯原生 View 界面）、`SynclApp`（安装日志后端）。
- `app/src/test/`：纯 JVM 单元测试（13 个测试类、113 项）。

## 协议概要（版本 2，兼容「音频同步」1.1.x）

所有整数小端序。包头固定 32 字节：

| 偏移 | 长度 | 字段 | 说明 |
|---|---|---|---|
| 0 | 4 | magic | `0x4D534E43`（"MSNC"） |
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

- **HELLO_ACK 语义**：`audioFormat` 0=Opus、1=ADPCM、2=PCM（非无损档固定 0，运行中回退 ADPCM 由 AUDIO flags bit0 逐帧标记）；`frameDurationMs` 仅接受 5，其余按 20；`transportPolicy` 0=自动、1=组播、2=单播，`transportMode` 0=单播、1=组播，非法值整包丢弃；`multicastGroup` 按 IPv4 字节顺序写入（如 239.255.1.100 = `EF FF 01 64`）。
- **音频帧**：固定 48kHz / 立体声 / 16bit。
  - 无损档（flags bit1=1）：PCM 直通，5ms 帧，负载 960 字节（整包 992 字节），约 1536kbps；
  - Opus（flags=0）：20ms 帧，码率按发送端档位（128/256/384kbps）；
  - ADPCM 兜底（flags bit0=1）：4:1 IMA ADPCM，20ms 帧，负载 963 字节 = 3 字节状态头（predictor LE16 + index u8）+ 960 字节 nibble，384kbps，可独立重同步。
- **校验**：长度不足/超限（`MAX_PACKET_BYTES=1500`）、magic/version 不匹配、sessionId/peerId/dstId 不匹配一律丢弃；接收端按源 IP 过滤（忽略端口），严格校验 sessionId / peerId / dstId。
- **端口**：音频/控制 UDP 57421；自动发现 UDP 57430。

### 组播控制

- 组播组地址由发送端会话派生：`239.255.X.Y`，端口固定 57421，TTL=1；控制面（HELLO/PING/PONG/STATS/SET_DELAY/SET_TRANSPORT/MCAST_ACK）始终单播。
- 收到 HELLO_ACK 后：策略为 AUTO / MULTICAST 时加入组播组，UNICAST 不加入；收到 `SET_TRANSPORT` 时按新方式加入/离开组播组（忽略更小 epoch）；重连或停止时离开组播组。
- 组播模式下收到 `MCAST_PROBE` 时单播回复 `MCAST_ACK`（同一 probeSeq 只回一次）；仅当前模式为 MULTICAST 时把被抖动缓冲接受的音频帧计入 STATS 的 `multicastRxFrames`。
- 发送端负责探测、组播切换与异常回退；本应用只需跟随指令并正确汇报统计。

## 接收端实现

### 会话状态机（`ReceiverSession`）

- 连接中每 300ms 重发 HELLO；收到合法 HELLO_ACK 建立会话并立即 PING；时钟未就绪时每 50ms 补 PING，已就绪后每 1s PING；每 1s 上报 STATS。
- 2.5s 无源端合法包（单播模式下同时检查无音频帧）进入重连；已连接 5s 时钟仍未就绪也重连；重连清理时钟/缓冲/统计并重新 HELLO。
- 仅接受来自源 IP 的包；新会话重置时钟、抖动缓冲、统计与延迟，并递增 `sessionGeneration` 供播放层整体重置。

### 时钟同步（`ClockSync`）

- NTP 四时间戳：`offset = ((t2 − t1) + (t3 − t4)) / 2`，`RTT = (t4 − t1) − (t3 − t2)`；仅接受 RTT ≥ 0 且 ≤ 200ms 样本（启动未就绪连续 2 次超限后放宽到 1s 完成粗同步）。
- 最近 7 个样本取中位数，与当前估计做一阶平滑（新值权重 1/4）；2 个有效样本即可调度；已就绪后与当前估计和上一位中位数偏差都 >150ms 的跳变样本丢弃。

### 抖动缓冲与延迟

- 按 seq 升序插入、同 seq 去重；容量与序号跳变上限按帧时长配置（20ms 档 220 帧/500，5ms 档 800 帧/2000）；满则丢最旧。
- 延迟 D 范围 150–3000ms，初值 160ms，由发送端统一下发；`SET_DELAY` / PONG / HELLO_ACK 携带 D/epoch，忽略旧 epoch；D 减小时丢弃已过期帧（不计迟到），D 增大时短暂抑制欠载统计。
- 每秒 STATS：基础 `suggestedDelayMs = clamp(maxTransitMs + 90, 150, 3000)`；若接收端报告了输出端总延迟 `sinkLatencyMs`（>0），再取 `max(suggested, maxTransitMs + min(sinkLatencyMs, 500) + 40)` 作为旧机/高输出延迟设备的下限（40ms = 30ms 解码提前量 + 10ms 调度余量；`sinkLatencyMs ≤ 50ms` 时基础公式已覆盖，行为与原项目一致）；本窗口有迟到/欠载取 `max(suggested, D+40)`，否则成批丢包（≥3 帧）取 `max(suggested, D+20)`；发送端据此抬升/回落 D。这样旧机的物理输出延迟会被计入 D，避免发送端把 D 降到低于旧机输出延迟而使其始终慢于其他接收端。

### 播放管线（`ReceiverPlayback` + `AudioPlayer`）

- 循环周期：5ms 档 2ms、20ms 档 4ms；在理想播放时刻前 30ms 从抖动缓冲取帧解码，到期（或提前扣除输出延迟后）提交 AudioTrack。
- 理想播放时刻 = `captureTsUs − offsetUs + D − 输出延迟补偿`；超过理想时刻 80ms 的帧丢弃并计迟到；统一丢包隐蔽：按 seq 缺口最多补 8 帧（×1/4、×1/16、之后静音）。
- `PlaybackScheduler` 以 ±0.1% 连续相位重采样校正漂移（`StreamResampler` 按声道线性插值、跨帧保持相位）；欠载时略微放慢、积压时略微加快。
- 队列容量：20ms 档 ready 8 帧 / 播放队列 4 帧 / 背压阈值 2 帧；5ms 档 40 / 8 / 6 帧；解码/播放器看门狗 5s 内最多重建 2 次，超限退避 500ms 并上报错误。

## Android 5.1（API 22）适配

- **UI 与依赖**：`minSdk=22`、`targetSdk=34`、`compileSdk=34`；纯原生 `Activity` + View + XML，不引入 AndroidX / Compose，仅依赖 Kotlin 标准库；正式包 R8 裁剪后约 114 KB。
- **AudioTrack**：
  - API 26+：`AudioTrack.Builder` + `PERFORMANCE_MODE_LOW_LATENCY`（隔离在 `AudioPlayer.Api26AudioTrack`）；
  - API 22–25：使用 API 21 引入的 `AudioTrack(AudioAttributes, AudioFormat, bufferSize, MODE_STREAM, 0)` 构造，不调用旧系统没有的 Builder / 性能模式方法；
  - `getBufferSizeInFrames()` 是 API 23+，仅在 `SDK_INT >= 23` 时查询；API 22 用请求缓冲字节数换算采样帧（回退估算缓冲时长）；缓冲大小取 `max(目标帧数, getMinBufferSize)`。
  - **系统基础输出延迟测量与补偿（v0.1.1 修复旧机延迟关键）**：
    - 语义与 `AudioManager.PROPERTY_OUTPUT_LATENCY` 一致（系统/硬件输出延迟 `afLatency`，不含应用层排队）；补偿上限由原 60ms 放宽至 **500ms**；
    - `AudioPlayer.queryOutputLatencyMs(context)`：先读 `AudioManager.getProperty("android.media.property.OUTPUT_LATENCY")`；若缺失或为 0（Android 5.1 模拟器实测该属性为 0），API 28 以下再反射隐藏方法 `AudioManager.getOutputLatency(STREAM_MUSIC)`（底层同样取 `afLatency`，模拟器实测 20ms）；
    - 播放后 `AudioPlayer.measureOutputLatencyMs` 在 API 22–27 且基础延迟仍不可得时，反射隐藏 `AudioTrack.getLatency()`（AOSP = `afLatency` + AudioTrack 缓冲容量时长），减去缓冲时长估算基础延迟；仍失败则以缓冲时长兜底（`OutputLatencyPolicy.legacyFallbackMs`）；API 28+ 隐藏 API 受限，只使用基础延迟；
    - 播放排程：`ReceiverPlayback` 每秒从 `AudioPlayer.outputLatencyMs()` 刷新并上报 `ReceiverSession.noteSinkLatencyUs`（用于建议延迟下限），本 tick 有效补偿取 `min(实测基础延迟, D − 30ms)`——D 尚在抬升或小于旧机输出延迟时先限制补偿量，避免排程提交时刻早于采集时间导致整批帧被判迟到丢弃；D 被发送端抬升到位后自动使用完整输出延迟补偿；
    - 为什么计入建议延迟：旧机基础延迟可能高于发送端初始 D=160ms 或高于发送端慢降下限，若不把输出延迟上报到 `suggestedDelayMs` 下限，发送端会把 D 降回 150ms 左右，旧机物理输出延迟无法被补偿而始终慢于其他接收端；新下限为 `maxTransit + 基础输出延迟 + 40ms`（基础延迟 ≤ 50ms 时保持原 `maxTransit+90` 行为）；
    - 单测覆盖：`OutputLatencyPolicyTest`（夹取/回退估算/缓冲帧换算）、`ReceiverStatsTest.highSinkLatency_raisesSuggestedDelayFloor`、`ReceiverSessionTest.statsSuggestedDelay_includesMeasuredOutputLatency`。
- **Opus 解码（`OpusDecoder` + `OpusHeaders`）**：
  - API 29+：沿用「音频同步」验证过的 AOPUS 统一 CSD（`csd-0` = AOPUSHDR/OpusHead(预跳 312)/AOPUSDLY(6.5ms)/AOPUSPRL(80ms)）+ `KEY_ENCODER_DELAY`，输出 PTS 取 MediaCodec 继承的输入采集时间戳，0 字节输出忽略。
  - API 22–28：旧系统 `OMX.google.opus.decoder` 使用标准 CSD——`csd-0` = 纯 OpusHead（pre-skip 置 0）、`csd-1`/`csd-2` = 8 字节小端 0；若配置失败回退仅 `csd-0`。旧解码器输出 PTS 行为因 ROM 而异，输入时间戳用 FIFO 与输出帧一一映射（每个 20ms 裸 Opus 包输出一帧 3840 字节 PCM），不依赖旧 PTS 实现；零字节输出不消耗 FIFO。
  - CDD 要求：Android 5.0+ 具备音频输出的设备必须提供 Opus 解码器；少数裁剪 ROM 若缺失，解码器初始化失败会通过界面错误提示。
- **高版本 API 隔离（`compat/ApiCompat.kt`）**：`Api26`（通知渠道、带渠道通知构建、`startForegroundService`）、`Api29`（带 `FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK` 的 `startForeground`）、`Api33`（`POST_NOTIFICATIONS` 运行时权限）均为独立对象，旧系统运行路径不会加载；配合 Lint `@TargetApi` 标注，避免旧 ART 类校验解析不存在的新 API。
- **前台服务与通知**：API 26+ 使用 `startForegroundService` 与通知渠道；API 22 使用 `startService` 与 `Notification.Builder(this)`（无渠道）；`PendingIntent.FLAG_IMMUTABLE` 仅 API 23+ 追加；`stopForeground(true)` 兼容全版本；通知栏「停止」动作走 `ACTION_STOP` 命令。
- **网络接口**：不使用 API 23+ 的 `ConnectivityManager.activeNetwork`；改为 `DatagramSocket.connect(target)` 查看到源地址的路由出口 IPv4 并匹配 `NetworkInterface`，失败时回退按接口名前缀评分的局域网接口；`MulticastSocket.joinGroup(SocketAddress, NetworkInterface)` 兼容旧系统。
- **权限与锁**：仅申请网络、Wi‑Fi 组播、唤醒锁与前台服务/通知权限；不申请录音/存储/定位。会话期间持有 `PARTIAL_WAKE_LOCK`、`WIFI_MODE_FULL_HIGH_PERF`、`MulticastLock`，停止时释放。
- **线程模型**：Service 主线程仅做 `startForeground`/通知/`stopSelf`；启停、DNS 解析、系统锁与引擎操作在单线程 `ReceiverServiceWorker` 串行；接收引擎控制线程每 20ms tick 并每 200ms 发布状态；UDP 收包、播放调度、AudioTrack 写线程各自独立；状态通过 `@Volatile ReceiverRuntime.status` 发布。

## 测试与验证

- **纯 JVM 单元测试**：13 个测试类、113 项，覆盖协议编解码、发现、时钟同步、抖动缓冲、播放时间轴/调度、重采样、统计与建议延迟、输出延迟策略、ADPCM 解码、丢包隐蔽、Opus CSD 头、接收会话状态机与真实 UDP 回环（假源端握手 → 时钟同步 → 音频入缓冲 → 取出）。
- **Android 5.1（API 22）模拟器冒烟**：
  - debug 与 release 包均可安装运行，主界面在 1080×1920 屏幕上显示正常，状态卡、地址输入、自动发现与信息区完整；
  - 使用宿主机假源端（协议 v2，Ogg/Opus 解出的 20ms 裸帧）经 10.0.2.2→57421 完成 HELLO/HELLO_ACK、PING/PONG、AUDIO、STATS、SET_DELAY 与断流重连；
  - 日志确认 `OpusDecoder: Opus 解码器就绪（标准 CSD）`、`AudioPlayer: AudioTrack 就绪`、`ClockSync` 样本正常；界面显示「已连接 · 同步中」、`Opus · 256 kbps · 20 ms`、`单播（策略：自动）`，收帧/播帧持续增长且无崩溃；
  - 输出延迟实测（v0.1.1）：Android 5.1 模拟器上 `AudioManager.OUTPUT_LATENCY` 属性返回 0ms（旧版因此完全没有输出延迟补偿），回退隐藏 `AudioManager.getOutputLatency(STREAM_MUSIC)` 得 20ms 基础延迟；隐藏 `AudioTrack.getLatency()` 得 89ms（含约 47ms AudioTrack 缓冲）；v0.1.1 采用 20ms 基础延迟补偿，并在 D 不足时限制有效补偿防止整批帧被判迟到；
  - 模拟器音频输出时钟不稳定（AudioFlinger 输出 44.1kHz 重采样及宿主音频后端间歇阻塞导致 `lateFrames` 偏高、D 被抬升），因此**真机听感、同步误差与长时间稳定性仍需真机复验**；协议、解码与播放提交链路已在模拟器上确认工作。

## 真机验收清单（建议）

- 发送端（音频同步 1.1.x）+ 本应用：自动发现与手动 IP 两种方式均能连接并出声；状态、编码、传输方式与实际一致。
- 分别验证 4 档音质（无损 PCM / 高 384k / 标准 256k / 省流 128k）与 Opus 不可用时的 ADPCM 兜底显示与听感。
- 组播：发送端自动模式切到组播后，本应用显示组播地址并正常播放；发送端回退单播后自动跟随；手动单播/组播均正常。
- 同步与延迟：多台接收端（含本应用）同时出声，听感无明显错位；弱网下 D 抬升与恢复；界面迟到/丢帧/欠载统计合理。
- 熄屏/锁屏/切后台持续播放（单播）；停止后通知消失、锁释放；断 Wi‑Fi 后 3 秒内自动重连；发送端重启后自动恢复。
- Android 13/14 通知权限允许/拒绝两种路径、前台服务类型与通知栏停止动作。

## 非目标与参考

- 不做发送端、系统内录/本机接管、蓝牙、iOS、多发送端、加密鉴权、旧版 1.0 协议兼容；不引入 native/JNI 库。
- 协议与接收端同步算法来自「音频同步」项目（GPLv3）；遵循 GPL-3.0-only 许可。
