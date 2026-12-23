# 覆盖率棘轮计划 (下一阶段)

> 日期: 2026-12-23 · **本轮刷新: 2026-12-23 安全/性能波之后 (第二轮), 全部数字以本轮 JaCoCo 报告为准**
> 范围: `scripts/coverage-baseline.json` 的棘轮策略、包目标、排除口径与更新流程。
> 数据源: 2026-12-23 的 JaCoCo 报告 `app/build/reports/coverage/test/debug/report.xml`
> (对应 `testDebugUnitTest` 全绿, 用例基线 1668 = `scripts/test-baseline.json` 的 `min_tests`)
> 与 `scripts/coverage-baseline.json` (`overall_line` / `overall_minimum` 均为 0.4219)。
> 同轮对等计划 (本目录): VPN 数据面计划、UI/ViewModel 计划、集成测试计划、集成 harness 计划。
> **本计划只定数字、口径与归属, 不列具体用例**: 用例清单一律由上述计划各自维护, 这里只引用, 不复制。

## 0. 锁定决策

1. **只升不降**: 基线里任何包的比例与 `minimums` 只允许上调。
2. **`--update` 只用于真实的口径变化**: 包归属被拆分/合并/删除、工具链升级改变计数语义、
   或经评审批准的生成代码排除 (E0)。每种都要在提交信息与本文件 §9 里写明理由。
3. **绝不以 `--update` 掩盖真实测试缺口**: "某包变低是因为没测试" 不是理由;
   只有 "同一批代码换了包名/口径" 才是。
4. 沿袭 2026-11-30 测试覆盖方案 §6: **覆盖率只是趋势指标, 禁止为了数字写无断言用例**。
   本计划取代该文件 §8 的数值基线 (29.09%), 不取代其反作弊原则。

## 1. 当前基线 (2026-12-23, 第二轮刷新)

Overall **42.19%** = **10750 / 25477** 行 (源: `app/build/reports/coverage/test/debug/report.xml`
根 LINE 计数器 covered=10750 / missed=14727, JaCoCo LINE, 37 个包; 与 `scripts/coverage-baseline.json`
的 `overall_line` 0.4219 一致; `python3 scripts/check_coverage.py` 实测输出
`coverage ok: 37 packages, overall 42.19%`)。现行分母下 1pp ≈ 255 行。

| 组 | 行数 | 覆盖 | 占比 | 说明 |
|---|---:|---:|---:|---|
| domain (强) | 8558 | 6799 | **79.45%** | 8 个包; 纯逻辑主战场 |
| data (混合) | 4745 | 1514 | **31.91%** | 实体/转换器 100%, DAO 生成代码 0% |
| vpn (服务编排) | 1007 | 252 | **25.02%** | 调度/监视辅助已覆盖, `SshVpnService` 本体 0% |
| ui (很低) | 10718 | 2185 | **20.39%** | ViewModel 81.87%, 其余以 Compose 为主 |
| di / 根包 / Hilt 生成 | 449 | 0 | **0.00%** | 手写模块仅 20 行, 其余是生成代码 |
| **合计** | **25477** | **10750** | **42.19%** | |

逐包 (数字 = 行覆盖; 粗体 = 本轮关注):

| 组 | 包: 占比 |
|---|---|
| domain | model 95.47 · obs 85.92 · repository 71.43 · usecase **47.15** · vpn **84.09** · vpn.exit 97.44 · vpn.routing 93.19 · vpn.tunnel 93.83 |
| data | local 71.21 · local.converter 100 · local.dao **0.00** · local.database 11.50 · local.entity 100 · local.preferences **11.57** · remote.config 85.79 · remote.ssh **36.44** · remote.tunnel 60.83 · repository 70.59 |
| vpn | vpn **25.02** |
| ui | ui 13.25 · biometric 6.98 · component 18.71 · locale 0 · navigation 0 · screen.dashboard 1.98 · screen.keymanager 11.69 · screen.routing 24.89 · screen.server 19.64 · screen.settings 13.52 · screen.whitelist 15.60 · theme 0 · viewmodel **81.87** |
| 其它 | 根包 0 · di 0 · hilt_aggregated_deps 0 · dagger.hilt.internal.* 0 |

最大的行池 (即分母的构成): `domain.vpn` 5769 (22.6%) · `ui.screen.settings` 3527 (13.8%) ·
`data.remote.ssh` 1951 (7.7%) · `ui.screen.server` 1736 (6.8%) · `domain.usecase` 1404 (5.5%) ·
`ui.screen.routing` 1350 (5.3%) · `data.local.dao` 1343 (5.3%) · `vpn` 1007 (4.0%)。

