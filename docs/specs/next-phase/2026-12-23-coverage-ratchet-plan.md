# 覆盖率棘轮计划 (下一阶段)

> 日期: 2026-12-23 · 范围: `scripts/coverage-baseline.json` 的棘轮策略、包目标、排除口径与更新流程。
> 数据源: 2026-12-23 的 JaCoCo 报告 `app/build/reports/coverage/test/debug/report.xml`
> (对应 1258 用例全绿的 `testDebugUnitTest`) 与 `scripts/coverage-baseline.json`。
> 同轮对等计划 (本目录): VPN 数据面计划、UI/ViewModel 计划、集成测试计划 —— 文件名以本轮实际落盘为准。
> **本计划只定数字、口径与归属, 不列具体用例**: 用例清单一律由上述计划各自维护, 这里只引用, 不复制。

## 0. 锁定决策

1. **只升不降**: 基线里任何包的比例与 `minimums` 只允许上调。
2. **`--update` 只用于真实的口径变化**: 包归属被拆分/合并/删除、工具链升级改变计数语义、
   或经评审批准的生成代码排除 (E0)。每种都要在提交信息与本文件 §9 里写明理由。
3. **绝不以 `--update` 掩盖真实测试缺口**: "某包变低是因为没测试" 不是理由;
   只有 "同一批代码换了包名/口径" 才是。
4. 沿袭 2026-11-30 测试覆盖方案 §6: **覆盖率只是趋势指标, 禁止为了数字写无断言用例**。
   本计划取代该文件 §8 的数值基线 (29.09%), 不取代其反作弊原则。

## 1. 当前基线 (2026-12-23)

Overall **32.64%** = 8252 / 25282 行 (JaCoCo LINE, 37 个包)。现行分母下 1pp ≈ 253 行。

| 组 | 行数 | 覆盖 | 占比 | 说明 |
|---|---:|---:|---:|---|
| domain (强) | 8463 | 6292 | **74.35%** | 8 个包; 纯逻辑主战场 |
| data (混合) | 4725 | 1443 | **30.54%** | 实体/转换器 100%, DAO 生成代码 0% |
| vpn / 数据面 (很低) | 1016 | 6 | **0.59%** | `vpn` 服务编排; 数据面协作者另见判读 |
| ui (很低) | 10629 | 511 | **4.81%** | ViewModel 4.98%, 其余以 Compose 为主 |
| di / 根包 / Hilt 生成 | 449 | 0 | **0.00%** | 手写模块仅 20 行, 其余是生成代码 |
| **合计** | **25282** | **8252** | **32.64%** | |

逐包 (数字 = 行覆盖; 粗体 = 本轮关注):

| 组 | 包: 占比 |
|---|---|
| domain | model 95.47 · obs 84.13 · repository 71.43 · usecase **32.10** · vpn 80.52 · vpn.exit 97.44 · vpn.routing 93.04 · vpn.tunnel 89.43 |
| data | local 71.21 · local.converter 100 · local.dao **0.00** · local.database 11.50 · local.entity 100 · local.preferences **11.57** · remote.config 85.79 · remote.ssh **33.14** · remote.tunnel 60.83 · repository 70.59 |
| vpn | vpn **0.59** |
| ui | ui 11.49 · biometric 6.98 · component 1.55 · locale 0 · navigation 0 · screen.dashboard 1.98 · screen.keymanager 0 · screen.routing 1.85 · screen.server 15.38 · screen.settings 3.28 · screen.whitelist 2.78 · theme 0 · viewmodel **4.98** |
| 其它 | 根包 0 · di 0 · hilt_aggregated_deps 0 · dagger.hilt.internal.* 0 |

最大的行池 (即分母的构成): `domain.vpn` 5694 (22.5%) · `ui.screen.settings` 3533 (14.0%) ·
`data.remote.ssh` 1931 (7.6%) · `ui.screen.server` 1736 (6.9%) · `domain.usecase` 1402 (5.5%) ·
`ui.screen.routing` 1350 · `data.local.dao` 1343 · `vpn` 1016。

判读:

- **报告混着生成代码与手写代码**: `data.local.dao` 的 1343 行全是 Room 生成的 `*_Impl`;
  根包 382 行里手写的 `SshInjectorApplication` 只有 18 行, 其余是 Dagger/Hilt 组件;
  `ComposableSingletons*` 另有 655 行生成代码 (本计划**不**排除它们, 见 §3)。
- **domain.vpn 已经 80.52%**: 剩余 1109 行缺口集中在数据面协作者
  (`TcpUplinkKt` 43.82 · `TcpHandshakeKt` 57.07 · `Socks5RelayKt` 58.41 · `TcpDiagnosticsKt` 52.91 ·
  `DnsSystemResolverKt` 40.49 · `PacketProcessor` 51.69) —— 不是逻辑不行, 是这些路径难以构造。
