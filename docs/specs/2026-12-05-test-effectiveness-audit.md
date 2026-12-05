# 测试用例有效性审计报告 (2026-12-05)

> 审计对象: `app/src/test` 124 个文件 / 813 个 JVM 单测 + 13 个 androidTest (审计后按 §5 补测到 **126 个文件 / 828 个单测**)。
> 审计方式: 静态假绿扫描 + 全量真跑 + 变异测试 + 分档覆盖率 + 测试↔源码漂移 + 并发可靠性 + 门禁完整性。
> 本文档同时是后续补测的执行清单 (见 §7)。

## 0. 结论摘要

**不是"假测试套件": 数据面核心防线真实有效。但"813 全绿"会高估整体质量 —— 连接编排层几乎零覆盖, 且若干书面目标未达标、未设门槛。**

| 维度 | 结论 | 评分 |
|---|---|---|
| 假绿/恒真断言 | 干净 (0 个无断言用例, 0 个真 `@Ignore`/`Assume`) | 4.5/5 |
| 测试↔源码漂移 | 低 (无编译失败、无已删 API、无旧语义残留断言) | 4/5 |
| 变异杀伤力 | 强 (内置 3/3 命中; 追加 FIN/RST 变异精确命中) | 4.5/5 |
| 关键不变量覆盖 | 8/10 有对应用例; 1 条完全缺失; 1 条只测纯策略不测接线 | 3.5/5 |
| 与书面目标一致性 | **明显不符** (3 个覆盖率目标未达标且未设门槛) | 2.5/5 |
| 并发/挂死可靠性 | 良好 (daemon + 有界等待为主), 个别伪装 sleep | 4/5 |
| CI 门禁完整性 | 强 (真跑 + XML 断言 + 数量基线 + 覆盖 ratchet + 夜间 androidTest + 变异冒烟) | 4.5/5 |

### 实测证据

- `./gradlew testDebugUnitTest --rerun-tasks` → **813 tests / 0 skipped / 0 failures (42s)**; 补测后 **828 tests / 0 skipped / 0 failures / 126 个结果文件**, `scripts/test-baseline.json` 已上调到 828。
- `python3 scripts/mutation_smoke.py` → **3/3 mutation caught**。
- 追加变异: `TcpStateMachine.kt` 的 `if (graceful) FIN else RST` 改为恒 `RST` → `TcpCloseBannerTest` 的 2 条 clean-EOF 用例精确失败, RST 用例保持通过。
- `TestHygieneTest` 仅命中扫描器自身字符串, 真实用例 0 违规。

## 1. 检测方法与结果

| # | 检测方式 | 结果 |
|---|---|---|
| 1 | 恒真/自比较/无断言/条件断言/吞异常扫描 | 0 恒真、0 无断言、0 真 `@Ignore` |
| 2 | 全量单测真跑 (`--rerun-tasks`) | 813/813 通过 (补测后 828/828) |
| 3 | 内置变异冒烟 | 3/3 命中 |
| 4 | 追加定向变异 (关闭语义 FIN/RST) | 命中, 区分准确 |
| 5 | 分档覆盖率 (JaCoCo per-class) | 数据面 ~70%, 编排层 ~0% |
| 6 | 测试↔源码漂移 | 无漂移错误; 少量注释仍写旧 `graceful` |
| 7 | 并发/挂死可靠性 | 绝大多数有界+daemon; 1 处恒真 sleep |
| 8 | CI/基线/门禁一致性 | 门禁真实; 但目标门槛漏掉 3 个包 |

## 2. 正面证据

1. 关键数据面用例"改坏必红": 内置 3 处变异 + 追加 FIN/RST 变异全部被杀。
2. 卫生门禁无真实违规: 无恒真、无自比较、无裸 `assert`、无 `@Ignore`/`Assume`。
3. 无"空壳用例": 未发现只调用生产代码不写断言的用例。
4. 并发用例规范: `Socks5BackpressureTest` 30s deadline + `fail()`; `SshIoDispatcherTest` 两段式闩锁; 假服务端线程 `isDaemon = true`; `await` 基本带超时。
5. CI 不是"绿但没跑": XML 断言 (`tests>0 && failures==0`) + 数量基线 + 覆盖 ratchet + PR 编译 androidTest + 夜间真跑 + 变异冒烟。