判读:

- **报告混着生成代码与手写代码**: `data.local.dao` 的 1343 行几乎全是 Room 生成的 `*_Impl`
  (1332 行), 其余是手写 DAO 接口; 根包 382 行里手写的 `SshInjectorApplication` 只有 18 行,
  其余是 Dagger/Hilt 组件;
  `ComposableSingletons*` 另有 655 行生成代码 (本计划**不**排除它们, 见 §3)。
- **domain.vpn 已经 84.09%**: 剩余 918 行缺口集中在最难构造的路径
  (`DnsSystemResolver.kt` 45.51 (81/178) · `Socks5Relay.kt` 63.24 · `TcpHandshake.kt` 63.45 ·
  `AppUidProbe.kt` 63.01 · `TcpUplink.kt` 65.03 · `TcpSocksHandshake.kt` 65.81 ·
  `Socks5ProxyServer.kt` 71.65 · `PacketProcessor.kt` 73.53 · `DnsQueryPipeline.kt` 76.10) ——
  不是逻辑不行, 是这些路径难以构造。
- **UI 的低覆盖主要是 Compose**: ui 共 10718 行, ViewModel 877 行已 81.87%, 其余约 9.8 千行
  以 Composable/主题/导航为主 (各 screen 包里的 VM/纯逻辑另计), JVM 单测没有 Compose 运行时。
- **vpn 包 (25.02%)**: 覆盖集中在抽出的调度/监视辅助 (`VpnReconnectScheduler` 100%、
  `VpnNetworkMonitor` 92.70%、`SessionLockKt` 100%、`VpnHealthProbeRunner` 38.64),
  `SshVpnService` 本体 (282 行) 仍 0%; 可单测的策略继续往 domain 抽, 其余交给集成测试与真机矩阵。

## 2. 里程碑与每包目标 (本轮刷新)

里程碑用**已覆盖行数**判定, 不用百分比判定 —— 这样 E0 (排除生成代码) 批不批都不会改变目标本身。
百分比按**现行分母 25477** 标注; post-E0 列按分母 ~23530 估算, 仅供对照。

| 里程碑 | 已覆盖行 (判据) | 现行分母下 | post-E0 | 状态 | 工期 (专注投入) |
|---|---:|---:|---:|---|---|
| M1 | ≥ 8870 | 34.82% | 37.7% | **已达成** (10750, +1880) | — |
| M2 | ≥ 9800 | 38.47% | 41.6% | **已达成** (10750, +950) | — |
| **M3** | **≥ 10956 (+206)** | **43.00%** | 46.6% | **下一目标** | 1 周 |
| M4 (拉伸) | ≥ 11465 (+715) | 45.00% | 48.7% | 本阶段不排期 | 2 周 |

M1/M2 只按**行数判据**判定为已达成; §6 的逐包判据尚未全部满足 (见下表与未达标清单)。
M1/M2 的行数阈值沿用上一轮 (按当时分母 25340 定的 35.00%/38.67%), 本轮分母增至 25477 后
百分比列随之降为 34.82%/38.47%, 阈值本身不改 (已达成, 棘轮只升不降); M3/M4 按现行分母的
43%/45% 重算 (10897/11403 → 10956/11465), 旧 M3 未达成且被上调。

每包目标 ("现在" = 本轮实测; ✅ = 已达该列; **下一目标** = 第一个未达里程碑;
已越过 M2 的包按"锁住本轮收益"取实测值整数下取整, 更高拉伸由 M3/M4 统一收口):

