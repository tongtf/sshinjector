# VPN / 数据面测试覆盖计划 (2026-12-23)

> 范围: `cn.srv0.sshinjector.vpn` (服务与编排外壳)、`domain.usecase` 的 `VpnController` 家族、以及
> 数据面 `domain.vpn` 的 `Tcp*` / `Socks5*` / `Dns*` / `TunWriter` / `PacketProcessor` 剩余缺口。
> 只做规划与盘点, 不改源码/测试/脚本。
>
> **已锁定约束**: 不再拆文件, 不新建 Manager/Utils 层; 不引入 Robolectric 或新测试框架
> (见 `2026-12-23-integration-harness-plan.md` §2); 每个新增用例必须**确定性** -- 用假件/闩锁/
> test dispatcher, 有界等待, 不用 `Thread.sleep` 赌时序。

## 0. 现状数字 (本地 JaCoCo, `app/build/reports/coverage/test/debug/report.xml`)

| 范围 | 行覆盖 | 分母 | 下限 (`coverage-baseline.json`) | 结论 |
|---|---|---|---|---|
| overall | **32.64%** (8252/25282) | 25282 | -- | 基线 |
| `cn.srv0.sshinjector.vpn` | **0.59%** (6/1016) | 1016 | 无 | 唯一几乎全裸的关键包 |
| `cn.srv0.sshinjector.domain.usecase` | **32.10%** (450/1402) | 1402 | 无 | `VpnController` 本体 75%, 协作者大多 < 40% |
| `cn.srv0.sshinjector.domain.vpn` | 80.52% (4585/5694) | 5694 | 0.70 | 达标, 但 `TcpHandshake`/`Socks5Relay`/`Socks5TargetConnector` 仍低 |

零覆盖或近零覆盖的主源文件 (行: 已覆盖/总行):

- `vpn/`: `SshVpnService` 0/290、`VpnNetworkMonitor` 0/149、`VpnHealthProbeRunner` 0/129、
  `VpnObservers` 0/124、`VpnInterfaceFactory` 0/112、`VpnNotificationController` 0/86、
  `VpnReconnectScheduler` 0/68、`BootReceiver` 0/34。`vpn/SessionLock.kt` 的纯函数由
  `vpn/SshVpnServiceLockTest` 覆盖 (该包唯一覆盖率来源)。
- `domain/usecase/`: `VpnRoutePlanner` 0/81、`VpnTunIo` 1.9% (4/212)、`VpnExitCoordinator` 12%、
  `VpnResourceController` 12.3%、`VpnSessionLifecycle` 32.9%、`VpnStatsPublisher` 40.5%。
- `domain/vpn/`: `AppCategoryClassifier` 0/42、`DnsSystemResolver` 40.5%、`Socks5TargetConnector` 52.9%、
  `TcpDiagnostics` 53.4%、`TcpHandshake` 57.0%、`Socks5Relay` 58.2%、`TcpUplink` 65.0%、
  `TcpSocksHandshake` 65.8%、`TcpPacketBuilder` 77.7%、`DnsQueryPipeline` 78.3%。

## 1. 现有测试清单 (按区域)

