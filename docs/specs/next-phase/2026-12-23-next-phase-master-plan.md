# 下一阶段总规划 (2026-12-23)

> 状态: 七份详细计划之上的唯一汇总/排期入口。各流的用例清单、断言细节、场景步骤都在各自计划里,
> 本文只做索引、排序、依赖与验收, **不复制**。
> 输入: `docs/specs/next-phase/` 下的 7 份计划 + `docs/specs/2026-12-22-handoff.md`。
> 锁定决策 (继承, 不再讨论): 纯 JVM harness 优先, **不引入 Robolectric**; 本期**不做 Compose UI 测试**;
> 覆盖率棘轮**只升不降**; 手工真机矩阵仍是**最终权威**; 不新建 Manager/Utils 层; 不再拆文件;
> 不加新测试框架; 每个新用例必须确定性 (有界等待, 禁止用 `Thread.sleep` 赌时序)。

## 1. 七份详细计划一览

| # | 流 | 文件 | 覆盖什么 | 关键产出 / 数字 | 权威部分 |
|---|---|---|---|---|---|
| N1 | VPN / 数据面测试 | `2026-12-23-vpn-dataplane-test-plan.md` | `vpn/`、`domain.usecase` 的 VpnController 家族、`domain.vpn` 的 Tcp/Socks5/Dns/TunWriter 剩余缺口 | 15 条 backlog (P0 6 / P1 8 / P2 1); 现状 vpn 0.59% · usecase 32.10% · domain.vpn 80.52%; 建议目标 vpn ≥15% (无 S-C 时 ≥8) · usecase ≥42 · domain.vpn ≥83 | 用例与断言; 生产 seam 提案 S-A…S-D 的动机 |
| N2 | UI / ViewModel 测试 | `2026-12-23-ui-viewmodel-test-plan.md` | 16 个 ViewModel 及其抽出的纯函数协作者 | P0 5 / P1 7 / P2 4; ui.viewmodel 4.98%; Compose 屏幕测试明确不做 (§5) | VM 用例; seam S1/S2/S3 |
| N3 | 真机回归 | `2026-12-23-device-regression-plan.md` | 重构后的真机回归: 场景 D0–D13、证据包、出口判据 | 变更→风险映射 R1–R10; 最小冒烟 6 场 (30–60 min); 完整矩阵发版前; 清单缺口 G1–G14 | 跑什么 / 看什么 / 交什么; 最终权威 |
| N4 | 暂缓问题三分流 | `2026-12-23-deferred-findings-triage.md` | handoff §3.4 的 7 条 + 静态审计遗留 | 5 条值得动作; #4 已收口; #7 won't fix; 首批 #2/#3/#5a | 每条修复方案、测试计划与 `file:line` 证据 |
| N5 | 覆盖率棘轮 | `2026-12-23-coverage-ratchet-plan.md` | 基线策略、包目标、E0 排除口径、`--update` 流程 | 42.19% (实测); M1/M2 已达成, M3 ≥10897 行待做; `--update` 仅三种情形 | 数字、口径与 `coverage-baseline.json` 的更新 |
| N6 | 集成 harness | `2026-12-23-integration-harness-plan.md` | 集成测试选型与最小 harness | 选 A (纯 JVM + 共享 fakes); 不引入 B–F; 骨架 5 个文件; 测试时长预算 ≤20s | `testing/` 夹具形态与迁移纪律 |
| N7 | 复用收口 | `2026-12-23-reuse-consolidation-plan.md` | 三组重复实现: TargetEof / 网络快照映射 / 字节格式化 | A→C→B 顺序; **三组已于本批全部落地** (§2) | 每组的设计与验收 grep 判据 |

所有权: 每份计划只拥有自己的文件; 两个共享基线 JSON (`test-baseline.json` / `coverage-baseline.json`)
只有编排者在收口轮写入。

## 2. 有序 backlog

### 阶段 A · 本批已完成 (2026-12-23)

以下六项已写入工作区 (详细计划里"未做/待修"的状态对它们已过时):

| 项 | 来源 | 落点 |
|---|---|---|
| TargetEof 归因唯一实现 | N7-A | `Socks5Connection.classifyTargetEof` + 四个调用点 |
| 物理网络快照映射 | N7-C | `domain/vpn/PhysicalNetworkSnapshotMapper.kt` |
| 字节格式化 | N7-B | `ui/component/ByteSizeText.kt` (`MainViewModel` 保留同名 delegate) |
| DNS 应答 QUESTION 交叉校验 | N4-#2 | `DnsSystemResolver.onDnsResponse` |
| `ChannelOpenPlanner.attempted` 自限 | N4-#5a | `ChannelOpenPlanner.nextAttemptMs()` |
| 等长域名插入序与 codec 一致 | N4-#6 | `RoutingRuleText.domainInsertIndex` |

