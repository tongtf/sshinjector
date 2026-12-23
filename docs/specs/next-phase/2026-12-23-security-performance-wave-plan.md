# 安全 / 性能优化波次 (2026-12-23, 10 路并行滚动)

> 前置: 工作树全绿 (1668 单测 / coverage 42.19% / mutation 23/23 / 结构门禁 strict)。
> 本文件只记录**复核结论**、**任务粒度**与**文件所有权**; 施工纪律同既有拆分协议。

## 0. 复核结论 (先证伪, 再优化)

| 问题 | 当前证据 | 结论 |
|---|---|---|
| 首次连接 TOFU 自动信任 | `JschKnownHosts.kt:294-304,348-354`: `NOT_INCLUDED` → `saveTofu()` → `onFirstTrust` | **确认** (设计级风险) |
| 依赖镜像优先 + 无校验元数据 | `settings.gradle.kts:3-5,13-16` 腾讯/清华在 google/mavenCentral 前; 无 `gradle/verification-metadata.xml` | **确认** |
| 探测端点明文 | `ConnectivityProber.DEFAULT_ENDPOINT = http://...`; 出口 IP 端点已是 `https://` 且 TLS 做主机名校验 | **部分确认**: 只有默认健康探测是 HTTP |
| 日志含域名/主机 | 抽查 `DomainIpResolver.kt:124` 等含 `$domain`; 导出/剪贴板路径存在 | **确认, 需全量审计** |
| `QUERY_ALL_PACKAGES` | `AndroidManifest.xml:21` | **确认** |
| release 可回退 debug key | `app/build.gradle.kts:61,83` | **确认** |
| known_hosts 非 OpenSSH 格式 | `JschKnownHosts.kt:101` 写 `host,port`; 读侧 `:160` 二次 Base64 | **确认** |
| 悬空 lastServerId | `ServerDeleter.kt:73-77` 已 `finally` + `NonCancellable`; 清理自身失败/进程死亡仍可悬空 | **部分确认** |
| 日志可能丢失 | `AppLogHub.kt:89-91` `tryEmit` 失败只计数; 计数快照本身也可能被丢 | **确认** |
| 数据库未加密 | 无 SQLCipher/`openHelperFactory` | **确认** |
| 域名统计 trim 在 packetLoop | `PacketProcessor.kt:85` → `DomainStatsStore.sweepAndTrim():313` `sortedBy` | **确认 (最明确的性能点)** |
| SSH IO 饱和退化为 CallerRuns | `SshIoDispatcher.kt`: `SynchronousQueue` + CallerRuns 语义 | **机制确认; 实际频率需看 `饱和回执次数`** |
| SOCKS5 单事件环 | `Socks5ProxyServer.kt:147-215` 单 `Selector` + 单循环 | **确认 (设计瓶颈, 需 profile)** |
| 每包 `ParsedPacket` 分配 | `IpPacketParser.kt:200,242` | **确认** |
| TCP per-packet 锁 | `TcpDownlink/TcpUplink/TcpConnection` 中的 flow/backpressure/uplink/downlink 锁 | **存在; 竞争程度需 profile** |
| TUN 单写者队列 | `TunWriter.kt:59,66-74` | **设计事实** |
| SSH IO 176 线程 × 256KB | `SshIoDispatcher.kt:85-90` | **确认资源上限** |
| SSH 会话池 3 | `JschSshClient.kt:75` | **确认** |
| DNS 缓存全局锁 | `DnsCache.kt:66-98` | **确认; 频率低, 暂不优先** |

## 1. 十路任务

| 流 | 任务 | Owned files | 验收 |
|---|---|---|---|
| **1** | **主机密钥信任 UX 设计** (只写方案, 不改行为) | `docs/specs/next-phase/2026-12-23-host-key-trust-plan.md` | 完整状态机/UI/重试/known_hosts 迁移/威胁模型; 不改源码 |
| **2** | 健康探测默认端点改 HTTPS | `domain/vpn/ConnectivityProber.kt`, `data/local/preferences/SettingsDataStore.kt`, `ConnectivityProberTest.kt` | 默认 `https://`; TLS 主机名校验沿用; HTTP 自定义端点仍可用; 测试覆盖 |
| **3** | 日志导出脱敏 | `ui/screen/settings/LogViewModel.kt`, `ui/screen/settings/LogScreen.kt`, NEW `ui/screen/settings/LogRedaction.kt`, NEW `LogRedactionTest.kt` | IP/域名/主机脱敏函数 + 导出开关; 原始日志仍可本地查看; golden 测试 |
| **4** | Release 签名缺配置即失败 | `app/build.gradle.kts` | release 不再回退 debug key; debug 保留回退; 静态 YAML/KTS 审阅 |
| **5** | 开机自启前校验 last server id | `vpn/SshVpnService.kt`, `vpn/BootReceiver.kt`, NEW `vpn/LastServerBootstrapTest.kt` | 不存在的 id → 清除并跳过自连; 存在 → 原行为; 纯策略可测 |
| **6** | known_hosts 损坏行 fail-closed + 格式文档 | `data/remote/ssh/JschKnownHosts.kt`, `KnownHostsManagerTest.kt` | 行存在但指纹非法 → CHANGED/告警而非 TOFU; KDoc 说明私有格式 |
| **7** | 域名统计修剪移出 packetLoop | `domain/vpn/DomainStatsStore.kt`, `DomainStatsStoreTest.kt` | 热路径只排一次短任务; 30s 门/结果不变; 测试用虚拟时间 |
| **8** | `ParsedPacket` 复用 | `domain/vpn/IpPacketParser.kt`, `domain/vpn/PacketProcessor.kt`, `IpPacketParserTest.kt` | 每帧零/一次分配; 惰性地址代际不变量不变; 全部解析测试 |
| **9** | TCP 锁 / TUN 队列可观测性 | `domain/vpn/TcpStateMachine.kt`, `TcpDownlink.kt`, `TcpUplink.kt`, `TcpDiagnostics.kt` | 只加计数 (锁等待 ns、最大等待、TUN 队列高水位), 诊断串进快照; 行为不变 |
| **10** | AppLogHub 审计通道 | `domain/obs/AppLogHub.kt`, `AppLogHubTest.kt` | WARNING/ERROR 进有界不可丢审计环 + `auditSnapshot()`; 普通 replay 不变; 并发测试 |