| 区域 | 已有测试文件 | 已锁住的不变量 |
|---|---|---|
| `Tcp*` | `TcpWindowGateTest` (15) | 回程窗口闸门零窗口阻塞/ACK 唤醒; WS 回显 shift 3 与 255 clamp; 畸形 SYN 选项不挂 packetLoop; `close` 解锁闸门; IPv6 段 ≤ MTU; 批量写失败关连接; dataOffset 畸形先丢; 乱序 gap 仍转发; `pendingReturn` FIFO 不越队; 溢出必须计数; 假 IP 最后一条并发连接才释放; 宽限期内 acquire 取消摘除; 分类许可 establish/release; 会话 MTU 决定 MSS |
| | `TcpCloseBannerTest` (8) | SYN-ACK 先于 banner; 浏览器 FIN 无 RST 且释放五元组; 远端 clean EOF → FIN; direct-relay 路径同样 FIN; `LOCAL_ABORT` → RST; `SESSION_LOST` → RST + 独立计数; SYN-ACK 写失败保留 banner 等重传; rep 拒绝发 RST 且可重建 |
| | `TcpEstablishedGuardTest` (4) | `markEstablished` 唯一入口: 已 Closed → false + 关掉新通道 + 不 acquire; 新连接 → Established + acquire; 真实 IP 不记账; close 后 establish 拒绝 |
| | `TcpPacketBuilderTest` (12) | `seqIsOlder` RFC1982; WS 解析/clamp/截断; `browserAckNumber` 含 payload+FIN; SYN-ACK 重传复用 ISN; 无 WS 只发 MSS; IPv6 地址交换; 纯 ACK/关闭包共享 ack; 回程 payload 切片; `synAckWritten` 只在写成功后置位 |
| | `TcpExitSelectionTest` (6) | 规则命中附加出口; 不健康/饱和时 failover 回主出口; failover 关闭时拒绝或一次重试 |
| | `TcpSocksHandshakeTest` (10) | CONNECT 请求帧 v4/v6/domain golden、端口边界、atyp 优先级 |
| | `TcpUplinkFlushTest` (5) | 部分写只记已写字节; 写失败关连接; 新数据不得越过排队旧数据; 排空中新数据让路 |
| | `TcpBypassTest` (2) / `TcpDomainStatsTest` (4) / `MultiExitCallbackTest` (1) | bypass 矩阵; 关连接恰好一条统计 + uid 归属; 每连接只摘自己的出口回调 |
| `VpnController` 家族 | `VpnControllerLifecycleTest` (5) | `disconnect`/`forceReset` 共用 teardown 顺序; 单步失败继续; connect 失败完整清理; 重复连接守卫 |
| | `VpnControllerTest` (6) | 纯谓词 `computeShouldBypassTcp` / `isFakeIp` / `fakeIpOrNull` |
| | `VpnPacketRoutingTest` (20) | `extract*` 偏移/截断/非零起点; `isSystemDnsQuery`; `shouldBypassVpnRaw` 与 `CidrRoute.matches` 等价 |
| | `SessionTeardownTest` (5) + `SessionTeardownWiringTest` (2) | teardown 顺序/异常/取消; 两条路径都接线 |
| | `SystemDnsOrderingTest` (5) | `PhysicalNetworkSelector`: 排除 VPN、active 优先、VALIDATED 优先、去重、v4 先于 v6 |
| `Socks5*` | `Socks5BackpressureTest` (2, 根包) | Channel 出向背压不丢不乱序; 单槽按序补充; trySend 失败与槽发布同锁 |
| | `Socks5HandshakeTest` (36) | 握手/认证/请求逐字节分片、超时与错误应答、流水线预读、应答写出路径 |
| | `Socks5AuthTest` / `Socks5ClientReadTest` / `Socks5ConnectWindowTest` / `Socks5EofFlushTest` / `Socks5RelayExitTest` / `Socks5ReplyRaceTest` / `Socks5TrafficTotalsTest` | 真 loopback 代理端到端; 非阻塞分片; Connecting 窗口的上行纪律; EOF 前排空回程; `SESSION_LOST` 恰好一次; OP_WRITE 竞态; 双向字节合计 |
| `Dns*` | `DnsInterceptorTest` (27, 根包) | 假 IP 分配/自愈/无符号 clamp/并发不重号/宽限期/真实 IP 不逐出假 IP; 会话代际丢弃; 只缓存成功答案; 查询 ID 回绕; 有界应答队列; 屏蔽应答; AAAA/非 A-AAAA 分支; `resolveLocally` 绝对名与 TUN 上游排除 |
| | `DnsCacheTest` / `DnsMapLimitsTest` / `DnsOnResponseTest` / `DnsResponseQueueTest` / `DnsAbsoluteNameTest` / `DnsTransportPolicyTest` / `DnsModeSwitchTest` | 缓存键/标签/淘汰; 表容量重建; 应答校验与去重; 队列 FIFO/有界/代际; 绝对名; 模式映射 |
| `TunWriter` / `PacketProcessor` | `TunWriterTest` (13) | 顺序、满队列丢控制包但不阻塞数据、入队超时计失败、批量部分成功计数、流异常结算、close 排空/释放 |
| | `PacketProcessorTest` (4) | 连接 key 确定性/端口/IP 区分; 畸形 DNS 只计一次错误 |

## 2. 可测性接缝

### 2.1 已可用 (无需改动)

- **拆分后的同包协作者**: `TcpHandshake` / `TcpDownlink` / `TcpUplink` / `TcpFakeIpLease` /
  `TcpDiagnostics` / `Socks5Handshake` / `Socks5Relay` / `Socks5TargetConnector` 都是 `internal` 顶层扩展,
  `Socks5Connection` 是 `internal class` -- 同包测试可直接构造并调用。
- **`TunSink` 假件**: `TunSink` 接口 + `tunSinkOf { }` (`domain/vpn/TunSink.kt`); `TcpStateMachine` 用
  `tunWriterProvider: () -> TunSink?` 注入。
- **`TunnelChannel` / `SshChannelFactory` 假件**: `FakeTunnelFixtures.kt` 的 `FakeSocksServer`
  (真 loopback SOCKS5, 带 `stallConnectReply` 等闸门) 与 `FakeSocksPlugin` (可注入 tun/EOF 回调);
  `Socks5AuthTest:280`、`Socks5TrafficTotalsTest:162`、`TcpPacketBuilderTest:350`、`TcpWindowGateTest:912`
  各有一份 `FakeTunnelChannel`。