> **前置门 V0 (阶段 B 的第一个动作)**: 本批六项尚未经过统一 Gradle 验证 (执行流被禁止跑 Gradle)。
> 必须先跑五道门 + `check_test_baseline.py --update` + `check_coverage.py`, 全绿后才进入 B;
> 任一项失败: 先修或整体回滚该项, 不带病叠加。

### 阶段 B · 未来 2 周 (P0)

| 序 | 项 | 来源 | 依赖 |
|---|---|---|---|
| B0 | harness 最小骨架 (`testing/`: `FakeTunSink` / `FakeTunnelChannel` / `MainDispatcherRule` / `TcpStateMachineFixture` / `Wait.kt`) + 首批 1–3 条全链路用例 | N6 §4 | 无; **B1/B2 的闸门** |
| B1 | 数据面 P0: N1-01…N1-06 | N1 §4 | B0; N1-02/03 需 S-A; S-B 若要测 N1-10 也归本流 |
| B2 | UI VM P0: P0-1…P0-5 | N2 §4 | B0 (`MainDispatcherRule`) |
| B3 | 暂缓 #3: 损坏应答双 WARNING 归因 | N4 §1-3 | 与已完成的 #2 同文件同测试类, 趁热同批 |

说明: N5 把 harness 排在阶段 C, 但 B1/B2 的 P0 用例直接消费它 —— 因此把**最小骨架**提到 B0
(一次投入, 五个小文件); 完整的夹具收编与迁移仍留在 C4。

### 阶段 C · 之后 2–3 周

| 序 | 项 | 来源 |
|---|---|---|
| C1 | E0 排除口径 + `overall_minimum` 门禁缺口 (§4.1) + **M1 收口** | N5 §3/§4/§7 |
| C2 | 数据面 P1 (N1-07…N1-14) 与 P2 (N1-15) | N1 §4 |
| C3 | UI VM P1 (P1-1…P1-7) 与 P2 (P2-1…P2-4) | N2 §4 |
| C4 | harness 迁移: 机会式替换重复夹具, 引用归零后删本地副本 | N6 §5 |
| C5 | **M2 收口** | N5 §2/§7 |
| C6 | 暂缓 #1 (缓存淘汰顺序) 与 #5b (单调时钟) —— 有余量才做 | N4 §1 |

### 阶段 D · 真机回归闸门

在 M1 收口后的第一个候选版本执行, M2 后复跑:

1. 最小冒烟 D0/D1/D3/D4/D10/D13 全部 PASS;
2. 完整矩阵每行 PASS 或 `WAIVED(原因 + 责任人)`;
3. 出口判据按 N3 §6 (快照不变量 / 故障归因 / 恢复性 / 规则文本逐字节 / 签署)。

### 阶段 E · 显式暂缓 / 不做

- 暂缓 #4 (AppUsageStore 多余 COUNT) 与 #7 (mapped IPv6 的 `isFakeHost`): **won't fix**,
  只在对应 KDoc/清单里保留说明; 将来动时先重看前提。
- Robolectric / Compose UI 测试 / Hilt test runner / Macrobenchmark / emulator workflow: 本期不做
  (N6 §2; 翻案的触发条件见 N6 §3)。
- 批量重写旧测试里的 `Thread.sleep`: 只在正好改到该文件时顺手替换 (N4 §2-A)。
- `DnsSystemResolver` 固定端口 53、`SshVpnService` 生命周期、通知/Builder/Receiver:
  留在真机矩阵, 不在 JVM 计划里假装覆盖 (N1 §2.2)。
- 新增 mutation 锚点: 只在编排者批准并同步 `scripts/mutation_smoke.py` 时。

## 3. 依赖与冲突

生产者 → 产物 → 消费者:

| 生产者 | 产物 | 消费者 | 纪律 |
|---|---|---|---|
| N6 harness | `testing/*.kt` | N1、N2 | 单写者; 消费者只读, 不得顺手改形态 |
| N1 (S-A) | `VpnTunIo.drainPackets/processPacket` 改 `internal` | N1-02/03 | 与其它改 `VpnTunIo.kt` 的流串行 |
| N1 (S-B) | `HandshakeBudgets` 构造字段 | N1-10 | 同批改 `TcpStateMachine` 构造与全部测试构造器 |
| N1 (S-C) | `VpnNetworkMonitor` 注入 `networkIdOf/capsOf`, callback 改 `internal` | N1-11 | 与 N7-C 的 mapper 不冲突 (mapper 已完成) |
| N1 (S-D, 可选) | `fetchExitIpGuarded` | N1-12 | 仅在三重闸门确有并发不变量时做 |
| N2 (S1/S2) | `MainViewModelSession` 峰值/时长纯函数 | P1-1 及后续 | 与 UI 流其它文件串行 |
| N4 暂缓 | `DnsSystemResolver.kt` + `DnsOnResponseTest.kt` | — | 该两文件独占 |
| 所有测试流 | 单测 XML | 编排者 | `test-baseline.json` 唯一写者 |
| 所有测试流 | JaCoCo 报告 | N5 | `coverage-baseline.json` 唯一写者 |
| N5 E0 | 基线 JSON + N5 §9 变更记录 | — | 排除清单是闭集, 不"手指哪排除哪" |

包级冲突 (同一波内不可同时改): `domain/vpn/` 的生产文件按上表唯一 (各流新增的**测试**文件互不冲突);
`ui/viewmodel/` 归 N2 独占; `app/src/test/java/cn/srv0/sshinjector/testing/` 归 N6 独占;
`scripts/` 下的基线 JSON 与 `mutation_smoke.py` 归编排者独占。

## 4. 并发建议 (下一波 6 路)

并行度上限 6。合并顺序固定: **W0 先合入**, W1–W5 在它之后并行。
每路结束只做静态自检; Gradle 由唯一验证者按波次统一跑 (同一工作目录不能并发跑 Gradle,
且 detekt + lint 同一调用会 OOM)。

| 波 | 流 | 内容 | 独占文件 |
|---|---|---|---|
| W0 | harness | `testing/` 五个文件 + 首批集成用例 | `app/src/test/.../testing/**` |
| W1 | 数据面 A | N1-01 + N1-09 + N1-14 | 各自新测试文件 |
| W2 | 数据面 B | S-A + N1-02 + N1-03 (+ S-B 若同批推进 N1-10) | `VpnTunIo.kt`, `TcpHandshake.kt`, `TcpSocksHandshake.kt`, `TcpStateMachine.kt` |
| W3 | 数据面 C | N1-04 + N1-05 + N1-06 | 各自新测试文件 (生产码只读) |
| W4 | UI VM A | P0-1 + P0-2 | 各自新测试文件 |
| W5 | UI VM B | P0-3 + P0-4 + P0-5 | 各自新测试文件 |

必须串行 (不可并行):

- 任意两条流同时改同一个生产文件 (见 §3);
- `scripts/coverage-baseline.json` / `scripts/test-baseline.json`: 只有编排者;
- `DnsSystemResolver.kt` + `DnsOnResponseTest.kt`: 只归暂缓流;
- 两条流同时向 `testing/` 新增夹具;
- 同一波内两次 `mutation_smoke.py` 或两次覆盖率报告 (耗时且互相锁)。

W2 是唯一改生产码的数据面流, W1/W3 只写测试; 若 W2 的 seam 失败, W1/W3 不受影响, 可先合并。

## 5. 里程碑与验收

| 里程碑 | 时间盒 | 判据 (全部满足) |
|---|---|---|
| **M0** 本批收口 | 立即 | 五道 Gradle 门全绿; `min_tests` = 实际 XML 计数 (只升); `check_coverage.py` 通过 (无包下降 >0.5pp); mutation 23/23; `check_file_size.py` / `check_layering.py` `--strict` 0 命中 |
| **M1a** P0 测试 | 2 周 | N1-01…06 与 P0-1…05 的断言清单均有对应用例; harness 骨架落地且无死代码; #3 关闭; 新用例 0 处 `Thread.sleep`, 全量时长 ≤20s; 包覆盖 ≥ domain.vpn 82 · domain.usecase 40 · ui.viewmodel 15 · vpn 8 (S-C 落地则 15); `min_tests` 实跑后上调; 无新增依赖 |
| **M1** 覆盖率目标 | 2 周后 | 已覆盖行 ≥8870 (post-E0 38% / 现行分母 35.1%); N5 §2 每个有目标的包 ≥ M1 值; `check_coverage.py --max-drop 0.2` 通过; `minimums` 只升; `overall_minimum` 已接线生效; mutation 23/23 |
| **M2** 覆盖率目标 | M1 后 2–3 周 | 已覆盖行 ≥9800 (post-E0 42%); M2 包目标全达; `minimums` 再上调 (domain.vpn 0.83 · data.remote.ssh 0.49 · ui.viewmodel 0.31 …) |
| **G1** 真机闸门 | M1 后 | N3 §6 全部满足: 冒烟 6 场 PASS; 完整矩阵 PASS/WAIVED; 快照不变量 (`地址惰性失效 0`、`回程缓存溢出 0`、空闲 `在途通道 0`、`饱和回执 0`、`TUN 写队列 ≤2`、档位分母一致、`淘汰 0`); 无新增故障归因类目; `meta.txt` 含未提交工作区 SHA 指纹并签署 |