- **UI 的 0% 主要是 Compose**: ui 共 10629 行, ViewModel 863 + 各 screen 包里的 VM/纯逻辑约
  1 千余行, 其余约 8.5 千行以 Composable/主题/导航为主, JVM 单测没有 Compose 运行时。
- **vpn 包 (0.59%)** 是 Android Service 编排; 其中可单测的策略早已抽到 domain
  (`PoolFailReconnectDecision` / `NetworkSwitchDecider` 等) 并有测试。

## 2. 里程碑与每包目标

里程碑用**已覆盖行数**判定, 不用百分比判定 —— 这样 E0 (排除生成代码) 批不批都不会改变目标本身。
百分比列同时给两种口径: post-E0 (分母 ~23340) 与现行分母 (25282)。

| 里程碑 | 已覆盖行 (判据) | post-E0 overall | 现行分母下 | 工期 (专注投入) |
|---|---:|---:|---:|---|
| 现状 | 8252 | 32.64% (现行口径) | 32.64% | — |
| **M1** | **≥ 8870** (+618) | **38%** | 35.1% | 1–2 周 |
| **M2** | **≥ 9800** (+930) | **42%** | 38.8% | 2–3 周 |
| 拉伸 M3 | ≥ 10500 (+700) | 45% | 41.5% | 本阶段不排期 |

每包目标 (M1 / M2; "无目标" = 留在基线里受 0.5pp 回归保护, 但本轮不上调):

| 包 | 现在 | M1 | M2 | 用例归属 |
|---|---:|---:|---:|---|
| domain.vpn | 80.52 | 82 | 85 | VPN 数据面计划 |
| domain.usecase | 32.10 | 40 | 52 | VPN 数据面计划 |
| domain.obs | 84.13 | 86 | 88 | 本计划 (StrictModeReporter 等纯逻辑) |
| domain.model | 95.47 | 96 | 96 | 维持 |
| domain.vpn.routing | 93.04 | 93.5 | 94 | 维持 |
| domain.vpn.exit | 97.44 | 97.5 | 97.5 | 维持 |
| domain.vpn.tunnel | 89.43 | 90 | 91 | 维持 |
| domain.repository | 71.43 | 75 | 85 | 本计划 |
| data.remote.ssh | 33.14 | 40 | 51 | 本计划 (密钥编解码纯逻辑 + 假 Session) |
| data.repository | 70.59 | 76 | 80 | 本计划 |
| data.local | 71.21 | 75 | 78 | 本计划 |
| data.remote.tunnel | 60.83 | 65 | 70 | 本计划 |
| data.remote.config | 85.79 | 88 | 90 | 本计划 |
| data.local.preferences | 11.57 | 20 | 35 | 本计划 (需假 SharedPreferences) |
| data.local.entity / converter | 100 | 100 | 100 | 锁 100 |
| ui.viewmodel | 4.98 | 15 | 33 | UI/ViewModel 计划 |
| ui.screen.server | 15.38 | 17 | 20 | UI/ViewModel 计划 (只算 VM/校验器) |
| ui.screen.settings | 3.28 | 5 | 7 | UI/ViewModel 计划 (只算 VM/纯逻辑) |
| ui.screen.dashboard | 1.98 | 3 | 4 | UI/ViewModel 计划 |
| ui.screen.routing | 1.85 | 3 | 4 | UI/ViewModel 计划 |
| ui.screen.whitelist | 2.78 | 4 | 5 | UI/ViewModel 计划 |
| ui.biometric | 6.98 | 8 | 9 | 本计划 (GateAction 纯逻辑) |
| vpn | 0.59 | 无目标 | 无目标 | 集成测试计划 + 真机矩阵 |
| Compose-only (theme/navigation/component/keymanager/各 screen 的 Composable) | 0–11 | 无目标 | 无目标 | 集成/手测 (JVM 上不执行) |
| di / 根包 / hilt_aggregated | 0 | 无目标 | 无目标 | Hilt 生成已由 E0 排除; 手写模块不设目标 |

算术自检: M1 各包增量合计 ≈ 620 ≥ 618; M2 增量合计 ≈ 934 ≥ 930。目标是**下限**, 不是分配额:
某个包超额可以补另一个包的缺口, 但 §6 要求每个有目标的包单独达标。

**minimums** (绝对下限, 与 0.5pp 回退门禁互补): 一律不下调。M1 收口按 "目标 − 2pp" 上调, 例如
`domain.vpn` 0.70 → 0.80, 新增 `data.remote.ssh` 0.38、`data.repository` 0.74、`ui.viewmodel` 0.13;
M2 再上调 `domain.vpn` 0.83、`data.remote.ssh` 0.49、`ui.viewmodel` 0.31。