- **`SshIoDispatcher`**: `isSaturated()` 是 `open`, 测试可子类化返回 true; 也可直接用真实例 (daemon 线程)。
- **可注入时钟/参数**: `ConnectivityAppUidResolver` 的 `nowMs`/`DisableWindow`; `sweepPendingFakeIpRelease(now)`;
  `TunWriter(queueWaitTimeoutMs, settleTimeoutMs, ...)`; `TcpStateMachine.setMtu`。
- **测试钩子 (internal / `@VisibleForTesting`)**: `seedPendingQueryForTest`、`offerDnsResponseForTest`、
  `seedFakeIpMappingForTest`、`sweepPendingFakeIpReleaseForTest`、`setQueryIdCounterForTest`、
  `onBeforeOfferForTest`、`isWriterThreadAliveForTest`、`closeForTest(port)`、`markRunningForTest()`。
- **可直接改写的 internal 状态**: `VpnController.{isRunning, excludedRoutes, transportMode, currentServer,
  outputStream, vpnInterface}`、`TcpStateMachine.tcpConnections`、`TcpConnection.lastActivity` 等。
- **安卓 stub**: `unitTests.isReturnDefaultValues = true` -- `android.util.Log` 与 mock `Context`
  在 JVM 上可用; 真 Android 组件 (Service/NotificationManager/ConnectivityManager 回调) 不可实例化。
- **`kotlinx-coroutines-test` 已在依赖里** (`app/build.gradle.kts:207`): `runTest` / `TestScope` / 虚拟 `delay`。

### 2.2 需要小改 (逐条列出; 涉及生产源码, 需批准)

| ID | 位置 | 最小改动 | 为什么值得 |
|---|---|---|---|
| **S-A** | `domain/usecase/VpnTunIo.kt:136,153` | `private fun VpnController.drainPackets/processPacket` → `internal` | 多包定界/limit 还原/前缀跳过的唯一接线点, 现只能靠真机; 零行为变化 |
| **S-B** | `domain/vpn/TcpHandshake.kt:24,34,41` + `TcpSocksHandshake.kt:27` | 把 `TUN_CONNECT_TIMEOUT_MS` / `SOCKS_LOCAL_TIMEOUT_MS` / `SOCKS_CONNECT_REPLY_TIMEOUT_MS` / `SOCKS_POLL_MS` 收进一个 `internal data class HandshakeBudgets` (默认 = 现值), 作为 `TcpStateMachine` 构造字段 (默认值), 三个调用点改读字段 | 超时分支现在只能等 2s/5s/15s 真实时间; 不注入就无法确定性测 |
| **S-C** | `vpn/VpnNetworkMonitor.kt:50,68-107,250-321` | 构造参数加 `networkIdOf: (Network?) -> Long = ::defaultNetworkIdOf` 与 `capsOf: (Network?) -> NetworkCapabilities? = ::defaultCapsOf` (默认实现 = 现逻辑), 并把 `networkCallback` 由 `private` 改 `internal` | 回调接线 (`VALIDATED 首次才算`、闸门先去重、回调自带 caps 优先) 正是真机回归点; 纯策略已测, 接线未测 |
| **S-D** (可选) | `vpn/VpnHealthProbeRunner.kt:230-269` | 把单飞/配额/代际闸门抽成 `internal suspend fun fetchExitIpGuarded(fetch: suspend () -> String?)`, 原函数传 `prober::fetchExitIp` | 三重闸门是并发不变量; 抽出后才能用假 `fetch` 确定性测 |

**明确不追求**: `DnsSystemResolver.sendDnsOverProtectedSocket` (端口固定 53, 无 root 不可绑)、
`SshVpnService` Service 生命周期、`VpnNotificationController` (NotificationManager)、
`VpnInterfaceFactory.buildVpnBuilder`/`establishVpnInterface` (真 `VpnService.Builder`)、
`VpnObservers` (BroadcastReceiver/Context) -- 这些留在 androidTest/真机清单, 不在 JVM 计划里假装覆盖。

## 3. 分层矩阵

