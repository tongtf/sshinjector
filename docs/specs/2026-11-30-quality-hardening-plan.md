# 质量加固整体规划 (2026-11-30)

> 背景: `v1.2.0..HEAD` 五路并行审计确认 8 个 P1 / 14 个 P2 并已修复, 但结论是
> **门禁全绿 ≠ 覆盖完整** —— 8 个 P1 没有一个能被现有 ktlint/detekt/lint/单测抓到。
> 本文的目标是把"这次改对了"变成"以后错不了", 且**每一阶段都不改变数据面行为**
> (明确的纯抽取/测试/文档除外), 可独立回滚。

## 0. 原则 (先立规矩, 再动手)

1. **只加防线, 不加功能**: 加固期冻结新特性 (带宽整形/空闲回收/新档位一律不做)。
2. **纯抽取零语义变化**: 把决策逻辑从大类搬到纯类, 旧代码改为调用; 行为由现有 694 用例 + 新增纯逻辑测试守护。
3. **先红后绿**: 每个"修复类"改动先补一条会失败的用例, 再改实现; 提交信息用 `audit:`/`test:` 前缀。
4. **一步一提交**: 每步都能单独 `git revert`, 不把"抽取 + 行为修改 + 文档"混在一个提交里。
5. **不碰热路径**: TUN 读写/回程闸门/协议参数 (窗口/管道/队列) 只在有测试保护时改。
6. **文档与代码同提交**: AGENTS / 验收清单的表述必须与代码一致。

## 1. 阶段划分与交付物

### Phase 0 — 基线 + 护栏 (0.5 天, 零行为变化)

| 交付 | 内容 | 验证 |
|---|---|---|
| 0.1 基线快照 | 记录 694 用例 / 门禁全绿 / 当前 APK SHA-256; 加固期内不合并新功能分支 | `./gradlew testDebugUnitTest ktlintCheck detekt lintDebug assembleRelease` |
| 0.2 Debug StrictMode | `SshInjectorApplication`: 仅 `BuildConfig.DEBUG` 下启用 `detectDiskReads/detectDiskWrites/detectNetwork` + `penaltyLog` (**不 crash**) | 冷启动 + 进设置页/规则页, logcat 无 `StrictMode policy violation` 新增 |
| 0.3 评审清单 | `AGENTS.md` 增「质量加固」节: ① 新增配置字段必须同时有生产读取点; ② 新增不变量必须有不变量测试; ③ 锁内不得做 IPC/IO; ④ 行为改动必须同提交改文档 | 文档 review |
| 0.4 审计模板 | 数据面/连接生命周期改动的"五路并行审计"记录进 `docs/specs/` (本次为模板) | 文档存在 |

**风险**: StrictMode 日志噪声。**缓解**: 只记日志、只 debug、`penaltyLog` 不限流。**回滚**: 删 0.2 一个文件。

### Phase 1 — 纯逻辑抽取 + 测试 (1~1.5 天, 行为等价)

| 交付 | 从哪抽 | 纯逻辑测试 |
|---|---|---|
| 1.1 `ReconnectScheduler` | `SshVpnService.scheduleReconnect/cancelPendingReconnect` 的 deadline 规则 | 只提前不推后 / 事件交错 (lost+available) / cancel 清零 / 已过点执行 |
| 1.2 `DisconnectStateMapping` | `VpnController.disconnect(forReconnect)` 的状态与日志选择 | forReconnect → Connecting、不落 Disconnected、不打 summary; 普通断开 → Disconnecting/Disconnected |
| 1.3 `AutoTunePlanner` | `VpnController.autoOptimize` 的**决策部分** (读数据/落库仍留在 controller) | actions 序列: 配额是否更新 / cap 创建或撤销 / 归类; 手动锁定与样本门槛 |
| 1.4 `ProfileLimits` 约束补测 | 现有 `ResourceProfileTest` | 增: `sshPipeBytes ≥ 1MB`、`sshSendQueue ≥ 128`、`worstBytesPerConnection ≥ RETURN_BATCH`、估算 ≤ 目标 |

**风险**: 抽取时顺手"优化"语义。**缓解**: 抽取只搬代码不改逻辑; 旧实现保留到新测试全绿后再删; 每步独立提交。
**回滚**: 单步 revert 即可回到内联实现。

### Phase 2 — 持久化防线 (0.5 天, 只加测试)

| 交付 | 内容 | 说明 |
|---|---|---|
| 2.1 `MigrationTestHelper` | `androidTest` 覆盖 5→6→7 (建旧版 schema → 跑迁移 → 校验列/索引/默认值) | CI 无设备, 标记为**本地/手动门禁**; 命令写进 `docs/specs` |
| 2.2 JVM schema 一致性测试 | 解析 `app/schemas/.../7.json`, 断言迁移 SQL 的列集合 = 实体字段集合 (含 `source` 默认值) | 无需设备, 进 CI; 防止"迁移漏列" |
| 2.3 迁移失败语义确认 | 保持 `fallbackToDestructiveMigration` **不启用** (丢数据); 迁移异常走 Room 默认崩溃并在日志中可见 | 只记录, 不改 |

**风险**: 2.1 无法在 CI 跑 → 不算门禁。**缓解**: 2.2 作为 CI 兜底, 2.1 作为发版前手动步骤。
**回滚**: 纯测试, 无生产影响。