## 3. 问题清单

### P1 — 与目标不符 / 真实防线缺口

- **P1-1 编排层几乎零覆盖**: `VpnController` 1/1133 (0.1%)、`SshVpnService` 0/667 (0%)、`MainViewModel` 0/258 (0%); `JschSshClient` 20.4%、`DnsInterceptor` 49.8%。连接/断开/重连/会话生命周期/网络切换接线全在 0% 区。→ **2026-12-05 部分落地**: `disconnect()` / `forceReset()` 与 `connect()` 失败路径已有真实 `VpnController` + Mockito 假协作者的编排测试 (见 §7), `autoReconnect()` / `SshVpnService` 生命周期仍待补。
- **P1-2 覆盖率目标未达标且未设门槛**:
  | 包 | 方案目标 | 实际 | 强制门槛 |
  |---|---|---|---|
  | `domain.vpn` | 90% | 75.91% | 70% |
  | `domain.usecase` | 80% | 12.19% | 无 |
  | `ui.viewmodel` | 70% | 4.98% | 无 |
- **P1-3 DNS 会话代际完全无用例**: `sessionGeneration` / `resetSessionState()` / 旧应答丢弃 / 成功答案缓存均无测试。
- **P1-4 远端解析机制无守卫**: 回退到 `exec getent` 不会红。
- **P1-5 上游 DNS 排除 VPN 网络未测**: `TRANSPORT_VPN` 过滤 (真实黑洞修复) 无单测。**抽出纯函数时又发现一个真 bug**: 旧代码 `partition { it.contains(':') }` 把 IPv6 那一半命名成 `v4` 并先 `addAll`, 与注释/AGENTS 的"v4 先于 v6"相反; 而 `systemDnsServers.firstOrNull()` 正是非 A/AAAA 回退实际使用的那一条 → 已改为 v4 真正在前 (`SystemDnsNetwork.kt`)。
- **P1-6 网络切换"闸门先于去重"只测纯策略**: `SshVpnService` 接线 0% 覆盖。
- **P1-7 UDP 非 53 丢弃按端口归因未测**: 只有 IPv6 校验和用例。

### P2 — 弱断言 / 名不副实

- `TcpExitSelectionTest.kt:92` 恒真 `assertTrue(awaitUntil(1500){false}.not())` (伪装 sleep)。
- `AppMetricsSummaryOnceTest` 只断言 `isNotEmpty()`。
- `ResourceProfileTest` 未钉住审计值 48/96/144、300/400/500。
- `JschAlgorithmWhitelistTest` 未断言 `ssh-rsa` 被排除。
- `TuningAdvisorTest.kt:40` 期望值取自生产 `preset()`。✅ 已改为字面量 `144` (与档位定义一起漂移时用例会红)。
- `ServerProvisionerTest.kt:321` 仅作循环守卫。✅ 已补「流程确实上传了 setup 脚本」断言, token 检查不再可能扫到无关命令。
- `PacketChecksumPropertyTest` / `PacketWriterTest` TCP 校验和自指 (已由 `ChecksumCalculatorTest` 独立实现兜底)。

### P3 — 门禁盲点 / 文档漂移

- `TestHygieneTest`: `assertTrue(true)` 仅字面量; 自比较漏 `foo()`/3 参数/多行; `runCatching…isSuccess` 仅单行; 跳过自身与注释行; 不查无断言/条件断言。
- `AGENTS.md` 架构段仍写 `max=128`, 实际 `SshIoDispatcher.MAX_THREADS=176` —— **已修正** (保留 `上限 128→176` 的历史说明)。
- `coverage-baseline.json` overall 28.41% vs 方案 §8 的 29.09%。
- `TcpCloseBannerTest` / `TcpWindowGateTest` 注释仍提旧 `graceful` / `synAckSeq`。✅ 已改为 `TargetEof.LOCAL_ABORT` / `synAckWritten` 的真实语义 (`synAckSeq` 字段本身仍在用, 只修了把它当闸门的旧说法)。

## 4. 10 条关键不变量映射