| 层 | 定义 | 在范围内 | 明确不在范围 |
|---|---|---|---|
| **L1 纯单元** | 无 socket/线程, 直接调用纯函数或内部策略 | 组包/解析 (`TcpPacketBuilder`, `IpPacketParser`, `PacketWriter`, `ChecksumCalculator`), 策略 (`NetworkReconnectPolicy`, `PoolFailReconnectDecision`, `ConnectIntent`, `StageHealthEvaluator`, `HealthTracker`, `ExitHealthEvaluator`), 缓存/映射 (`DnsCache`, `LruStringMap`, `DomainStatsStore`), 文案 (`DataPlaneSnapshot`) | 任何需要 `SocketChannel`、协程调度或 Android 类型的逻辑 |
| **L2 组件 + 假件** | 构造真实被测类, 只替换边界 (TunSink lambda、`TunnelChannel` 假件、mock Android 接口、`TestScope`) | `VpnController` 协作者 (mock 16 参构造, 照 `VpnControllerLifecycleTest`), `VpnReconnectScheduler`, `VpnInterfaceFactory.mergeGlobalSettings/whitelistSelection`, `VpnHealthProbeRunner.mapConnectFailureToStep`, `ConnectivityProber.fetchExitIp`, `Socks5Connection.connectToTarget`, `PacketProcessor` 分派 | 真实 JSch/SSH、真实 `ConnectivityManager` 回调、真 `VpnService` |
| **L3 无模拟器集成** | 真线程 + 真 loopback socket / 真文件流, 有界闩锁协调 | `TcpStateMachine` + `FakeSocksServer` + `FakeSocksPlugin` + `tunSinkOf` (现有 `TcpWindowGateTest` 模式), `TunWriter` + 临时文件 `FileOutputStream`, `DnsInterceptor` + 本地 UDP/TCP 回环服务器 (可绑的端口) | 真 SSH 服务器、真 TUN fd、Android Keystore、Room on device (后者属 androidTest) |
| **L4 androidTest** | 真 Android runtime / 设备 | 维持现状: 只编译, 不新增 | 本计划不新增 instrumented 用例 |

所有 L2/L3 用例遵守: 注入线程一律 daemon; 等待用 `CountDownLatch.await(timeout)` / `runTest` 虚拟时间 /
`awaitUntil(deadline)`; 禁止 `Thread.sleep`; 负向断言必须有正向信号 (日志流/闩锁) 而不是"睡一会儿再看"。

## 4. 优先级 backlog (15 条)

> 每条: 目标文件 · 测试文件 · 层 · 预计新增覆盖行。全部无新依赖。

### P0

**N1-01 · 重连去抖与切换请求交接**
- 目标: `vpn/VpnReconnectScheduler.kt` (`scheduleReconnect` / `finishReconnect` / `queuePendingSwitch` / `schedulePoolFailReconnectRetry` / `cancel*`)
- 测试: `vpn/VpnReconnectSchedulerTest.kt` · L2 · +40 行
- 装置: `runTest` 的 `backgroundScope` 作为 scope (测试结束时自动取消挂起的重连任务); `canReconnect`/`autoReconnect`/`currentConfig`/`isVpnRunning` 全为记录 lambda。
- 断言: ① 先排 2000ms 再排 500ms → `advanceTimeBy(501)` 恰好一次 `autoReconnect`, 推进到 2001ms 不再追加 (只提前不推后); ② `cancelPendingReconnect` 后推进 → 0 次; ③ `tryBeginReconnect` + `queuePendingSwitch(cfg)` → `finishReconnect()` 返回 cfg 且 `isReconnecting=false`; 无重连时入队返回 false; ④ 连续两次 `schedulePoolFailReconnectRetry(1000)` 只排一个补跑, 到点且 `currentConfig!=null && isVpnRunning && !isReconnecting` 才调用, `cancelPoolFailRetry` 后不发生。
- 退役风险: 重连风暴、切换请求静默丢弃、快速重连被推后。

**N1-02 · TUN 包定界与分派接线**
- 目标: `domain/usecase/VpnTunIo.kt` (`drainPackets` / `processPacket`) · 依赖 **S-A**
- 测试: `domain/usecase/VpnTunIoFramingTest.kt` · L2 · +90 行
- 装置: 照 `VpnControllerLifecycleTest.newController` 构造; `vpnInterface = FileDescriptor()`; `packetProcessor` mock 记录每次收到的 buffer 切片。
- 断言: ① 一个 buffer 里粘 IPv4+IPv6 两包 → 两次分派, 第二次拿到正确的 IPv6 起点与 limit; ② 每次分派后 limit 还原为外层值, position 前进 totalLen; ③ 末尾 3 字节残包 → `trailingBytesDropped == 3`; ④ 版本字段 0 时跳 1..8 字节前缀找到 v4 起点 (position 不变直到定界完成); ⑤ 长度字段越界 → 返回 0 且不调用 packetProcessor; ⑥ `packetProcessor.processIpv4Packet` 抛异常 → 返回 0、limit 已还原、日志含 "数据包处理异常"; ⑦ `vpnInterface == null` → `droppedNoTun` +1 且返回 0。
- 退役风险: AGENTS.md「多包定界只认 IP 头 total length」+ limit 必须还原。

**N1-03 · TUN 写出口与会话计数接线**
- 目标: `domain/usecase/VpnTunIo.kt` (`startTunWriter` / `writePacketToTun` / `dnsResponseDeliveryLoop` / `closeTunWriter`)
- 测试: `domain/usecase/VpnTunWriterWiringTest.kt` · L2/L3 · +70 行
- 装置: 临时文件 `FileOutputStream` 挂 `outputStream`; 真 `DnsInterceptor`; `StageCounters.reset()`; `runTest` 的 `backgroundScope.launch` 驱动 `dnsResponseDeliveryLoop` (虚拟 `delay(10)`)。
- 断言: ① `writePacketToTun(bytes)` 为 true, 有界 await 后文件长度 ≥ bytes 且 `bytesDownCounter`/`packetsSentCounter` 各 +1; ② 关闭流后再写 → false, `StageCounters` 的 TUN 失败数 +1, 下行字节不增; ③ `closeTunWriter` → `packetProcessor.setTunSink(null)` 被调用且后续写 false; ④ `offerDnsResponseForTest(DnsResponse(...))` → 循环把 UDP 应答写进文件 (解包校验 dstPort/payload) 且 `onDnsDelivered` 恰好 +1; ⑤ `isRunning=false` 后循环退出 (有界 join)。
- 退役风险: 只有真写出去才计数; DNS 投递计数不能虚增。