工期说明: 上面的周数是**专注投入**的容量估计 (约 620 / 930 行 ≈ 12 / 18 个测试类),
依赖三个对等计划并行推进; 不是日历承诺, 也不含真机回归。

## 3. 排除策略 (E0, 一次性口径修正)

原则: **只有 "代码生成器产出 + JVM 上按构造不可执行" 的类才可排除**; "难测"、"UI 太慢"、
"服务需要真机" 都**不是**排除理由。排除是会计动作, **不算里程碑、不写进进度**, 且只做一次。

| 模式 | 行数 (约) | 理由 |
|---|---:|---|
| `hilt_aggregated_deps/**`, `dagger/hilt/internal/**` | 47 | KSP 生成的聚合索引, 无行为 |
| `**/Hilt_*`, `**/*_HiltComponents*`, `**/Dagger*`, `**/*_Factory`, `**/*_MembersInjector`, `**/*_GeneratedInjector` | 416 | Hilt/Dagger 生成的组件与工厂; DI 图正确性由编译期保证 |
| `**/data/local/dao/*_Impl*` | 1326 | Room 生成的 DAO 实现; JVM 无 Android SQLite, 行为由集成测试计划覆盖 |
| `**/data/local/database/AppDatabase_Impl*` | 152 | Room 生成的数据库实现 |

预期效果: 分母 25282 → ~23340, overall 32.64% → ~35.35%, **已覆盖行数不变 (8252)**。
之后 `data.local.dao` 只剩 17 行手写 DAO 接口, 根包只剩 18 行手写 Application 代码,
`data.local.database` 从 11.50% 跳到 ~96% (只剩 `MigrationSql`) —— 这些跳变是 E0 的预期形态,
`--update` 审阅时必须逐条对上。

明确**不**排除 (留在分母里, 只标 "无目标"):

- **Compose 屏幕与 `ComposableSingletons*`** (655 行生成, 但属于 UI 面): 排除等于把
  "手写 UI 没有测试" 藏起来; 宁可数字难看, Compose 测试交给集成测试计划。
- `vpn/**` (SshVpnService 及协作者): 手写编排代码, 只能由集成测试与真机矩阵覆盖。
- `di/**` 手写模块 (20 行) 与 `SshInjectorApplication` 的手写行。
- `data.local.preferences`、`data.remote.ssh` 等任何 "只是还没测" 的包。

后续新增排除必须同时满足: ① 模式可从 codegen 复现 (不是临时挑类); ② 在 JVM 上不可执行;
③ 其行为已在别处覆盖或有书面说明; ④ 本文件 §3 与 §9 各加一条。任何一条不满足即驳回。