| # | 不变量 | 对应用例 | 判定 |
|---|---|---|---|
| 1 | 上行/回程字节与 seq/ack 配对 | `TcpWindowGateTest`、`PacketWriterTest` | ✅ |
| 2 | `pendingReturn` 入队/flush/溢出 | `TcpWindowGateTest:464/514` | ✅ |
| 3 | `markEstablished` + close + 假 IP 配对 | `TcpEstablishedGuardTest`、`TcpWindowGateTest:548/626` | ✅ |
| 4 | 关闭语义 FIN / SESSION_LOST RST / LOCAL_ABORT RST | `TcpCloseBannerTest` | ✅ |
| 5 | relay 三种退出路径恰好上报一次 | `Socks5RelayExitTest`、`TcpCloseBannerTest:235` | ✅ |
| 6 | 假 IP 生命周期 | `DnsInterceptorTest`、`TcpWindowGateTest` | ✅ |
| 7 | 背压单槽 + OP_READ 原子性 | `Socks5BackpressureTest`、`Socks5ConnectWindowTest` | ✅ |
| 8 | DNS 假 IP 无符号 clamp + 会话代际 | clamp ✅ / **代际 ❌** | ⚠️ |
| 9 | 迁移链 | `MigrationSqlTest`、`AppDatabaseVersionTest` | ✅ |
| 10 | 网络切换闸门 + 去抖 | 纯策略 ✅ / **接线 ⚠️** | ⚠️ |

## 5. 执行清单 (本次落实)

| 项 | 动作 | 状态 |
|---|---|---|
| P1-3 | `DnsInterceptorTest` 补会话代际丢弃 / 成功缓存 / reset 清空 | ✅ |
| P1-4 | 新增 `RemoteResolveMechanismGuardTest` (direct-tcpip, 禁止 exec/getent) | ✅ |
| P1-5 | 抽出纯函数 `orderSystemDnsServers` + 新增 `SystemDnsOrderingTest` | ✅ |
| P1-7 | `UdpRelay` 暴露端口分布 + `UdpRelayTest` 补 443/53 归因 | ✅ |
| P2 | 修 `TcpExitSelectionTest` 恒真 sleep | ✅ |
| P2 | `ResourceProfileTest` 钉住档位审计值 | ✅ |
| P2 | `JschAlgorithmWhitelistTest` 断言 `ssh-rsa` 不在白名单 | ✅ |
| P2 | `AppMetricsSummaryOnceTest` 断言归因内容 | ✅ |
| P3 | `TestHygieneTest` 扩展正则 (空白恒真 / 3 参数自比较 / 多行吞异常) | ✅ |

本轮新增 15 条用例 (`DnsInterceptorTest` +4 / `SystemDnsOrderingTest` +5 /
`RemoteResolveMechanismGuardTest` +2 / `UdpRelayTest` +2 / `ResourceProfileTest` +1 /
`JschAlgorithmWhitelistTest` +1), 总数 813 → **828**; `ktlintCheck` / `detekt` / `lintDebug` 全绿,
`check_test_baseline.py` 上调到 828, `check_coverage.py` 通过 (35 包, overall 28.79%)。

仍未执行 (明确): P1-1 编排层 (需 Hilt/状态机重构或 Robolectric 测试运行器)、P1-6 接线、
提高覆盖率门槛 (需产品决定是否接受 UI 大量低覆盖代码)。