**N1-04 · SOCKS 建连拒绝矩阵**
- 目标: `domain/vpn/Socks5TargetConnector.kt` (`connectToTarget`)
- 测试: `domain/vpn/Socks5TargetConnectorRejectTest.kt` · L2 · +40 行
- 装置: `Socks5Connection(...)` 直构 (mock `SocketChannel.write` 捕获应答); `SshIoDispatcher` 子类 `isSaturated()=true` 或真实例; mock `SshChannelFactory`/`TunnelChannel`; `ipToDomainLookup`。
- 断言: ① 饱和 → 应答 rep=0x05 (`05 05 00 01 ...`) 且工厂 `createDirectChannel` **从未**被调用; ② 假 IP 无映射 → rep=0x03 且不建通道; ③ 工厂返回 null → rep=0x05; ④ `connect` 返回 false → rep=0x05 + `tunnel.disconnect()` 被调用; ⑤ 成功 → rep=0x00 且 `targetTunnel != null`; ⑥ 每条路径结束后 `state == Closed`/资源被收。
- 退役风险: 假 IP 映射失效秒拒 (Play 卡"连接中")、池饱和回执。

**N1-05 · 连接表生命周期 (身份删除/陈旧清理/reset 解锁)**
- 目标: `domain/vpn/TcpStateMachine.kt` (`closeTcpConnection` / `reset` / `TcpDiagnostics.kt cleanupStaleConnections`)
- 测试: `domain/vpn/TcpConnectionLifecycleTest.kt` · L3 · +35 行
- 装置: `FakeSocksServer` + `FakeSocksPlugin` + `tunSinkOf` (照 `TcpWindowGateTest.newStateMachine`)。
- 断言: ① 直接构造两条同五元组 `TcpConnection` A/B, 先 `tcpConnections[A.key] = A` 再放 B, 调 `closeTcpConnection(A.key, A)` → map 里仍是 B 且 B 未 Closed (两参 identity remove; 改回单参 `remove(key)` 该断言必红); ② `cleanupStaleConnections(timeout)` 只关 `lastActivity` 过期的连接, 活跃连接保留; 第二次调用不再发第二个 RST (幂等); ③ 零窗口＋注入 500B (有界确认阻塞) 后 `reset()` → 发送线程在界内返回, 且 `notifyBrowser=false` 不产生 RST。
- 退役风险: 孤儿连接永久卡死、陈旧清理误杀、闸门线程永久搁浅。

**N1-06 · PacketProcessor 协议分派与开关**
- 目标: `domain/vpn/PacketProcessor.kt`
- 测试: `domain/vpn/PacketProcessorDispatchTest.kt` · L2 · +30 行
- 装置: 真 `PacketProcessor(mock<TunnelManager>(), SshIoDispatcher())` (resource=null); 手搓最小 IPv4/IPv6 UDP 包 (复用 `PacketProcessorTest` 的 helper)。
- 断言: ① `setEnableIPv6(false)` 后合法 IPv6 包 → false 且 `ipv6Diagnostics` 含 "1 个"; ② 截断 IPv4 → false 且 errors 流 +1; ③ 非 53 UDP → 处理结果 true 且 `udpDiagnostics` 含 "1 个"; ④ 53 端口 UDP 且无 DNS 拦截器 → false 但 UDP 丢弃仍为 0 (DNS 端口不计入 QUIC 丢弃); ⑤ TCP 头不足 20 字节 → false 且错误计数 +1 (不进连接表)。
- 退役风险: IPv6 关闭后逃逸、未处理包不计数。

### P1

**N1-07 · 应用分类器**
- 目标: `domain/vpn/AppCategoryClassifier.kt` · 测试 `domain/vpn/AppCategoryClassifierTest.kt` · L2 · +35 行
- 装置: mock `Context`/`PackageManager` (`getApplicationInfo` 返回 `mock<ApplicationInfo>()`, 字段默认 0); `assets.open` 失败 → 规则表为空 (走内置包名规则)。
- 断言: uid<0 → OTHER 且不查 PM; 同 uid 第二次不再查 PM (缓存, `verify(times(1))`); `invalidate()` 后重查; `getPackagesForUid` 返回已知浏览器包名 → 与 `AppCategoryRules.classify(...)` 的期望值一致 (不手抄分类); 未知包 → OTHER; `getPackagesForUid` 抛异常 → OTHER 不崩。
- 退役风险: 分类抖动导致配额搬家。

