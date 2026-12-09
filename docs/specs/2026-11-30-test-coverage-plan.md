# 测试覆盖优化方案 (2026-11-30)

> 背景: 729 个 JVM 单测 + 13 个 instrumented 测试, 但审计发现"假测试 / 名不副实 /
> 关键路径无防护"共 40+ 处。本方案分两层: **先把已有断言变真** (本轮已完成),
> **再系统性补缺口 + 建度量与门禁** (后续两波)。

## 0. 基线

| 项 | 现状 |
|---|---|
| JVM 单测 | 729 个, CI 每次执行 (`testDebugUnitTest`) |
| instrumented | 13 个, CI **只编译不执行** (`assembleDebugAndroidTest`) |
| 质量门禁 | ktlint / detekt / lint / 单测 XML 断言 (`tests>0 && failures==0`) |
| 覆盖度量 | **无** (没有 jacoco/kover) |
| 挂死防护 | 全仓 `@Test(timeout=)` = 0, 真挂死只能等 CI 30min job 超时 |

## 1. 分层目标

| 层 | 目标 | 度量方式 |
|---|---|---|
| 纯逻辑 (`domain/vpn/**` 纯函数、routing、stats、tuner) | 行 ≥ 90%, 分支 ≥ 85% | Kover/JaCoCo 报告 |
| 数据面状态机 (`TcpStateMachine` / `Socks5ProxyServer` / `TunWriter`) | 下表"关键不变量"100% 有"改坏必红"用例 | 清单逐条 + review |
| 平台边界 (`Jsch` / Keystore / Room / VpnService) | 能抽纯逻辑的抽出来单测; 其余 androidTest 冒烟 | 发版前 device run |
| ViewModel (状态/过滤/排序/导出) | ≥ 80% | 单测 + 纯函数抽取 |
| Compose 屏幕 | 不追行覆盖, 关键路径手工矩阵 | 验收清单 |

**关键不变量清单**（每条必须有一个"删掉生产代码就红"的用例）:
1. 上行/回程字节与 `serverSeq`/`ack` 的配对（窗口闸门、批量写、关闭包）。
2. `pendingReturn` 入队 / flush / 溢出计数与顺序。
3. `markEstablished` 与 close 的 Closed 检查 + 假 IP acquire/release 配对。
4. 关闭语义: `REMOTE_CLEAN`→FIN+ACK / `SESSION_LOST`→RST + 单独计数 / `LOCAL_ABORT`→RST。
5. 回程 relay 退出（read==-1 / 异常 / `isConnected` 翻假）三种路径都恰好上报一次。
6. 假 IP 生命周期（refcount、宽限期、复用撤销、按连接配对）。
7. 背压单槽 + `OP_READ` 原子性（不丢、不乱序、不死锁）。
8. DNS 假 IP 计数器无符号 clamp + 会话代际丢弃。
9. 迁移链 (version / 声明 / 注册 / 方言) 与 schema 一致。
10. 网络切换闸门顺序（闸门先于去重）与重连去抖。

## 2. 缺口清单

### P0 — 结构性缺口（影响"测试是否可信"）
- **instrumented 测试从不执行**: 13 个用例（Keystore 加解密、Room 迁移、DB CRUD）
  只有编译保证。真实 Android Keystore 路径在 JVM 上无替代。
- **无覆盖度量**: 无法判断"新增代码有没有测试"，也无法阻止覆盖率回退。
- **无挂死上限**: 数据面用例一旦死循环，只能等 CI 30min。

### P1 — 零测试的高价值生产类（按风险排序）
| 生产类 | 风险 | 建议测法 |
|---|---|---|
| `domain/vpn/routing/RoutingRuleEditor` | 读-改-写 + `Mutex` 串行; 并发写会互相覆盖 (P2-9) | 抽 `RulesTextStore` 接口, fake 驱动; 并发 apply/undo |
| `data/remote/tunnel/Socks5TunnelPlugin` | 启停竞态 (`closing` 标志)、取消泄漏 | 假 `Socks5ProxyServer`/工厂, 断言 stop 在 start 后到达时自清理 |
| `data/remote/ssh/JschTunnelChannel` | `transportAlive`/`sessionId` 决定关闭归因 | 假 `Session`, 断言会话掉线时 `transportAlive=false` |
| `domain/vpn/routing/RoutingTableStore` | 快照原子替换 (UI/数据面并发读) | 更新与读取并发, 断言读到完整快照 |
| `domain/vpn/Icmpv6Responder` | ND/NA 回包字段与 checksum | 构造 NS, 断言 NA 的 src/dst/type/code/checksum |
| `domain/vpn/PacketWriter` | 组包偏移/长度 | golden 字节断言 |
| `domain/vpn/StageCounters` | 15s 窗口聚合/归因 | 纯计数 + `StageHealthEvaluator` 组合 |
| `data/local/converter/Converters` | Room 类型转换 | 往返 + null/非法值 |
| `ui/locale/LocaleManager` | 语言映射/非法值回退 | 纯函数 |
| `ui/StatusDisplay` | 通知栏/状态卡同源文案 | 与 `MainViewModelFormatTest` 共用 resolver |