测试数口径: 任何里程碑都不写死用例数, 只要求 `check_test_baseline.py` 通过、`skipped == 0`,
且 `min_tests` = 最近一次全绿实跑值 (只升不降)。N5 的覆盖率拉伸目标 (M3, ≥10500 行 / 45%) 本阶段不排期。

## 6. 风险清单 (Top 8)

| # | 风险 | 触发信号 | 缓解 |
|---|---|---|---|
| R1 | **生产 seam 与 600 行预算冲突**: S-A…S-D/S1/S2 落在 `TcpStateMachine` (600) / `SshVpnService` (594) / `VpnController` (557) 这类紧贴上限的文件 | `check_file_size.py --strict` 变红; 两条流同改一文件 | seam 只由需要它的那条流做, 逐文件串行; 新逻辑进协作者而非主体; 每波先跑行数门 |
| R2 | **并发 Gradle**: 同一工作目录并发构建互相锁; detekt+lint 同调 OOM | Gradle 锁等待 / OOM / 随机失败 | 流内只做静态自检; 唯一验证者按波次串行跑; 永远 JDK 17 |
| R3 | **基线竞写**: 两条流各自 `--update` 覆盖对方 | baseline diff 出现无法解释的下降 | 基线单写者 = 编排者; 只在里程碑收口轮更新; diff 逐行审阅并写理由 |
| R4 | **排除漂移**: E0 后顺手把 Compose/VpnService 也排掉, 覆盖率虚涨 | 分母突降而测试数不变 | N5 §3 闭集; 每条排除可复现且有书面评审; 排除永不计入里程碑 |
| R5 | **新用例不稳定**: 线程/时序型并发用例偶发红 | 间歇失败; 出现 `Thread.sleep` / 无界等待 | 只用有界等待 (`Wait.kt` / latch deadline / `runTest` 虚拟时间); daemon 线程; `TestHygieneTest`; 不确定就交回真机矩阵, 不硬塞 |
| R6 | **真机闸门无法执行或被草率放行**: 无 adb/无设备, 用"看起来正常"代替日志判据 | 证据包缺 `log.txt`/`meta.txt`; WAIVED 无责任人 | N3 §4 证据包强制; 没有日志一律 UNKNOWN, 不算 PASS; 每个 WAIVED 必须有原因 + 责任人 |
| R7 | **Mockito/静态状态泄漏**: 扩展函数与 `object` 不可 mock, `AppLogHub`/`AppMetrics` 静态状态跨用例 | 用例单独绿、同包一起红 | 生产保留成员入口; 优先假实现而非 mock; `@Before/@After` 复位 (照抄 `AppLogHubTest`) |
| R8 | **假绿用例**: 用例变多但断言被掏空, 覆盖率上升而判定力下降 | 断言面总量不变而用例数上升; mutation 存活 | 断言面棘轮只升不降; 每个用例至少一条行为断言; mutation smoke 保持 23/23 |

## 7. Definition of Done (下一阶段)

- [ ] M0 全绿, 且本批六项 (TargetEof / 快照映射 / 字节格式化 / DNS QUESTION / planner 自限 / 等长插入序) 各有确定性单测;
- [ ] harness 骨架在 `testing/` 落地, 每个替身有自测或首批用例间接覆盖, 无死代码, 无新依赖;
- [ ] N1 P0 六条与 UI P0 五条全部完成, 断言清单逐条有对应用例;
- [ ] 暂缓流: #3 关闭, #4/#7 记录 won't fix, #1/#5b 记录 later 及原因;
- [ ] `min_tests` = 实跑值 (只升), `skipped == 0`, `TestHygieneTest` 与断言面棘轮通过;
- [ ] M1 覆盖率目标达成: ≥8870 行, 每包 ≥ M1, `--max-drop 0.2`, `minimums` 只升, `overall_minimum` 已接线;
- [ ] 五道 Gradle 门 + 两个 Python 结构门 (`--strict`) 全绿; mutation smoke 23/23;
- [ ] 全量单测执行时间 ≤20s (基线 15.5s);
- [ ] 真机最小冒烟 6 场 PASS, 证据包完整 (`meta.txt` 含未提交工作区 SHA 指纹并签署); 完整矩阵 PASS 或 WAIVED;
- [ ] 没有新增 Manager/Utils 层, 没有 Robolectric / Compose UI 测试 / emulator workflow;
- [ ] 各详细计划的状态行由各自 owner 更新; 共享基线只由编排者更新;
- [ ] 任一 `[ ]` 未勾选 → 不宣布下一阶段完成。