**N1-08 · 路由规划纯逻辑**
- 目标: `domain/usecase/VpnRoutePlanner.kt` (`baseExcludedRoutes` / `addSystemDnsBypassRoutes`) · 测试 `domain/usecase/VpnRoutePlannerTest.kt` · L2 · +45 行
- 装置: mock 构造的 `VpnController`; 设 `currentServer`、`transportMode`、`excludedRoutes`。
- 断言: ① 合法 CIDR 解析、非法条目跳过; ② 非 SYSTEM 模式 `addSystemDnsBypassRoutes` 无变化; ③ SYSTEM + IPv4/IPv6 DNS → 追加 /32 与 /128; ④ 空列表 → 回退 8.8.8.8/1.1.1.1/114.114.114.114 三条并打 WARNING; ⑤ `updateDnsTransportMode` 按 `dnsMode` 切换 `transportMode` 并重建 `excludedRoutes` (mock Context 下系统 DNS 为空 → 走回退分支)。
- 退役风险: SYSTEM 模式 DNS 被本 VPN 接走 (静默超时)。

**N1-09 · 数据面快照强制出口**
- 目标: `domain/usecase/VpnStatsPublisher.kt` (`emitDataPlaneSnapshot`) · 测试 `domain/usecase/VpnStatsPublisherTest.kt` · L2 · +35 行
- 装置: mock 控制器 + `AppLogHub.resetForTest()` + `AppMetrics.resetSession()`; 设计数器、`lastSnapshot*` 基线; `tunnelManager.getActiveOrFallback()` 返回带 `tunnelDiagnostics` 的假插件, `routingTableStore.current()` 返回 `RoutingSnapshot.DISABLED`。
- 断言: ① `force=true` 必打一条, 含正确速率 (方向语义 up=读 TUN); ② 60s 内非强制第二次 → 不打; ③ 推进 `lastSnapshotAtMs` 后非强制 → 打; ④ 计数器为 0 时速率文案是 "待下一窗口" 而不是除零/NaN。
- 退役风险: 长时间无快照 (无 adb 现场等于观测面消失)。

**N1-10 · 建连预算与超时归因**
- 目标: `domain/vpn/TcpHandshake.kt` / `TcpSocksHandshake.kt` · 依赖 **S-B**
- 测试: `domain/vpn/TcpHandshakeBudgetTest.kt` · L2/L3 · +50 行
- 装置: `TcpStateMachine(..., budgets = HandshakeBudgets(socksLocalMs=200, connectReplyMs=300, pollMs=2))`; `FakeSocksServer` 接受连接但 `stallConnectReply=true`。
- 断言: ① CONNECT 应答迟迟不来 → 连接被关且日志含 "本地代理无响应 · SOCKS CONNECT" 与预算值; ② 服务器不应答认证 → SOCKS 本地阶段超时, 不发成功应答; ③ 慢握手 (> 阈值) 计入 `slowHandshakeCount`, 快速的不计; ④ 超时路径不残留连接条目/回调。
- 退役风险: 建连超时被当成"远端不可达"、慢握手占比失真。

**N1-11 · 网络回调接线 (闸门/去重/自带 caps)**
- 目标: `vpn/VpnNetworkMonitor.kt` · 依赖 **S-C**
- 测试: `vpn/VpnNetworkMonitorWiringTest.kt` · L2 · +70 行
- 装置: `VpnNetworkMonitor(mock Context, mock VpnController, {state}, canReconnect, isReconnecting, schedule)`; 注入 `networkIdOf={1L}`、`capsOf` 返回 mock `NetworkCapabilities` (VALIDATED / VPN 可切); 直接调 `networkCallback.onAvailable/onCapabilitiesChanged/onLost`。
- 断言: ① VALIDATED 首次 → schedule(2000); 同网络重复回调 → 不再 schedule; ② 闸门拒绝时不消费去重: 第一次 `canReconnect=false` → 0 次; 随后 true + 同网络 → schedule (P1-6 的核心); ③ `onLost` 从未 validated 的网络 → 0 次; ④ validated 丢失且仍有其它网络 → schedule(500); ⑤ caps 带 VPN transport → 忽略; ⑥ `capsOf` 调用次数证明用的是回调自带 caps (不回查 `getNetworkCapabilities`)。
- 退役风险: 切网不重连、卡 Failed 不恢复 (2026-11-30/12-09 真机回归)。