## 4. 更新策略与命令

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
./gradlew createDebugUnitTestCoverageReport -Pcoverage   # 报告: app/build/reports/coverage/test/debug/report.xml
python3 scripts/check_coverage.py                        # CI 口径 (max-drop 0.5pp)
python3 scripts/check_coverage.py --max-drop 0.2         # 里程碑验收口径 (更严)
python3 scripts/check_coverage.py --update               # 仅 §4.2 的三种情形
```

CI 已在 `lint-and-test` 里跑前两步 (`ci.yml:126-129`), 本计划不需要改 CI。

### 4.1 已知缺口: overall 不参与校验

`check_coverage.py` 只校验 `packages` 与 `minimums`, `overall_line` 只写不读 (第 96-112 行) ——
"总覆盖率 42%" 目前没有任何门禁在守。M1 之前补: 基线新增可选 `overall_minimum`,
脚本按只升不降校验; `--update` 必须原样保留该字段 (现在 update 只保留 `minimums`, 见第 72-76 行)。
在此之前, 里程碑判据以 §2 的逐包目标为准。

### 4.2 允许 `--update` 的三种情形

1. **E0 或后续获批的生成代码排除** (§3)。
2. **包归属变化**: 拆分/改名/迁移让同一个类从 A 包到 B 包。要求更新后手动比对 JSON,
   每个下降的包都列出 "哪些行搬去了哪个包", 且总量不减少。
3. **工具链变化**: AGP/JaCoCo 升级改变计数语义 (lambda 内联、类名后缀等), 附报告 diff 说明。

其它情况一律**不 update**。特别是: 新测试没写、包被删、功能删除导致行数变少时, 先查
`git log` 与报告确认不是测试缺口; 是缺口就补测试, 不是缺口就在提交信息里写清原因。

### 4.3 update 操作协议

1. 树必须干净: `testDebugUnitTest` 与五道门全绿。
2. 运行 `python3 scripts/check_coverage.py --update`。
3. `git diff scripts/coverage-baseline.json` 逐行审阅: 每个下降/消失的包都要有 §4.2 的理由,
   审阅结论写进提交信息与本文件 §9。
4. 同一提交里不得下调任何 `minimums` (脚本会保留旧值; 手改即违规)。
5. 新包在第一次 `--update` 后才进入基线 (此前回归不被检查) → 里程碑收口必须 update 一次。

## 5. 与其它计划的协作

| 计划 | 本计划对它的依赖 | 不重复的部分 |
|---|---|---|
| VPN 数据面计划 (本目录) | domain.vpn 82/85、domain.usecase 40/52 的增量来自它的用例 | 用例、不变量、复现步骤全在它那里 |
| UI/ViewModel 计划 (本目录) | ui.viewmodel 15/33; 各 screen 包只算 VM 与纯逻辑 | Compose 组件测试不在任何一侧 |
| 集成测试计划 (本目录) | 解释 vpn / Compose / Room DAO 为何在本报告里恒低: 判据是 instrumented/真机, 不是 JVM 行覆盖 | 设备矩阵、androidTest 用例清单 |
| `docs/specs/2026-11-30-test-coverage-plan.md` | 沿用其 §6 反作弊口径; 本计划取代 §8 的数值基线 | 旧的三波路线已完成 |

写入纪律: 别的计划新增用例后, 只在本文件 §2 表格更新数字 (如目标已达成), 用例清单不动;
反之本计划也绝不往别人的计划里塞用例。

## 6. 验收标准

一个里程碑 (M1/M2) 只有在以下全部成立时才算达成:

- `python3 scripts/check_coverage.py --max-drop 0.2` 在 CI 同款报告上通过。
- 已覆盖行 ≥ 里程碑值 (§2), 且每个有目标的包 ≥ 其 M1/M2 目标。
- 没有包比基线低 0.2pp 以上; 没有基线里的包从报告消失 (E0 批准的除外)。
- `minimums` 只升未降; 若已有 `overall_minimum`, 其值 ≥ 里程碑 overall。
- `coverage-baseline.json` 的 diff 已审阅, 无未解释的下降, §9 变更记录已写。
- `testDebugUnitTest` 全绿, `test-baseline.json` 已按实际用例数上调, `TestHygieneTest`
  (含断言面棘轮) 通过, `python3 scripts/mutation_smoke.py` 仍 23/23。
- 排除清单与 §3 完全一致 (`git diff` 里没有新的 exclude 模式)。

## 7. 里程碑 / 包 / 证据

| 里程碑 | 包 (目标) | 判据 | 证据 |
|---|---|---|---|
| E0 | 仅生成代码 (§3) | 已覆盖行仍 8252; 分母 ~23340 | `--update` 的 JSON diff 只含被排除包的移除/下降; `data.local.dao` 只剩接口; CI 覆盖率步骤绿 |
| M1 | domain.vpn 82 · domain.usecase 40 · data.remote.ssh 40 · ui.viewmodel 15 · data.local.preferences 20 · … (§2) | ≥ 8870 行 (38%) | `check_coverage.py --max-drop 0.2` 输出; JaCoCo HTML 各包数字; CI run 链接 |
| M2 | domain.vpn 85 · domain.usecase 52 · data.remote.ssh 51 · ui.viewmodel 33 · … | ≥ 9800 行 (42%) | 同上 + 上调后的 `minimums` 基线 JSON |
| M3 (拉伸) | 视集成计划产出 | ≥ 10500 行 (45%) | 本阶段不排期 |

## 8. 风险

1. **最大博彩风险: 排除漂移 (exclusion drift)**。E0 之后很容易出现 "顺手把 Compose 也排了吧"、
   "VpnService 反正测不了"。每排除 1000 行 0% 代码, overall 就白涨 ~1.4pp, 而测试一行没多。
   对策: §3 闭集清单 + 模式必须可复现 + 每次排除都要书面理由与评审, 且排除永远不算里程碑。
2. **行覆盖 ≠ 断言**: 无断言用例照样点亮行。对策: `TestHygieneTest` 断言面棘轮、
   mutation smoke、关键不变量的 "改坏必红" 自检。
3. **包归属跳变**被当成随手 update 的理由: 用 §4.2 的 "逐包解释 + 总量不减" 协议。
4. **新功能稀释分母**: 新代码默认带测试是评审规则; `minimums` 绝对下限兜底。
5. **不稳定的新单测** (线程/时序): 遵守 `AGENTS.md` Tests 节 (daemon 线程 + 有界等待),
   否则宁愿放进集成测试计划。

## 9. 变更记录

- 2026-12-23: 初版。基线 overall 32.64% (8252/25282, 37 个包), `minimums` 10 条。