## 2. 冲突矩阵

- 流 2 独占 `SettingsDataStore.kt`; 其它流不得改。
- 流 3 独占 `LogViewModel.kt` / `LogScreen.kt`; 流 10 独占 `AppLogHub.kt`。
- 流 4 独占 `app/build.gradle.kts`。
- 流 5 独占 `SshVpnService.kt` / `BootReceiver.kt`。
- 流 6 独占 `JschKnownHosts.kt`。
- 流 7 独占 `DomainStatsStore.kt`; **不得改 `PacketProcessor.kt`**。
- 流 8 独占 `IpPacketParser.kt` / `PacketProcessor.kt`。
- 流 9 独占四个 `Tcp*` 文件。
- 流 1 只写文档。

## 3. 滚动队列

1. 先跑十路。
2. 任一路完成后补: 对应测试修复、detekt/ktlint 小修、文档同步。
3. 全部完成后由编排者统一跑全量门禁、mutation、coverage, 更新基线并提交。

## 验证记录 (2026-12-23)

- 纯 JVM 套件验证 1 ([`2026-12-23-pure-suite-verification-1.md`](2026-12-23-pure-suite-verification-1.md)): `KnownHostsV2CodecTest` 45/45、`HostKeyTrustDecisionTest` 21/21, 合并一次运行 66 tests PASS (`OK (66 tests)`)。
- 纯 JVM 套件验证 2 ([`2026-12-23-pure-suite-verification-2.md`](2026-12-23-pure-suite-verification-2.md)): 48/48 PASS (`WaitLazyDescriptionTest` 11、`WaitNegativeTest` 7、`ViewModelTestSupportTest` 8、`TestScopeWaitTest` 6、`SingleFlightLruCacheTest` 16), 0 失败/0 错误/0 跳过 (`OK (48 tests)`)。
- 纯 JVM 套件验证 3 ([`2026-12-23-pure-suite-verification-3.md`](2026-12-23-pure-suite-verification-3.md)): 24/24 PASS (`ByteSizeTextTest` 4、`PhysicalNetworkSnapshotMapperTest` 16、`TargetEofClassificationTest` 4), 0 失败/0 错误/0 跳过 (`OK (24 tests)`)。
- 纯 JVM 套件验证 4 ([`2026-12-23-pure-suite-verification-4.md`](2026-12-23-pure-suite-verification-4.md)): 64/64 PASS (`ServerDeleterTest` 13、`DomainStatsStoreTest` 26、`ProxyExitRepositoryImplTest` 25), 0 失败/0 错误/0 跳过。
- 纯 JVM 套件验证 5 ([`2026-12-23-pure-suite-verification-5.md`](2026-12-23-pure-suite-verification-5.md)): 71/71 PASS (`HostKeyTrustGateTest` 28、`HostKeyTrustCoordinatorTest` 12、`HostKeyTrustFlowTest` 10、`HostKeyTrustDecisionTest` 21), 0 失败/0 错误/0 跳过 (`OK (71 tests)`)。
- 纯 JVM 套件验证 6/7: 报告尚未落盘, **在跑**。
- 静态审计 1 ([`2026-12-23-wave-static-audit.md`](2026-12-23-wave-static-audit.md), 12:09 快照): 结构门 file-size / layering 均 OK (exit 0); 卫生违规 0。
- 静态审计 2 ([`2026-12-23-wave-static-audit-2.md`](2026-12-23-wave-static-audit-2.md), 12:26–12:32): 结构门两次运行均 OK; Hilt 10 模块 / 22 绑定 / 0 重复; 卫生违规 0。
- 静态审计 3 ([`2026-12-23-wave-static-audit-3.md`](2026-12-23-wave-static-audit-3.md), 12:59–13:10): layering OK; file-size 在 13:09:17 曾因 `JschKnownHosts.kt` 601 行红过一次, 5 秒后 599 行复绿, 最终快照 0 超标; ktlint/detekt/lint 报告早于最新改动 (门禁结论待重跑)。
- 三轮审计的共同前提: 工作树仍在被并发修改, 上述静态结论都只是快照。
- 最终门禁待跑: 全量 Gradle 轮 (ktlint/detekt/lint/test/assembleDebug)、mutation smoke、coverage ratchet。
- 本记录不宣称任何单条流已完成 (各流完成报告尚不存在), 只列出可核验的产物。