## 6. 复现命令

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew testDebugUnitTest --rerun-tasks
python3 scripts/mutation_smoke.py
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew createDebugUnitTestCoverageReport -Pcoverage
python3 scripts/check_coverage.py
```

## 7. P0 进展 (2026-12-05 续)

编排层不做整块网关重构, 先落**可安全切片**: 把生产里已经存在、但混在 Android 回调里的
决策/顺序抽成纯逻辑, 再接回原路径。

| 切片 | 产物 | 覆盖 |
|---|---|---|
| SSH 池失败退避 | `PoolFailReconnectDecision.kt` (`decidePoolFailReconnect`) | `PoolFailReconnectPolicyTest` 9 条: 首次失败 / 窗口内补跑 / 恰好到点 / 时钟回拨 / 非正窗口 |
| 会话清理顺序 | `SessionTeardown.kt` (`disconnect()` 与 `forceReset()` 共用) | `SessionTeardownTest` 5 条: 全序 / 单步失败不跳过 / 错误归因 / 取消上抛 / 落盘前后各一次 |
| 接线守卫 | `SessionTeardownWiringTest` | 两条路径都调 `runSessionTeardown()`; `forceReset()` 不得重新内联清理步骤 |
| 候选排序去重 | `ChannelCandidateOrdering.kt` (`createDirectChannel` 与 `resolveIps` 共用) | `ChannelCandidateOrderingTest` 7 条: 过滤 / 超时后置 / 30s 边界 / 活跃数升序 / 稳定排序 / 组内排序 / 不改入参 |
| 变异锚点 | `scripts/mutation_smoke.py` 3 → 6 条 | 新增退避边界 / after-flush 删除 / 超时后置失效, 断言新用例真的变红 |
| P2 收尾 | 自指断言 / 循环守卫 / 旧注释 | `TuningAdvisorTest` 期望值改字面量 144; `ServerProvisionerTest` 补 setup 脚本上传断言; `TcpCloseBannerTest`/`TcpWindowGateTest` 注释改为 `TargetEof.LOCAL_ABORT`/`synAckWritten` |
| DnsInterceptor 入口/分支 | `DnsInterceptorTest` +8 | 非 QUERY / 错误 rcode / 无问题段 / 畸形包 / 广告 A 与 AAAA / IPv6 假 IP / 非 A·AAAA 无系统 DNS |
| DNS 模式纯函数 | `MainViewModelKt` (`nextDnsMode` / `dnsModeLabel`) | `MainViewModelFormatTest` +3: 四模式轮转 / 每种模式对真实 `strings.xml` 文案 / 未知模式回退; 行覆盖 1/9 → 9/9 |
| 远端解析候选遍历 | `RemoteResolvePlanner.kt` (`probeCandidates` 的决策部分) | `RemoteResolvePlannerTest` 8 条: 首个成功 / 会话×DNS 轮换 / 全 Unavailable 取最后 detail / Failed 不陪跑 / 无响应 / 总预算耗尽 / 单候选被剩余预算封顶 / 零候选 |
| 开通道候选循环 | `ChannelOpenPlanner.kt` (`createDirectChannel` 的账本/归因, 含 `classifyFailure`) | `ChannelOpenPlannerTest` 10 条: 份额 / 剩余预算 / 硬顶 / 预算耗尽不计次 / 迟滞边界 / 全秒拒 / 有迟滞不算秒拒 / 提前 break / 目标层失败 / 四类会话死亡证据 |
| 往返探活归因 | `RoundTripProbe.kt` (`verifySessionRoundTrip` 的黑洞判据) | `RoundTripProbeTest` 6 条: 2.5s 边界 / 秒级 exec 被拒**不是**黑洞 / timeout 文案大小写 / 慢失败 / 自定义阈值 |
| 生命周期编排 (P1-1 切片) | `VpnControllerLifecycleTest` (真实 `VpnController` + Mockito 假协作者) | 5 条: `disconnect()` 全序 + DNS 会话作废 / `stopAll` 抛异常仍完成后续清理 / `forceReset()` 从非终态回 Disconnected / `connect()` 隧道失败后完整清理 / 重复连接拒绝。**未引入 Robolectric** |

同时修掉一处真实漂移: `forceReset()` 旧实现没有 `resource.usage.flush()`, 强制断开 (看门狗
超 3s 兜底路径) 会丢失本会话用量统计; 现在两条路径共用同一份清理段。

总数 828 → **891**; `ktlintCheck` / `detekt` / `lintDebug` 全绿; 基线上调到 891。
覆盖率 **30.58%** (35 包; `domain.usecase` 13.6% → **31.4%**, `data.remote.ssh` 26.6% → 28.7%,
`DnsInterceptor` 57.1% → 64.7%, `MainViewModelKt` 1/9 → 9/9)。

仍未执行 (明确): `VpnController.connect()` / `SshVpnService` 生命周期整链的端到端测试
(仍需 `VpnServiceGateway` + Robolectric/Hilt runner), 以及 `domain.usecase` / `ui.viewmodel`
的覆盖率绝对下限。