| 包 | 现在 | M1 | M2 | 下一目标 | 用例归属 |
|---|---:|---:|---:|---:|---|
| domain.vpn | 84.09 | 82 ✅ | 85 | **85** | VPN 数据面计划 |
| domain.usecase | 47.15 | 40 ✅ | 52 | **52** | VPN 数据面计划 |
| domain.obs | 85.92 | 86 | 88 | **86** | 本计划 (StrictModeReporter 等纯逻辑) |
| domain.model | 95.47 | 96 | 96 | **96** | 维持 |
| domain.vpn.routing | 93.19 | 93.5 | 94 | **93.5** | 维持 |
| domain.vpn.exit | 97.44 | 97.5 | 97.5 | **97.5** | 维持 |
| domain.vpn.tunnel | 93.83 | 90 ✅ | 91 ✅ | **锁 93** | 维持 |
| domain.repository | 71.43 | 75 | 85 | **75** | 本计划 |
| data.remote.ssh | 36.44 | 40 | 51 | **40** | 本计划 (密钥编解码纯逻辑 + 假 Session) |
| data.repository | 70.59 | 76 | 80 | **76** | 本计划 |
| data.local | 71.21 | 75 | 78 | **75** | 本计划 |
| data.remote.tunnel | 60.83 | 65 | 70 | **65** | 本计划 |
| data.remote.config | 85.79 | 88 | 90 | **88** | 本计划 |
| data.local.preferences | 11.57 | 20 | 35 | **20** | 本计划 (需假 SharedPreferences) |
| data.local.entity / converter | 100 | 100 ✅ | 100 ✅ | **100** | 锁 100 |
| ui.viewmodel | 81.87 | 15 ✅ | 33 ✅ | **锁 81** | UI/ViewModel 计划 |
| ui.screen.server | 19.64 | 17 ✅ | 20 | **20** | UI/ViewModel 计划 (只算 VM/校验器) |
| ui.screen.settings | 13.52 | 5 ✅ | 7 ✅ | **锁 13** | UI/ViewModel 计划 (只算 VM/纯逻辑) |
| ui.screen.dashboard | 1.98 | 3 | 4 | **3** | UI/ViewModel 计划 |
| ui.screen.routing | 24.89 | 3 ✅ | 4 ✅ | **锁 24** | UI/ViewModel 计划 |
| ui.screen.whitelist | 15.60 | 4 ✅ | 5 ✅ | **锁 15** | UI/ViewModel 计划 |
| ui.biometric | 6.98 | 8 | 9 | **8** | 本计划 (GateAction 纯逻辑) |
| vpn | 25.02 | 无目标 | 无目标 | 无目标 | 集成测试计划 + 真机矩阵 |
| Compose-only (theme/navigation/component/keymanager/各 screen 的 Composable) | 0–18.71 | 无目标 | 无目标 | 无目标 | 集成/手测 (JVM 上不执行) |
| di / 根包 / hilt_aggregated | 0 | 无目标 | 无目标 | 无目标 | Hilt 生成已由 E0 排除; 手写模块不设目标 |

未达标清单:

- **仍低于 M1 (13 个)**: domain.obs · domain.model · domain.vpn.routing · domain.vpn.exit ·
  domain.repository · data.remote.ssh · data.repository · data.local ·
  data.remote.tunnel · data.remote.config · data.local.preferences · ui.screen.dashboard · ui.biometric
  (其中 obs / model / vpn.routing / vpn.exit 距 M1 不足 1pp)。
- **已达 M1、未达 M2 (3 个)**: domain.vpn (84.09 < 85) · domain.usecase (47.15 < 52) · ui.screen.server (19.64 < 20)。
- **已达 M2 (5 个)**: domain.vpn.tunnel · ui.viewmodel · ui.screen.settings · ui.screen.routing ·
  ui.screen.whitelist; 另有 `data.local.entity` / `converter` 锁 100。

算术自检: 本轮 10750 行; M1 多出 1880 行, M2 多出 950 行; M3 还差 206 行 (10956 − 10750),
M4 还差 715 行 (11465 − 10750)。

**minimums** (绝对下限, 与 0.5pp 回退门禁互补): 一律不下调。M1/M2 已达成, 下一次 `--update`
收口时按 `minimum = min(下一目标, 本轮实测) − 2pp` 上调, 例: `domain.vpn` 0.70 → 0.82、
`domain.obs` 0.65 → 0.83、`domain.model` 0.90 → 0.93; 新增 `domain.usecase` 0.45、
`data.remote.ssh` 0.34、`data.repository` 0.68、`data.local` 0.69、`ui.viewmodel` 0.79。
低于 10% 的包暂不设绝对下限 (0.5pp 回退门禁足够), 目标过 10% 后再补。基线 JSON 的改动属于
收口提交, 本计划只定规则。

工期说明: 上面的周数是**专注投入**的容量估计 (约 206 / 715 行 ≈ 4 / 14 个测试类),
依赖三个对等计划并行推进; 不是日历承诺, 也不含真机回归。

## 3. 排除策略 (E0, 一次性口径修正)