### P1 — 零测试的 ViewModel（只测可脱离 Compose 的逻辑）
- `DomainStatsViewModel`: 搜索/排序/筛选、`MEMBERSHIP_BUDGET_MS` 超预算时的 `?` 行为、
  CSV 导出列（已有 `DomainStatsCsvTest`，补接线）。
- `LogViewModel`: `RoutingApplyDecision` 三条结果 → 文案/撤销按钮；`LogDomainParser` 过滤。
- `MultiExitViewModel` / `MultiExitRulesViewModel`: 简单/高级模式切换的 `Unsupported` 保护、
  保存反馈（`RoutingApplyFeedbackTest` 已锁纯决策）。
- `ResourceProfileViewModel`: 档位/配额/单应用覆盖的 UI 映射。
- `WhitelistViewModel`: 搜索分支（本轮已补纯函数用例）。
- `SuggestionReviewViewModel`: 默认勾选/单删/全部丢弃/应用撤销。

### P2 — 低风险但值得补
- `AdBlockManager` / `DomainListManager` 的叠加层与远端更新（`StatsListOpsTest` 已锁纯变换）。
- `Converters`、`BootReceiver`、`MainActivity`、`SshInjectorApplication`（手工/冒烟）。

## 3. 补测设计原则

1. **先抽纯函数，再测**：ViewModel/Service 里凡是"输入 → 决策"的分支，抽成
   `domain/**` 纯函数（本轮 `NetworkReconnectPolicy`/`RoutingApplyDecision`/`ExitPromotionSessionGate`
   就是这个模式）。测试不 mock 被测逻辑。
2. **一个用例只锁一条不变量**：名字写"行为 + 条件 + 期望"，断言必须能单独失败。
3. **禁止条件断言**：`if (x != null) { assert… }` 一律改成 `assertNotNull` 或参数化。
4. **等待必须可观测且有界**：优先 latch/条件轮询 + deadline；`Thread.sleep` 只能用于
   "制造积压/持锁窗口"，且必须在注释里写明为什么它不影响结论。
5. **反例优先**：每个"拒绝/降级/回退"路径至少一条负例（IPv6 畸形、错误凭据、会话掉线、
   队列溢出、并发删除）。
6. **"改坏必红"自检**：新增关键用例时，先临时删掉被测生产分支，确认用例红，再恢复。

## 4. 防回归机制

### 4.1 测试卫生门禁（本轮已落地）
`app/src/test/java/cn/srv0/sshinjector/TestHygieneTest.kt` 扫描 `app/src/test/**/*.kt`：
- 禁止 `assertTrue(true)` 等恒真断言；
- 禁止 `assertEquals(<expr>, <同一个 expr>)` 自比较；
- 禁止 Kotlin 裸 `assert(...)`（依赖 `-ea`，且不是 JUnit）；
- 失败信息直接给出文件:行，修复成本低。

后续可扩展（观察一阵无误报再加）：
- `if (... != null) { assert… }` 条件断言；
- `@Test` 方法内 `Thread.sleep`（fixture/后台线程需 allowlist）；
- `runCatching { }.isSuccess` 吞异常。

### 4.2 挂死上限
- 对"解析/循环可能死循环"的用例加 `@Test(timeout = 5_000)`（本轮已给
  `TcpWindowGateTest` 的畸形 SYN 用例加）。
- 新增数据面用例一律用有界 `await(5, TimeUnit.SECONDS)` / deadline 轮询；CI 的
  `testLogging` 已打印 started/passed/failed/skipped，挂死能定位到具体用例。

### 4.3 CI 分层
| 触发 | 内容 |
|---|---|
| PR / push | ktlint + detekt + lint + `testDebugUnitTest` + XML 断言 + `assembleDebugAndroidTest`（现状） |
| 手动 | instrumented 冒烟（`connectedDebugAndroidTest`，模拟器或真机）—— 覆盖 Keystore/Room 迁移；夜间 workflow 已删除 (2026-12) |
| 发版前 | 真机矩阵（`docs/specs/2026-10-18-device-verification-checklist.md` S0–S55） |

原 nightly androidTest 任务与 workflow 已删除 (2026-12)。如需 instrumented 回归，本地/手工跑
`connectedDebugAndroidTest -PuniversalApk`，只选 `DatabaseIntegrationTest` /
`CredentialCryptoRoundTripTest` / `DatabaseMigrationTest` 三类（不跑网络相关，避免外部依赖）。

