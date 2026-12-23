# 2026-12-23 优化波次计划 (Top 2–10, 10 路并行滚动)

> 前置: 当前树已全绿 (1527 单测 / coverage 41.12% / mutation 23/23 / 结构门禁 strict)。
> 本波次只做 Top 2–10; **真机回归 (#1) 暂不做**。
> 执行模式: 10 路并行, 完成一路立刻补下一路, **不分批**; 最终 Gradle 验证由编排者在所有流结束后统一执行。

## 0. 并行纪律

- 每路**只改自己列出的文件**; 需要越界时停下报告。
- 修改既有文件必须 COPY-FIRST: 先备份到 `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/backups/`, 再完整覆盖。
- 流内**禁止** `gradle/gradlew` 与 git 写命令; 可用只读脚本、缓存里的 Kotlin 编译器做子集类型检查。
- 测试必须确定性: fake/latch/虚拟时间, 有界等待, 无 sleep。
- 行为零变化优先; 任何有意的行为修正必须在报告里写清 old→new。

## 1. 十路任务与文件所有权

| 流 | 方向 | Owned files | 核心产出 |
|---|---|---|---|
| A | `vpn` 数据面 #2 (1/2) | `vpn/VpnNetworkMonitor.kt`, 新 `vpn/VpnNetworkMonitorStateTest.kt`; 必要时 `ui/viewmodel/MainViewModelNetworkTest.kt` | 回调可注入/可观测, 测试 gate-before-dedupe、回调自带 caps、VALIDATED 首次、revision、onLost、register seed、unregister 保留 |
| B | `vpn` 数据面 #2 (2/2) | `vpn/VpnHealthProbeRunner.kt`, 新 `vpn/VpnHealthProbeRunnerTest.kt` | 抽 `fetchExitIpGuarded(fetch)` 的单飞/每会话 2 次/代际门, 用 fake fetch + 虚拟时间测试 |
| C | `AppLogHub` 并发 #3 | `domain/obs/AppLogHub.kt`, `domain/obs/AppLogHubTest.kt` | 原子节流 (`compute`)、修剪/硬清加锁、`tryEmit` 失败计数; 并发同 key 只发一次 |
| D | `ServerDeleter` #4 | `domain/usecase/ServerDeleter.kt`, `domain/usecase/ServerDeleterTest.kt` | 统一 KDoc 与实际顺序; 行已删时保证 last id 不悬空; 失败注入测试 |
| E | `PooledSession` 身份 #5 | `data/remote/ssh/SshSessionPool.kt`, `data/remote/ssh/PooledSessionIdentityTest.kt` | 消除可变字段对 equals 的破坏 (或明确 copy 语义), 锁 `indexOf` 槽位 |
| F | `AppUsageStore` 契约 #6 | `domain/vpn/AppUsageStore.kt`, `domain/vpn/AppUsageStoreTest.kt` | trim 上限用尽/`deleteOldestDay<=0` 时不置日门控, 下一轮继续; 测试锁死 |
| G | `ChannelOpenPlanner` 时钟 #7 | `data/remote/ssh/ChannelOpenPlanner.kt`, `ChannelOpenPlannerTest.kt` | 防墙钟回拨放宽预算 (max-seen now 或单调时钟), 保留 `isRecentlyStalled` 墙钟 |
| H | DNS 缓存淘汰 #8 | `domain/vpn/DnsCache.kt`, `DnsInterceptor.kt` (仅 dnsCache 字段), `DnsFakeIp.kt` (仅 applyMapLimits 缓存循环), `DnsCacheTest.kt`, `DnsMapLimitsTest.kt` | 真正 LRU + 过期优先 + 容量精确; 线程安全; JVM 可测 |
| I | 结构余量/封装 #9 | `domain/vpn/TcpStateMachine.kt` + `TcpDiagnostics.kt`; `vpn/SshVpnService.kt` + `VpnObservers.kt` | 两处各再下沉一个内聚块, 目标 ≤590 / ≤580; 复查 owned 文件的 internal 可回收项 |
| J | `AppIconCache` #10 | `ui/screen/whitelist/AppIconCache.kt`, `ui/screen/whitelist/WhitelistAppComponents.kt`, 新 `ui/component/SingleFlightLruCache.kt`, 新测试 `SingleFlightLruCacheTest.kt` + 可选 `AppIconCacheTest.kt` | 可注入的 JVM LRU + 并发 single-flight; 图标加载用共享实现; 不再直接依赖 android LruCache 做核心逻辑 |

## 2. 冲突矩阵

- A 与 B 都属 `vpn/` 但文件不同; 不得互改。
- H 独占 `DnsInterceptor.kt` / `DnsFakeIp.kt`; 其它流不得触碰。
- I 独占 `TcpStateMachine.kt` / `SshVpnService.kt`; 其它流不得触碰。
- G 与 E 都在 `data/remote/ssh/`, 但分别独占 `ChannelOpenPlanner.kt` 与 `SshSessionPool.kt`。
- J 独占 whitelist 两个文件 + 新的 `SingleFlightLruCache.kt`。
- 所有新测试文件路径唯一, 不得与已存在测试同名。

## 3. 每路验收

- 编译面: 子集 Kotlin 类型检查 (若可用) 或严格静态核对; 最终统一 `assembleDebug`。
- 测试面: 新增用例至少覆盖“正常/边界/回归”三类, 断言具体。
- 结构面: `check_file_size.py --strict` 与 `check_layering.py --strict` 仍为 0。
- 报告: 文件+行数、行为变化、测试、grep 调用点、残余风险。

## 4. 滚动队列 (完成一路补一路)

1. A–J 十路先全部运行。
2. 任一路完成后, 优先补: 对应测试构造修复、失败测试修复、文档同步。
3. 全部完成后: 编排者跑 `assembleDebug` / 全量单测 / `ktlintCheck` / `detekt` / `lint` / 结构门禁 / mutation smoke / coverage, 更新基线并提交。