原则: **只有 "代码生成器产出 + JVM 上按构造不可执行" 的类才可排除**; "难测"、"UI 太慢"、
"服务需要真机" 都**不是**排除理由。排除是会计动作, **不算里程碑、不写进进度**, 且只做一次。
(本轮刷新不改这个决定, 只更新预期效果的算术。)

| 模式 | 行数 (约) | 理由 |
|---|---:|---|
| `hilt_aggregated_deps/**`, `dagger/hilt/internal/**` | 47 | KSP 生成的聚合索引, 无行为 |
| `**/Hilt_*`, `**/*_HiltComponents*`, `**/Dagger*`, `**/*_Factory`, `**/*_MembersInjector`, `**/*_GeneratedInjector` | 416 | Hilt/Dagger 生成的组件与工厂; DI 图正确性由编译期保证 |
| `**/data/local/dao/*_Impl*` | 1332 | Room 生成的 DAO 实现; JVM 无 Android SQLite, 行为由集成测试计划覆盖 |
| `**/data/local/database/AppDatabase_Impl*` | 152 | Room 生成的数据库实现 |

预期效果: 分母 25477 → ~23530, overall 42.19% → ~45.7%, **已覆盖行数不变 (10750)**。
之后 `data.local.dao` 只剩手写 DAO 接口, 根包只剩 18 行手写 Application 代码,
`data.local.database` 从 11.50% 升到 ~48% (排除后只剩手写 `AppDatabase`/`Companion` 与
`MigrationSql` 23/24) —— 这些跳变是 E0 的预期形态, `--update` 审阅时必须逐条对上。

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
python3 scripts/check_coverage.py                        # CI 口径 (max-drop 0.5pp + overall_minimum)
python3 scripts/check_coverage.py --max-drop 0.2         # 里程碑验收口径 (更严)
python3 scripts/check_coverage.py --update               # 仅 §4.2 的三种情形
```

CI 已在 `lint-and-test` 里跑前两步 (`ci.yml:126-129`), 本计划不需要改 CI。

### 4.1 overall 门禁 (2026-12-23 已接线)

旧稿的缺口 ("`overall_line` 只写不读") 已关闭: `coverage-baseline.json` 现含
`overall_minimum: 0.4219`, `check_coverage.py` 在 `evaluate_gate` 里按只升不降校验 (第 77-83 行),
`--update` 也只升不降 (`build_baseline_payload`, 第 87-100 行)。里程碑收口时 `overall_minimum`
随 `--update` 上调到新的实测值; 里程碑判据仍以 §2 的逐包目标与**已覆盖行数**为准
(百分比会被 E0 口径影响, 行数不会)。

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
4. 同一提交里不得下调任何 `minimums` 或 `overall_minimum` (脚本会保留旧值; 手改即违规)。
5. 新包在第一次 `--update` 后才进入基线 (此前回归不被检查) → 里程碑收口必须 update 一次。

## 5. 与其它计划的协作

| 计划 | 本计划对它的依赖 | 不重复的部分 |
|---|---|---|
| VPN 数据面计划 (本目录) | domain.vpn 已 84.09 (M1 达成) → 下一目标 85; domain.usecase 已 47.15 (M1 达成) → 下一目标 52 | 用例、不变量、复现步骤全在它那里 |
| UI/ViewModel 计划 (本目录) | ui.viewmodel 已 81.87 (M2 达成) → 锁定 81; 各 screen 包只算 VM 与纯逻辑 | Compose 组件测试不在任何一侧 |
| 集成测试计划 (本目录) | 解释 vpn (25.02) / Compose / Room DAO 为何在本报告里恒低: 判据是 instrumented/真机, 不是 JVM 行覆盖 | 设备矩阵、androidTest 用例清单 |
| `docs/specs/2026-11-30-test-coverage-plan.md` | 沿用其 §6 反作弊口径; 本计划取代 §8 的数值基线 | 旧的三波路线已完成 |

写入纪律: 别的计划新增用例后, 只在本文件 §2 表格更新数字 (如目标已达成), 用例清单不动;
反之本计划也绝不往别人的计划里塞用例。

## 6. 验收标准

一个里程碑 (M3/M4) 只有在以下全部成立时才算正式达成 (M1/M2 的**行数判据**已于本轮满足,
正式收口仍按下列条件):

- `python3 scripts/check_coverage.py --max-drop 0.2` 在 CI 同款报告上通过。
- 已覆盖行 ≥ 里程碑值 (§2), 且每个有目标的包 ≥ 其下一目标。
- 没有包比基线低 0.2pp 以上; 没有基线里的包从报告消失 (E0 批准的除外)。
- `minimums` 与 `overall_minimum` 只升未降; `overall_minimum` ≥ 里程碑 overall。
- `coverage-baseline.json` 的 diff 已审阅, 无未解释的下降, §9 变更记录已写。
- `testDebugUnitTest` 全绿, `test-baseline.json` 已按实际用例数上调, `TestHygieneTest`
  (含断言面棘轮) 通过, `python3 scripts/mutation_smoke.py` 仍 23/23。
- 排除清单与 §3 完全一致 (`git diff` 里没有新的 exclude 模式)。

## 7. 里程碑 / 包 / 证据

| 里程碑 | 包 (目标) | 判据 | 证据 |
|---|---|---|---|
| E0 | 仅生成代码 (§3) | 已覆盖行仍 10750; 分母 ~23530 | `--update` 的 JSON diff 只含被排除包的移除/下降; `data.local.dao` 只剩接口; CI 覆盖率步骤绿 |
| M1 (行数判据已达成) | domain.vpn 82 · domain.usecase 40 · data.remote.ssh 40 · ui.viewmodel 15 · data.local.preferences 20 · … (§2) | ≥ 8870 行 ✅ (本轮 10750, 34.82%) | §1 报告; `check_coverage.py` 输出; 逐包仍见 §2 未达标清单 |
| M2 (行数判据已达成) | domain.vpn 85 · domain.usecase 52 · data.remote.ssh 51 · ui.viewmodel 33 · … | ≥ 9800 行 ✅ (本轮 10750, 38.47%) | 同上 + 上调后的 `minimums` 基线 JSON |
| M3 (下一目标) | 视本轮未达标清单 (§2) | ≥ 10956 行 (43.00%) | `check_coverage.py --max-drop 0.2` 输出; JaCoCo HTML 各包数字; CI run 链接 |
| M4 (拉伸) | 视集成计划产出 | ≥ 11465 行 (45.00%) | 本阶段不排期 |

## 8. 风险

1. **最大博彩风险: 排除漂移 (exclusion drift)**。E0 之后很容易出现 "顺手把 Compose 也排了吧"、
   "VpnService 反正测不了"。每排除 1000 行 0% 代码, overall 就白涨 ~1.7pp, 而测试一行没多。
   对策: §3 闭集清单 + 模式必须可复现 + 每次排除都要书面理由与评审, 且排除永远不算里程碑。
2. **行覆盖 ≠ 断言**: 无断言用例照样点亮行。对策: `TestHygieneTest` 断言面棘轮、
   mutation smoke、关键不变量的 "改坏必红" 自检。
3. **包归属跳变**被当成随手 update 的理由: 用 §4.2 的 "逐包解释 + 总量不减" 协议。
4. **新功能稀释分母**: 新代码默认带测试是评审规则; `minimums` 绝对下限兜底。
5. **不稳定的新单测** (线程/时序): 遵守 `AGENTS.md` Tests 节 (daemon 线程 + 有界等待),
   否则宁愿放进集成测试计划。

## 9. 变更记录

- 2026-12-23: 初版。基线 overall 32.64% (8252/25282, 37 个包), `minimums` 10 条。
- 2026-12-23 (优化波后刷新): 实测 overall **41.12% = 10419/25340** (37 个包, 用例基线 1527),
  `overall_minimum` 已接线为 0.4112。M1 (≥8870) 与 M2 (≥9800) 的行数判据达成;
  M3 按 43% 重算为 ≥10897 行, 新增拉伸 M4 ≥11403 行 (45%); 旧 M3 (10500) 未达成且被上调,
  棘轮只升不降。修正 E0 预期效果: 分母 ~23399、overall ~44.5%、`data.local.database` ~48%
  (旧稿 ~96% 只算了 `MigrationSql`, 漏了 26 行手写 `AppDatabase`/`Companion`)。
  逐包目标与未达标清单见 §2。
- 2026-12-23 (第二轮刷新, 安全/性能波后): 实测 overall **42.19% = 10750/25477** (37 个包,
  用例基线 1668), `overall_minimum` 为 0.4219。M1 (≥8870) 与 M2 (≥9800) 的行数判据仍达成;
  M3 按现行分母 43% 重算为 ≥10956 行 (+206), M4 ≥11465 行 (+715) (旧值 10897/11403, 只升不降)。
  E0 预期效果随分母更新: ~23530、overall ~45.7%、`data.local.database` ~48%。