### 4.4 覆盖度量（下一波）
1. 先做 1 天 spike：Kover 0.9.x（AGP 9 兼容性需验证）或 JaCoCo + `testDebugUnitTest`。
2. 只对 **JVM 单测**出报告（instrumented 不计入阈值，避免假高）。
3. 阈值分包设置，而不是全局一个数：
   - `domain/vpn/**`（纯逻辑）行 ≥ 90%
   - `domain/usecase/**` ≥ 80%
   - `ui/**ViewModel` ≥ 70%
   - 其余不设硬阈值，只出报告看趋势。
4. 先"只报告不阻断"跑 2 周，稳定后再把 `domain/vpn` 设为阻断门槛。

### 4.5 变异测试（可选）
对 `domain/**` 纯逻辑跑 PIT（JVM）能直接回答"删掉一行会不会红"。成本高，
建议只在 `routing/`、`stats/`、`tuner/` 三个包上试一次，验证本方案的断言质量。

## 5. 执行路线

| 波次 | 内容 | 验收 |
|---|---|---|
| W1（本轮） | 修完审计 P1/P2/P3；加测试卫生门禁；`@Test(timeout)`；全量门禁绿 | 全量单测 + ktlint/detekt/lint/assemble* 绿 |
| W2（下一轮，2–3 天） | P1 缺口：RoutingRuleEditor / Socks5TunnelPlugin / JschTunnelChannel / RoutingTableStore / Icmpv6Responder / Converters / StageCounters + 3 个 ViewModel | 每项至少 1 条"改坏必红"用例；新增 ≥ 40 用例 |
| W3（工具化） | Kover/JaCoCo 报告 + 分包含阈值；~~nightly androidTest~~（已删除）；卫生门禁扩展 | 覆盖报告进 CI artifact；阈值稳定 |

## 6. 验收口径

- **不看用例总数**，看"关键不变量清单"逐条有对应用例（见 §1）。
- 每个 P1 缺口必须有：正常路径 + 至少一条反例 + 可观测失败信息。
- 新增/修改测试必须通过卫生门禁；关键用例做一次"改坏生产 → 红"自检。
- 覆盖率只作为趋势指标，禁止为了数字写无断言用例。

## 7. 本轮执行结果 (2026-11-30)

### 7.1 断言质量修复

审计列出的 P1/P2/P3 共 40+ 处已全部处理，重点包括:

- **P1 假测试**: `SshIoDispatcherTest` 两段式闩锁（单线程池必红）、`DnsInterceptorTest`
  删除 3 条只操作局部变量的用例、ECDSA 签名 blob 断言内层 mpint、`AutoTunerTest` 条件断言
  改 `assertNotNull`、`UsageRecommendationTest` 改属性断言、`TcpWindowGateTest` 双块
  `pendingReturn` 顺序。
- **P2**: `DataPlaneSnapshotTest` 恒等式、`AppUidResolverTest` 完成性用 `onComplete`、
  `AppUsageStore` 手动分类保护、`JschSshClientLeakTest` scope.cancel、IPv6 畸形负例、
  `RoutingApplyDecision` 默认关闭组合、androidTest 事务/CAS 用例、i18n 改为读真实
  `strings.xml`、白名单搜索分支、`AppUidLabels` 失败不缓存。
- **P3**: FIN+ACK 位、精确总量、真实 drain 并发、TunWriter 线程退出、DnsInterceptor
  回包断言、RoutingTable 跨族用例、脚本门禁精确化等。

### 7.2 新增覆盖（本轮）

| 文件 | 覆盖 |
|---|---|
| `Icmpv6ResponderTest` | NA/RA 字段、Hop Limit 255、伪头部校验和、非 fd00 拒绝 |
| `ConvertersTest` | Room 日期/枚举转换往返与非法值 |
| `StageCountersTest` | 三段计数独立累加 + reset |
| `TestHygieneTest` | 恒真断言 / 自比较 / 裸 `assert` 门禁 |

### 7.3 新覆盖直接发现的生产缺陷

`Icmpv6Responder` 此前零单测，补测后连续暴露两个真实 bug（已修）:

1. **NS 的 Target Address 偏移写错**：从 `payloadStart + 4` 读取（把 4 字节 reserved 当成了
   target 开头），target 首字节恒 0 → 所有 NS 都被判成"非 fd00::/8"丢弃，IPv6 假 IP 的
   邻居发现永远失败。正确偏移是 `+8`。
2. **NA 的 Flags+Reserved 长度写错**：写成 1 + 4 = 5 字节（RFC 4861 是 flags 1 + reserved 3
   = 4），整个人工组包比分配的 72 字节多 2 字节 → `BufferOverflowException`。修复前 NA
   实际从未成功发出（被第 1 个 bug 遮住）。