**N1-12 · 出口 IP 解析与候选顺序**
- 目标: `domain/vpn/ConnectivityProber.kt` (`fetchExitIp(endpointUrl)` / `readIpBody` / `EXIT_IP_ENDPOINTS`)
- 测试: `domain/vpn/ConnectivityProberExitIpTest.kt` · L3 · +20 行
- 装置: 复用 `FakeSocksServer` + 本地 `ServerSocket` 扮演 HTTP 端点 (纯文本 IP / JSON / 空 body / 非 HTTP 状态行)。
- 断言: ① 纯文本 IP 去空白后返回; ② `{"ip":"1.2.3.4"}` 走 JSON 解析; ③ 空 body / 非 HTTP 响应 → null; ④ SOCKS 握手失败 → null 且记 INFO (不静默); ⑤ `EXIT_IP_ENDPOINTS` 顺序为 ifconfig.me → ipinfo.io → ipify 且无重复、全为 https (锁住"国内可达的候选顺序", 防被随手重排)。
- 退役风险: 首页出口 IP 偶发 null / 候选顺序被改回被墙端点。
- 备注: 无参 `fetchExitIp()` 的首个非空短路由 ⑤ 的常量顺序 + ①~④ 的单项行为组合保证, 不额外造网络。

**N1-13 · 全局设置合并与白名单过滤**
- 目标: `vpn/VpnInterfaceFactory.kt` (`mergeGlobalSettings` / `whitelistSelection`) · 测试 `vpn/VpnInterfaceFactoryMergeTest.kt` · L2 · +30 行
- 装置: mock `VpnService` (`packageName`, `packageManager`), mock `ServerRepository`/`SettingsDataStore`/`VpnController`。
- 断言: ① 全局 mtu/keepAlive/enableIPv6 非空时覆盖服务器值, 为 null/0 时回退; ② 非白名单模式返回空列表且不查 DAO; ③ 白名单模式过滤自身包名与不可见包 (不可见包让 mock PM 抛 `NameNotFoundException`, 不依赖 stub 构造器); ④ 过滤后为空且配置非空 → 打 WARNING "白名单应用均不可见"。
- 退役风险: 整机断网 (白名单全被过滤却仍加全量路由)。

**N1-14 · 建连失败归因表**
- 目标: `vpn/VpnHealthProbeRunner.kt` (`mapConnectFailureToStep`) · 测试 `vpn/VpnHealthProbeAttributionTest.kt` · L1/L2 · +10 行
- 装置: mock 依赖构造 runner, 只调纯函数。
- 断言: "Auth fail" → AUTH; "establish/interface/tun" → TUN (大小写不敏感); "proxy/socks/in use" → PROXY; "dns" → DNS; null/未知 → SSH; 优先级: 同时含 auth 与 tun 时 AUTH 胜 (代码顺序 auth 先)。
- 退役风险: 连接失败显示错步骤, 排障方向被带偏。

### P2

**N1-15 · 禁用出口的空闲回收**
- 目标: `domain/usecase/VpnExitCoordinator.kt` (`reclaimDisabledExit`) · 测试 `domain/usecase/VpnExitReclaimTest.kt` · L2 · +25 行
- 装置: `markRunningForTest()`; mock `TunnelManager.exit(id)` 返回 `ActiveExit` (plugin 可用 atomic activeConnections); `routingTableStore.current()` 返回含/不含该出口的快照; 用 `AppLogHub.logFlow.first { ... }` (带超时) 观察结果。
- 断言: ① 已禁用且空闲 → `stopExit` 被调用一次; ② 已重新启用 → 不 `stopExit`, 日志 "已重新启用 · 取消回收"; ③ 有活跃连接 → 不 `stopExit`; ④ 未运行 (`isRunning=false`) → 什么也不做。
- 退役风险: 禁用出口资源泄漏或 RST 正在下载的连接。

## 5. 验收标准与验证命令

验收 (由编排者在最后一轮统一跑 Gradle):

1. **确定性**: 新增用例 0 处 `Thread.sleep`; 所有并发等待有界 (`await(timeout)` / `runTest` 虚拟时间); `TestHygieneTest` 通过且断言面棘轮只升不降。
2. **基线**: `scripts/test-baseline.json` 的 `min_tests` 由覆盖率/测试流在实跑后 `--update` (本计划预计 +52~60 用例, 以 XML 合计为准)。
3. **覆盖率目标** (按包, `coverage-baseline.json` 由覆盖率流维护):
   - `cn.srv0.sshinjector.vpn`: 0.59% → **≥ 15%** (S-C 落地后; 无 S-C 时 ≥ 8%)。
   - `cn.srv0.sshinjector.domain.usecase`: 32.10% → **≥ 42%**。
   - `cn.srv0.sshinjector.domain.vpn`: 80.52% → **≥ 83%**。
   - overall: 32.64% → 预计 **+2.4pp 左右** (约 +600 覆盖行); 总体棘轮目标归覆盖率流, 本文不另行承诺。
4. **mutation smoke 保持 23/23**: 新增用例不降低任何既有变异捕获; 若为 N1-05/N1-01 增加锚点, 只加在已确定的判据上, 并同步 `scripts/mutation_smoke.py` (由编排者批准)。
5. **无假绿**: 每个用例至少一条行为断言 (不允许"不抛异常即通过")。