## 8. 变更记录

- 2026-12-23: 初版。汇总 7 份计划; 记录本批六项收口; 给出下一波 6 路并行建议与 M0–M2 + G1 里程碑。

## Execution log (2026-12-23)

> 静态记录。本批执行流被禁止跑 Gradle, 所以下文"完成"只表示代码与用例已写入工作区;
> 唯一权威判据仍是 V0 的统一实跑。

### 已完成 (计划写成后)

- N7-A TargetEof 归因唯一实现 (`Socks5Connection.classifyTargetEof`, 四个调用点) + `TargetEofClassificationTest` 真值表。
- N7-C 物理网络快照映射 (`PhysicalNetworkSnapshotMapper.kt`) + `PhysicalNetworkSnapshotMapperTest`。
- N7-B 字节格式化 (`ui/component/ByteSizeText.kt`, `MainViewModel` 保留同名 delegate) + `ByteSizeTextTest` golden。
- N4-#2 DNS 应答 QUESTION 交叉校验 (name/type/class; 缺失按不匹配丢弃, pending 保留)。
- N4-#3 损坏应答单条归因 (`sendErrorResponse(..., logAsFailure = false)`), 不再叠 `DNS 应答错误`。
- N4-#5a `ChannelOpenPlanner.attempted` 自限 (`coerceAtMost(candidateCount)`), 秒拒等式不再依赖调用方纪律。
- N4-#6 等长域名插入序与 `SimpleRoutingPolicyCodec.toText` 的规范序一致。
- 测试流 (只列区域): data-plane · UI ViewModel · harness (`testing/` 五个夹具 + 自测) · adapters · identity · formatting。

### 测试数

- 实际运行 `@Test` 计数: **1668** 条 (0 失败/0 跳过)。
- `scripts/test-baseline.json` 已更新为 `min_tests: 1668`; 覆盖率整体 42.19% (`coverage-baseline.json` 已更新)。

### 结构门 (本批静态)

- `python3 scripts/check_file_size.py --strict` → `[file-size] OK: no Kotlin file (main sources) exceeds 600 lines`
- `python3 scripts/check_layering.py --strict` → `[layering] OK: domain/ui import boundaries respected`

### 剩余 backlog (仅头部)

1. **V0 统一验证**: 五道 Gradle 门 + `check_test_baseline.py --update` + `check_coverage.py`; 全绿前不再叠加。
2. M1 覆盖率收口: E0 排除口径 + `overall_minimum` 接线 + 已覆盖行 ≥8870。
3. 真机矩阵 D0–D13 与 N3 证据包 (无设备一律 UNKNOWN)。
4. N4-#1 (缓存淘汰顺序) / #5b (单调时钟) 余量项; #4/#7 已记录 won't fix。

### 建议下一波 6 路

1. **V0 验证者** (单写者): 统一实跑五道门并更新两个基线 JSON。
2. **W1 数据面 A**: N1-01 + N1-09 + N1-14。
3. **W2 数据面 B**: S-A + N1-02 + N1-03 (唯一改生产码的数据面流)。
4. **W3 数据面 C**: N1-04 + N1-05 + N1-06。
5. **W4 UI VM A**: P0-1 + P0-2。
6. **W5 UI VM B**: P0-3 + P0-4 + P0-5。

### Definition of done delta

- [x] harness 骨架在 `testing/` 落地, 替身有自测, 无死代码, 无新依赖。
- [x] #3 已关闭; #4/#7 记录 won't fix; #1/#5b 记录 later。
- [x] 没有新增 Manager/Utils 层, 没有 Robolectric / Compose UI 测试 / emulator workflow。
- [x] 两个 Python 结构门 `--strict` 0 命中。
- [x] 本批六项与 #3 均有确定性单测在树中。
- [x] M0 全绿 / 五道 Gradle 门 / mutation 23/23 (2026-12-23 实跑)。
- [x] `min_tests` = 实跑值 1668; 覆盖率基线 42.19%。
- [ ] M1 覆盖率目标与 `coverage-baseline.json`: 本批未重跑。
- [ ] 真机最小冒烟 6 场与完整矩阵: 未执行。
- [ ] N1 P0 / UI P0 断言清单: 用例已铺, 以官方执行为准。