两条都由 `Icmpv6ResponderTest` 锁死；把偏移改回 +4 或 reserved 改回 5 字节，用例立即红。

### 7.4 验证

```
testDebugUnitTest   801 tests / 0 skipped / 0 failures   (审计前 729)
ktlintCheck         ✅
detekt              ✅
lintDebug           ✅
assembleDebug       ✅
assembleDebugAndroidTest ✅
assembleRelease     ✅
```

### 7.5 W2 执行结果（2026-11-30，已完成）

| 类 | 新增用例 | 锁住的不变量 |
|---|---|---|
| `Socks5TunnelPluginTest` | 6 | 启动/停止、每次新凭据、SSH 失败回收、**启动中关闭自清理**、取消不折叠、isHealthy 跟随池 |
| `RoutingRuleEditorTest` | 5 | 行级改写、changed=false 不写、undo 快照、**Mutex 并发不丢规则**、replaceText |
| `RoutingTableStoreTest` | 5 | 快照组装、关闭态不解析、reset、**refresh/reset 串行**、并发 refresh 快照一致 |
| `JschTunnelChannelTest` | 8 | connect 成功/失败折叠、**transportAlive 跟随 Session**、disconnect 钩子恰好一次 |
| `PacketWriterTest` | 5 | IPv4/IPv6 头字段、id 单调、TCP 头、TCP 校验和（伪头+载荷） |

并发/竞态用例都做了"删掉 Mutex/关闭分支 → 用例红"的实测（RoutingRuleEditor、
RoutingTableStore、Socks5TunnelPlugin 各一组）。当前 786 用例全绿，六道门禁通过。

### 7.6 W3 执行结果（2026-11-30，部分完成）

已完成：

| 项 | 产物 | 用例 |
|---|---|---|
| 统计页筛选/排序 | 从 ViewModel 抽出纯函数 `DomainStatsView.kt` + `DomainStatsViewTest` | 10 |
| 复核页状态机 | `SuggestionReviewViewModelTest`：默认勾选/求交/只应用勾选/失败保留/撤销快照 | 5 |
| 挂死上限 | `Socks5BackpressureTest` 主用例加 `@Test(timeout = 60_000)`（历史 26min 挂死） | 门禁 |

仍未执行（需要独立 spike / 基础设施）：

- **覆盖度量**：Kover 0.9.x 与 AGP 9 的兼容性需先验证；JaCoCo 需确认只统计 JVM 单测。
  计划先"只报告不阻断"两周，再把 `domain/vpn` 设为阈值。
- **instrumented 回归**：nightly workflow 已删除；Keystore/Room 迁移（三类用例）改为发版前手工跑。
- **卫生门禁扩展**：条件断言 / 测试方法内 `Thread.sleep` 的 allowlist（当前规则只覆盖
  无争议的三类）。
- 其余 ViewModel（Log / MultiExit）的纯逻辑已间接由 `RoutingApplyDecision`、
  `SimpleRoutingPolicy`、`LogDomainParser` 覆盖，暂不再抽。

## 8. 自动化回归防线落地 (2026-11-30)

本轮把方案 §4 从"计划"变成可执行门禁:

| 门禁 | 文件 | 触发 | 失败条件 |
|---|---|---|---|
| 测试数量基线 | `scripts/test-baseline.json` / `check_test_baseline.py` | 每次 PR | `tests < 806` 或 `skipped > 0` |
| 覆盖率 ratchet | `scripts/coverage-baseline.json` / `check_coverage.py` | 每次 PR (JaCoCo) | 任一带基线包下降 >0.5pp, 或低于绝对下限, 或包消失 |
| 测试卫生 | `TestHygieneTest` | 每次 PR | 恒真/自比较/裸 assert/@Ignore/Assume/runCatching.isSuccess |
| 黄金快照 | `DataPlaneSnapshotTest` | 每次 PR | 快照文案逐字节变化 (必须显式更新) |
| 属性测试 | `PacketChecksumPropertyTest` | 每次 PR | 随机 IPv4/IPv6/TCP 校验和失配、查询 ID 越界 |
| 真机 instrumented | 手工 `connectedDebugAndroidTest -PuniversalApk` | 发版前 / 手动 | 用例失败 |
| flaky 重复 | 手工数据面用例 ×3 | 发版前 / 手动 | 任一轮失败 |
| 变异冒烟 | `scripts/mutation_smoke.py` | 手动 | 3 处定点变异存活或锚点漂移 |

覆盖率当前基线: overall 29.09%, 35 个包; 关键包 `domain/vpn` 75.8%、`routing` 95.9%、
`exit` 97.4%、`tunnel` 88.4%、`model` 95.4%。UI 仍接近 0 (见 §2 P1), 由后续 Compose/ViewModel
补测提升; ratchet 会阻止它继续下降。