命令 (只在编排者的统一轮次执行):

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
./gradlew testDebugUnitTest
python3 scripts/check_test_baseline.py
./gradlew createDebugUnitTestCoverageReport -Pcoverage
python3 scripts/check_coverage.py
./gradlew ktlintCheck && ./gradlew detekt && ./gradlew lint
python3 scripts/mutation_smoke.py
```

## 6. 依赖与冲突

| 相关计划/流 | 关系 | 处理 |
|---|---|---|
| **UI-ViewModel 测试计划** | 共享 `VpnController` 16 参 mock 构造器与 `AppLogHub.resetForTest()` 纪律 | 两边都别各自复制第三份 helper: 由集成 harness 流统一收口 (`2026-12-23-integration-harness-plan.md` §0 已点名 `newStateMachine` ×8 / `FakeTunnelChannel` ×2 的重复); 本计划只**消费**共享夹具, 不新建夹具文件 |
| **覆盖率计划 / `coverage-baseline.json`** | 本计划产出覆盖增量, 基线更新与包下限由覆盖率流执行 | 不在本流跑 Gradle、不动 `coverage-baseline.json`; §5 的 ≥15% / ≥42% / ≥83% 是**建议值**, 最终下限以覆盖率流评审为准 |
| **集成 harness 计划** | 同一层 (L3) 的夹具与运行器 | 本计划复用 `FakeSocksServer`/`FakeSocksPlugin`/`tunSinkOf`; 若 harness 流正在移动 `FakeTunnelFixtures.kt`, 本计划的测试文件等它落地后再写, 避免并行改同一文件 |
| **`scripts/test-baseline.json`** | 全仓共享数字 | 只由统一实跑后的 `--update` 修改, 本计划不写死用例数 |
| **`TestHygieneTest`** | 全局断言面棘轮 | 新用例自动抬高总量; 不允许删除既有断言来平衡 |
| **`docs/specs/next-phase/`** | 同目录并行写 | 本文件是 N1 流唯一 owned 文件; 不触碰同目录其它计划 |

## Implementation status (2026-12-23)

> 静态盘点: 按文件名 + `@Test` 注解 grep, 未跑 Gradle. 括号内是**注解计数, 不是执行结果**.

**已落地 (10/15)**

- N1-01 `vpn/VpnReconnectSchedulerTest` (9)
- N1-02 `domain/usecase/VpnTunIoFramingTest` (12) -- S-A 已落地 (`drainPackets`/`processPacket` 现为 `internal`)
- N1-03 `domain/usecase/VpnTunWriterWiringTest` (6)
- N1-04 `domain/vpn/Socks5TargetConnectorRejectTest` (6)
- N1-05 `domain/vpn/TcpConnectionLifecycleTest` (5)
- N1-06 `domain/vpn/PacketProcessorDispatchTest` (5)
- N1-07 `domain/vpn/AppCategoryClassifierTest` (8)
- N1-08 `domain/usecase/VpnRoutePlannerTest` (8)
- N1-09 `domain/usecase/VpnSnapshotForceEmitTest` (7) + `ForcedSnapshotOrderingTest` (9) -- 文件名与计划不同
- N1-11 `vpn/VpnNetworkMonitorStateTest` (7) -- S-C 已落地 (`networkIdOf`/`capsOf` 可注入)
- S-D 已落地 (`fetchExitIpGuarded` 为 `internal`), 由 `vpn/VpnHealthProbeRunnerTest` (5) 覆盖

**未落地 / 需接缝 (5)**

- N1-10 `TcpHandshakeBudgetTest` -- 仍缺 S-B (`HandshakeBudgets` 不在源码里)
- N1-12 `ConnectivityProberExitIpTest` -- `ConnectivityProberTest` (18) 已覆盖 fetchExitIp 文本/JSON/空 body, 但 `EXIT_IP_ENDPOINTS` 顺序未锁
- N1-13 `VpnInterfaceFactoryMergeTest` -- 仅 `WhitelistFilterTest` (3) 覆盖纯过滤
- N1-14 `VpnHealthProbeAttributionTest` -- `mapConnectFailureToStep` 无测试
- N1-15 `VpnExitReclaimTest` -- `reclaimDisabledExit` 无测试

**夹具采用**: `TcpStateMachineFixture` 11 个测试类 + 自测; `VpnControllerFixture` (同文件 `testing/TcpStateMachineFixture.kt`) 5 个测试类 + 自测.

**静态 @Test 合计**: N1 相关文件 78 条 (上列 11 个文件之和; 非执行结果, `min_tests=1668` 未更新).

**下 3 条建议**: ① N1-14 归因表 (纯函数, 无接缝); ② N1-15 出口回收 (`markRunningForTest` 已可用); ③ N1-13 合并/白名单 (可复用 `WhitelistFilterTest`). N1-10 等 S-B 批准后再动.