### Phase 3 — 运行时防线 (1 天, 小步)

| 交付 | 内容 | 验证 |
|---|---|---|
| 3.1 StrictMode 违规清零 | 把 Phase 0 暴露的主线程 IO (SAF 导入导出 / PackageManager 标签 / 规则写) 全部挪到 IO/Default | StrictMode 日志无新增违规 |
| 3.2 并发写测试 | `AppUsageStoreTest` 增加"多协程并发 setAppLimit/clearLimits/flush" 用例 (fake DAO) | 末态一致、无丢更新 |
| 3.3 配置消费者检查 | 一个 Gradle/单测脚本: `ProfileLimits` 字段在 `app/src/main` 中除定义外必须至少一处读取 (允许白名单) | 新增字段未接线即失败 |

**风险**: 3.3 的源码扫描易误报。**缓解**: 白名单 + 只对 `ProfileLimits` 生效, 不扩大到全仓。
**回滚**: 3.3 独立任务, 可单独移除。

### Phase 4 — 观测 + 真机验收 (0.5 天)

在 `docs/specs/2026-10-18-device-verification-checklist.md` 追加:

| 场景 | 判据 |
|---|---|
| S46 档位生效 | 快照 `档位 day · 并发 96` 与设置页一致; `内存 PSS x/400MB` 不长期超 92% |
| S47 应用上限 | 给某应用设 2 条, 打开 3 个连接 → 第 3 条被拒且日志 `分类配额已满`/应用上限, 其它应用不受影响 |
| S48 自动优化 | ≥3 天后出现 `自动优化 · …`; 手动改滑块后不再被改; 「恢复自动」后下次连接恢复 |
| S49 切网重连 | 开 Wi-Fi(蜂窝在) → `网络切换 · 物理网络可用` → 1~2s 恢复; 无 `故障归因` 噪声、通知不闪"已断开" |
| S50 统计 | 电量页/统计页容量 = 当前档位 (8000/4000/20000); 连续 30 天无增长 |
| S51 迁移 | 从 1.2.7/1.3.x 覆盖安装, 数据保留 (服务器/白名单/统计/限制) |
| S52 StrictMode | debug 包全流程无新增 `StrictMode policy violation` |

**风险**: 真机不可自动化的部分只能人工。**缓解**: 清单化 + 日志模板 (一条正常会话/一次切网/一次上限触发)。

### Phase 5 — 发布纪律 (流程)

1. 数据面/连接生命周期改动 → **先独立审计** (五路模板), 结论进 PR 描述;
2. 每个修复先补失败用例 (red → green);
3. `AGENTS.md` / 验收清单 / schema 与代码同提交;
4. 发版前跑: 单测 + 四门禁 + `assembleRelease` + 迁移手动用例 + 真机清单抽样。

## 2. 不做清单 (避免引入新问题)

- 不做带宽整形、空闲回收、新档位/新分类 (需求未验证, 且改协议参数);
- 不动 `TcpStateMachine` 的组包/回程闸门热路径 (只允许测试);
- 不做 `VpnController` 大拆分 (F-04) —— 需要真机回归矩阵;
- 不引入 Robolectric/新测试框架到主工程 (只在 test 配置, 且需评估体积);
- 不改 `largeHeap`、不改 `SshIoDispatcher` 线程数 (已由压力测试定值)。

## 3. 门禁矩阵 (加固后)

| 问题类型 | 自动门禁 |
|---|---|
| 分类配额越界 / 和≠100 | `CategoryQuotaMathTest` (全量枚举) |
| 许可/上限泄漏或不生效 | `ResourceArbiterTest` + `TcpWindowGateTest` 分类用例 |
| 清除/合并语义错误 | `AppUsageStoreTest` |
| 档位参数低于安全线 | `ResourceProfileTest` (pipe/queue/窗口/估算) |
| 切网判定语义 | `NetworkSwitchDeciderTest` |
| 自动优化覆盖手动值 | `AutoTunerTest` + planner 测试 |
| 迁移漏列 | JVM schema 一致性测试 (CI) + `MigrationTestHelper` (手动) |
| 主线程 IO | StrictMode (debug) |
| 配置字段未接线 | 配置消费者检查 (CI) |
| 状态机转移 | `DisconnectStateMapping`/`ReconnectScheduler` 测试 |

## 4. 顺序与依赖

```
Phase 0 (基线/StrictMode/文档)
   └─ Phase 1 (纯抽取+测试)  ← 依赖 0 的基线
        └─ Phase 3.2 (并发测试) ← 依赖 1.4/已有 store
   └─ Phase 2 (迁移测试) 独立, 可与 1 并行
Phase 3.1 (StrictMode 清零) 依赖 0.2 的观测结果
Phase 4 (清单) 依赖 1~3 的产物命名
Phase 5 持续性
```

## 5. 验收标准 (整体)

- 加固后 `testDebugUnitTest` ≥ 720 用例且 0 失败 (新增 ≥ 25 条纯逻辑/并发/迁移用例);
- 四门禁 + `assembleRelease` 全绿;
- StrictMode 在正常使用路径上零新增违规 (debug);
- 真机 S46–S52 全过, 日志归档;
- `AGENTS.md`/清单/代码三处一致, 无 "文档说了但代码没做" 的配置项 (`grep` 可证)。
