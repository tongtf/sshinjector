# 集成测试 Harness 选型与最小落地计划 (2026-12-23)

> 范围: 只回答"用什么跑集成测试、最小 harness 长什么样", 不动产品代码。
> 决策基线 (已锁定): **不引入新的重框架, 除非选项矩阵明显胜出**; PR CI **只编译** androidTest;
> **不做 emulator workflow**。任何新增测试都必须有界等待, 不许 `Thread.sleep` 赌时序。

## 0. 现状盘点 (证据)

| 事实 | 出处 |
|---|---|
| 单测 **1668 用例** (上次官方运行; 旧的 1258 用例 / 160 文件口径已过期) | `scripts/test-baseline.json` (`min_tests`), CI `scripts/check_test_baseline.py` |
| 单测静态 `@Test` 计数 (grep, 2026-12-23): **2112 处 / 236 文件** (含 1 处 KDoc 示例, 实际标注 2111 个 / 235 文件) — 只是静态标注数, **不是执行结果** | `app/src/test/**/*.kt` |
| 单测纯执行时间: **15.5s 已过期 (未知)** — 那是旧运行 (1258 用例) 的本地 XML 合计, 下次官方运行前不作为基线 | 旧 `app/build/test-results/testDebugUnitTest/*.xml` |
| 测试任务在 CI 里只是 `lint-and-test` 的一个 step; androidTest 只 `assembleDebugAndroidTest` | `.github/workflows/ci.yml:84-90` |
| 无 Robolectric; `android.jar` stub 靠 `isReturnDefaultValues = true` 返回默认值 | `app/build.gradle.kts:25-29` |
| 测试依赖只有 JUnit4 / coroutines-test / mockito-kotlin / sqlite-jdbc; Compose UI test 只在 androidTest | `app/build.gradle.kts:205-217` |
| 已有真 JVM 集成测试: 真 loopback `ServerSocket`、真 `SshIoDispatcher`、真 `TcpStateMachine` | `FakeTunnelFixtures.kt`, `TcpWindowGateTest`, `Socks5BackpressureTest` 等 |
| 已有测试替身但各写各的: `FakeTunnelChannel` ×2、`RecordingSink` ×2、`newStateMachine` helper ×8 文件、`Dispatchers.setMain` 样板 ×4 文件 | `Socks5AuthTest:280`, `Socks5TrafficTotalsTest:162`, `TcpPacketBuilderTest:350`, `TcpWindowGateTest:912` … |
| 官方口径一直是"不引入 Robolectric/新测试框架" | `2026-11-30-quality-hardening-plan.md:92`, `VpnControllerLifecycleTest.kt:54` |

结论: 本项目的"集成"主战场是**同 JVM 内多个真实组件 + 少量假边界** (TUN sink、隧道通道、时钟),
而不是 Android 框架本身。缺的不是运行器, 是**共享夹具**。

## 1. 选项矩阵

判据: 在本仓库能测什么 (真实度)、搭建成本、CI 成本、抖动风险、维护成本。

| 选项 | 在本仓库能测什么 | 搭建成本 | CI 成本 | 抖动风险 | 维护 |
|---|---|---|---|---|---|
| **A. 纯 JVM 组件测试 + fakes** (现状) | 数据面全链路 (TUN 字节→TCP 状态机→SOCKS5→隧道假通道→回程)、DNS、Routing、ViewModel (test dispatcher)、Repository+DAO 之外的纯逻辑 | 低: 现有依赖已够 | 0 (同一 `testDebugUnitTest`) | 低: 真线程 + 有界 latch 已被全仓实践 | 中: 夹具重复 (见 §0) |
| **B. Robolectric** | 资源/`getString`、真 `SharedPreferences`/DataStore、JVM 上跑 Room、`PackageManager` 假实现、部分 Service 生命周期 | 中高: 新增依赖 + `isIncludeAndroidResources` 影响**全部**单测任务 | 高: android-all jar 数百 MB 缓存; 每个类 2-10s 启动 | 中: 影子 API 与真机行为有偏差; SDK 支持滞后于 compileSdk 37 | 中高: 每升 SDK/Robolectric 版本都要回归 |
| **C. Compose UI test** | 真渲染 + 语义树断言; JVM 上必须叠 B, 否则只能进 androidTest | 高 (JVM) / 已有依赖但无设备 (instrumentation) | 高或不可跑 | 高: 动画/主时钟/尺寸差 | 高: 每改文案/布局都要修 |
| **D. Android instrumentation** (现状 androidTest) | 真 Keystore、真 Room 迁移、DAO CAS、真实 SQLite | 已有 5 个文件 | PR 只编译; 运行需设备 (被锁定排除) | 设备侧高 | 中 |
| **E. Hilt test runner** | `@HiltAndroidTest` 组装整图、替换 `@Provides` | 中高: 新增 `hilt-android-testing` + kspTest + 自定义 runner + `HiltTestApplication` | 中: 测试组件生成拖慢构建 | 中 | 中: 图一变测试组件就重生成 |
| **F. Macrobenchmark** | 冷启动/帧率/滚动性能 | 高: 独立 `:macrobenchmark` 模块 + 可 profile 的设备 | 不可跑 (无设备) | 高 | 高 |

## 2. 推荐

**主: A (纯 JVM 组件测试 + 共享 fakes harness)。次: D 维持现状 (只编译, 不扩)。**

理由:

- 本项目最难、最容易回归的部分 (回程闸门、背压、假 IP 生命周期、上行 flush 顺序、关闭语义)
  全在 JVM 内可确定性复现, 已有 20+ 个测试文件这样做; harness 只是把重复夹具收成一份。
- 1668 用例 (旧 15.5s 已过期, 现未知), 而 B 会让**整个**测试任务变慢 (资源合并 + 每类启动), 收益却集中在少数 UI 资源用例上。
- 没有一类现网缺陷是"只有 Robolectric 才抓得到": 近年真机问题都是时序/并发/远端行为,
  由真机日志 + 数据面快照定位, 已有对应 JVM 用例或验收清单。
- 锁定的约束 (只编译 androidTest、无 emulator) 直接排除 C 的 instrumented 形态和 F;
  D 的存量 5 个文件已覆盖真 Keystore/Room 迁移, 发版前手工跑即可。

**Not now (逐条理由):**

- **B Robolectric**: 唯一真正多出来的能力是"ViewModel/工具函数里读 Android 资源"。当前
  `MainViewModelFormatTest`/`StringResourceParityTest` 用 DOM 解析 `strings.xml` 已覆盖同一不变量,
  且既有测试全部只碰 `Log`/mock `Context`。矩阵没有明显胜出 → 不引入。触发条件与精确改法见 §3。
- **C Compose UI test**: JVM 形态必须叠 B; 真机形态与"无 emulator"冲突。UI 逻辑已下沉到
  ViewModel/纯函数 (`StatusDisplay`, `MainViewModelFormatTest`)。
- **E Hilt test runner**: 本仓库几乎没有 `@Inject` 字段注入式的测试需求, 测试都是构造注入/手搓协作者
  (如 `VpnControllerLifecycleTest` 直接构造 16 参 `VpnController`)。Hilt 只能省几行装配,
  代价是整套测试组件生成。
- **F Macrobenchmark**: 无设备可跑, 且性能回归目前靠数据面快照计数与真机清单, 不是 UI 基准。

## 3. Robolectric 判据 (暂不采纳; 留触发条件)

**为什么 fakes 够**: 现有测试需要的行为只有三类 —— 资源字符串、`Context` 查询、SQLite。
前两类已有替代 (DOM 解析 `strings.xml`; mock `Context` + 假表函数); 第三类在 JVM 门禁里用
`sqlite-jdbc` 真跑 DDL (`MigrationSqlTest`), 设备形态留给 androidTest。

**重新评估的触发条件** (任一成立才动):
1. 出现只能靠资源解析验证的缺陷 (例如多语言文案在代码路径里被拼错, 而 golden 测试抓不到);
2. 某个 ViewModel 必须依赖 `SharedPreferences`/`DataStore` 的真实语义 (当前全部走接口端口);
3. Compose 屏幕测试成为发版硬门槛 (那时先决定是否恢复设备矩阵)。

**若触发, 精确 Gradle 改动** (供未来执行, 本轮不改):

```kotlin
// app/build.gradle.kts
android {
    testOptions {
        unitTests {
            isReturnDefaultValues = true
            isIncludeAndroidResources = true   // Robolectric 读 res/ 必需
        }
    }
}
dependencies {
    testImplementation("org.robolectric:robolectric:<latest>")
    testImplementation("androidx.test:core-ktx:<latest>")
    testImplementation("androidx.test.ext:junit:<latest>")
}
```

纪律 (若采纳): 每个类显式 `@Config(sdk = [33])` (minSdk 对齐); 只允许新增/改动的测试类使用
`@RunWith(RobolectricTestRunner::class)`; 全局 `isIncludeAndroidResources` 的代价必须用
一次完整 `testDebugUnitTest` 前后耗时对比记录在案; 单类超过 15s 即视为不可接受。

## 4. Harness 骨架 (本轮要落的最小形态)

位置: `app/src/test/java/cn/srv0/sshinjector/testing/` (test source set only, 不新增依赖)。
命名约定: 手写替身 `Fake*`; 构建器 `*Fixture`; JUnit 规则 `*Rule`; 有界等待工具 `Wait.kt`。

```
app/src/test/java/cn/srv0/sshinjector/testing/
├── FakeTunSink.kt          # TunSink 替身: 捕获包、可切失败、可堵住 writeBlocking
├── FakeTunnelChannel.kt    # TunnelChannel 替身: 内存双向流 + sessionId + transportAlive
├── MainDispatcherRule.kt   # TestWatcher: Dispatchers.setMain(StandardTestDispatcher) / resetMain
├── TcpStateMachineFixture.kt  # 8 个测试文件里重复的 newStateMachine 的唯一版本
└── Wait.kt                 # 有界等待: awaitUntil(5s) { … }、latch 包装 (禁止无界 while)
```

要点:

- `FakeTunSink`: 线程安全 `CopyOnWriteArrayList` 捕获; `@Volatile var failWrites`;
  `writeBlocking` 可选 `CountDownLatch` 卡住以测"锁外关闭/写失败不计下行";
  `writeBlockingBatch` 默认逐包, 保留顺序。必要时提供 `copyOnCapture` (TUN 回程包本身是新数组,
  默认不拷贝)。
- `FakeTunnelChannel`: 复用现有 `Socks5AuthTest`/`Socks5TrafficTotalsTest` 的形态, 参数化
  `sessionId`/`transportAlive`, 供 `TargetEof` 三态与"空转关闭"用例共用。
- `TcpStateMachineFixture`: `build(plugin = FakeSocksPlugin(...), sink = FakeTunSink(), dns = null,
  resource = null, uid = NO_UID)`; 内部 `mock<TunnelManager>` 一行, 不再每文件重写。
- 现有 `FakeTunnelFixtures.kt` (FakeSocksServer/FakeSocksPlugin) 保留在原包直到其使用者被触碰;
  迁移时 mechanical move + 编译器兜底, 不改行为。
- 测试卫生: harness 文件自身也是测试源码, 必须过 `TestHygieneTest` (不许 `@Ignore`/`Assume.`/
  恒真断言; 新增断言会让断言面棘轮上升, 合法)。
- 首批用它写的集成用例 (证明 harness 有价值, 不重写旧用例):
  1. 一条 IPv4 TCP 连接全链路: SYN → SYN-ACK → SOCKS CONNECT (真 `FakeSocksServer`) →
     上行 → 回程 → FIN/ACK;
  2. 假 IP → CONNECT 域名还原 → 回程包写出;
  3. `VpnController` connect→disconnect 用 `FakeTunSink` + mock 协作者 (扩展 `VpnControllerLifecycleTest`)。

## 5. 迁移路径 (不重写已通过的用例)

1. **第 0 步 (本计划落地)**: 只新增 `testing/` 文件 + 首批 1-3 条用例; 既有测试零改动,
   `testDebugUnitTest` 绿, 用例数只增不减。
2. **机会式替换**: 只有当你本来就因其他原因改某个测试文件时, 才把它的本地重复替身换成
   harness 版本; 一次一个文件, 跑全量单测确认。
3. **收尾删除**: 某替身引用数归零后再删本地副本 (`grep` 计数为证)。
4. 禁止批量重写、禁止为了"统一风格"动绿用例; `FakeTunnelChannel` 之类若有行为差异
   (超时、sessionId 语义), 以**合并后的参数化版本**为准并补自测。
5. 每次迁移后: `scripts/check_test_baseline.py` 的最小用例数不得下降 (基线只允许上调)。

## 6. 验收标准与成本预算

**验收 (本轮 harness 落地):**

- [ ] `./gradlew testDebugUnitTest` 全绿, 用例数 ≥ 1668 (只增不减);
- [ ] 全量测试执行时间增幅 ≤ **2s** (对比 §0: 15.5s 已过期, 现未知), 单条新集成用例 ≤ **5s**, 硬上限 60s;
- [ ] 无新增依赖; `assembleDebugAndroidTest` 不受影响;
- [ ] 新 harness 每个替身都有自测 (或由首批集成用例间接覆盖), 不留死代码;
- [ ] 所有等待有界 (`Wait.kt`), 无 `Thread.sleep`, 无 `while (...) yield()` 无界自旋;
- [ ] `TestHygieneTest` / `ktlintCheck` / `detekt` / `lint` 通过; 每个文件 ≤ 600 行
  (harness 文件建议 ≤ 200)。

**成本预算:**

| 项 | 预算 |
|---|---|
| CI 新增 job / 分钟 | **0** (复用 `testDebugUnitTest`) |
| 测试依赖新增 | **0** |
| 单测总时长 | ≤ 20s (旧 15.5s 已过期, 现未知) |
| 单条集成用例 | ≤ 5s, 硬上限 60s (`Timeout` 规则或 latch deadline) |
| `lint-and-test` job 总时长 | 不超现有 30min 上限 (当前远低于) |
| 若未来引入 Robolectric | 额外 ≤ 4min CI + ≤ 300MB 缓存, 超预算则回退 |

## 7. 与其他计划的依赖

- **VPN 数据面计划**: 直接消费 `FakeTunSink` / `FakeTunnelChannel` / `TcpStateMachineFixture`;
  端到端包级用例放在 `domain/vpn/`, 遵守既有"daemon 线程 + 有界 latch"纪律。
- **UI / ViewModel 计划**: 使用 `MainDispatcherRule`; Compose 屏幕测试**不**在本轮引入
  (依赖 §3 的触发条件)。ViewModel 保持纯 JVM + 端口替身。
- **覆盖率计划**: harness 让 `domain.vpn` 的跨组件路径变便宜, 新增用例后按
  `scripts/check_coverage.py` 的包级 ratchet 更新; **只允许因口径变化 `--update`**,
  单纯下降必须先补用例。
- **约束复核**: 本计划不新增 CI job、不恢复 emulator、不改变"PR 只编译 androidTest"的现状。

## Adoption status (2026-12-23)

**Helpers now available** (`app/src/test/java/cn/srv0/sshinjector/testing/`):
- `MainDispatcherRule`: `scheduler`、`advanceUntilIdle()`、`runRuleTest(timeout = 60.seconds) { }` (等价 `runTest(testDispatcher, timeout)`; `timeout` 是墙钟看门狗, 不是虚拟时间预算)、companion `unconfined()`;
- `Wait`: 阻塞 `awaitUntil`/`awaitUntilLazy`/`awaitCount`/`awaitLatch`/`awaitNever` (有界反向等待), 挂起 `awaitValue`/`awaitValueLazy`; 懒描述只在超时求值;
- `TestScopeWait.awaitMainQueueUntil`: 每次采样先 `runCurrent()`, 不 `advanceUntilIdle`;
- `ViewModelTestSupport`: `awaitState` / `cancelAndDrain` / `awaitChannelValue` / `awaitDeferred` (按真实时钟计时, 超时带描述);
- `FakeTunSink`: 捕获 (`packets()`/`text()`/`packetCount`, 可 `copyOnCapture`)、`acceptWrites`、仅批量 `failBatchWrites` (TcpWindowGateTest 已用)、逐包 `failWritesWhen` (只作用于非阻塞 `write`; TcpCloseBannerTest 已用)、`gateBlockingWrites()`/`releaseBlockingWrites()`/`blockingWriteEntered`、计数 `writeAttempts`(`writeCalls` 旧名)/`blockingWriteCalls`/`failedWrites`/`batchAttempts`/`failedBatches`/`dropped`/`gateTimeouts`;
- `FakeTunnelChannel`: `sessionId`/`transportAlive`、`connectResult`/`connectThrows`、`gateConnect`/`releaseConnect`、`feed`/`closeInput`/`loseSession`、`failWrites`、`writtenText()`, 计数 `connectCalls`/`disconnectCalls`/`connectTimeouts`/`connectGateTimeouts`;
- `TcpStateMachineFixture` / `VpnControllerFixture` (同一文件, 各自 `close()` 清理): 前者支持 `tunWriterProvider` (运行中换 TUN sink)、`stubExit`/`stubExits`、`stubExitsState`、`stubActiveOrFallback`; 刻意不提供 Mockito verify 便捷方法 (直接对 `tunnelManager` verify);
- 共享 `FakeSocksServer`/`FakeSocksPlugin` (仍在 `domain/vpn/FakeTunnelFixtures.kt`): 多连接 SOCKS5、`beforeConnectReply`/`bannerThenClose`/`stallConnectReply`/`releaseConnectReply`、`awaitConnect`、`received()`、tun/EOF 回调捕获、`registerTunCallbackThrows` (已由 `FakeTunnelFixturesSelfTest` 自测)、`removedPorts`.

**Adopted pilots** (grep `import cn.srv0.sshinjector.testing.`; 49 个文件):
- `MainDispatcherRule` (19): ServerRepositoryTest, KeyManagerViewModelTest, MultiExitRulesViewModelTest, MultiExitViewModelTest, ServerEditViewModelTest, ServerListViewModelTest, ServerWizardViewModelTest, DomainListSettingsViewModelTest, DomainStatsViewModelTest, LogViewModelTest, SettingsViewModelTest, SuggestionReviewViewModelTest, WhitelistViewModelTest, MainViewModelActionsTest, MainViewModelHostKeyTrustTest, MainViewModelNetworkTest, MainViewModelStateTest, ResourceProfileViewModelTest, AdBlockSettingsViewModelTest
- `TcpStateMachineFixture` (11): MultiExitCallbackTest, TcpCloseBannerTest, TcpConnectionLifecycleTest, TcpDomainStatsTest, TcpEstablishedGuardTest, TcpExitSelectionTest, TcpLockWaitDiagnosticsTest, TcpPacketBuilderTest, TcpSocksHandshakeTest, TcpUplinkFlushTest, TcpWindowGateTest
- `VpnControllerFixture` (6): VpnRoutePlannerTest, VpnSnapshotForceEmitTest, VpnTunIoFramingTest, VpnTunWriterWiringTest, VpnControllerLifecycleTest, TunnelManagerExitTest
- `FakeTunnelChannel` (9): ConnectivityProberTest, Socks5AuthTest, Socks5ClientReadTest, Socks5ConnectWindowTest, Socks5EofFlushTest, Socks5RelayExitTest, Socks5ReplyRaceTest, Socks5TargetConnectorRejectTest, Socks5TrafficTotalsTest
- `FakeTunSink` (7): TcpCloseBannerTest, TcpDomainStatsTest, TcpExitSelectionTest, TcpLockWaitDiagnosticsTest, TcpPacketBuilderTest, TcpUplinkFlushTest, TcpWindowGateTest
- `awaitUntil` (17): AppUidResolverTest, ConnectivityProberTest, FakeTunnelFixturesSelfTest, MultiExitCallbackTest, Socks5AuthTest, Socks5ConnectWindowTest, Socks5EofFlushTest, Socks5TargetConnectorRejectTest, Socks5TrafficTotalsTest, TcpCloseBannerTest, TcpConnectionLifecycleTest, TcpDomainStatsTest, TcpExitSelectionTest, TcpWindowGateTest, TunWriterTest, VpnSnapshotForceEmitTest, VpnTunWriterWiringTest; `awaitCount` (3): Socks5AuthTest, Socks5RelayExitTest, Socks5TrafficTotalsTest; `awaitLatch`: Socks5TargetConnectorRejectTest; `awaitValue`: PacketProcessorDispatchTest; `awaitNever`: TcpCloseBannerTest, TcpWindowGateTest
- `awaitState` (3): KeyManagerViewModelTest, DomainStatsViewModelTest, ResourceProfileViewModelTest; `cancelAndDrain` (7): KeyManagerViewModelTest, MultiExitViewModelTest, DomainStatsViewModelTest, MainViewModelActionsTest, MainViewModelHostKeyTrustTest, MainViewModelNetworkTest, ResourceProfileViewModelTest
- `awaitMainQueueUntil` (2): MainViewModelActionsTest, MainViewModelNetworkTest; `awaitChannelValue` (2): TunnelManagerExitTest, KeyManagerViewModelTest; `awaitDeferred` (2): TunnelManagerExitTest, KeyManagerViewModelTest; `runRuleTest` (成员函数, 无 import, 3): ServerRepositoryTest, WhitelistViewModelTest, MainViewModelStateTest
- Harness self-tests (6): HarnessSelfTest, WaitLazyDescriptionTest, WaitNegativeTest, TestScopeWaitTest, ViewModelTestSupportTest, TcpStateMachineFixtureSelfTest

**Remaining gaps** (KDoc/grep 复核, 2026-12-23 刷新):
- 只有自测、无生产用例: `stubExitsState`、`tunWriterProvider` 运行中切换、`awaitUntilLazy`/`awaitValueLazy`、`MainDispatcherRule.unconfined()`;
- `TcpCloseBannerTest.SynAckAttemptSink` 是仅剩的本地包装 (`TunSink by delegate`, 10 行): 只保留 SYN-ACK 写尝试闩锁 —— `FakeTunSink` 有写尝试计数但没有可等待信号, 而 `failWritesWhen` 谓词契约要求无副作用, 不能在谓词里 `countDown`; 丢弃/捕获/阻塞写已全部委托 `FakeTunSink`;
- `FakeSocksServer`/`FakeSocksPlugin` 仍在 `domain/vpn/` 而非 `testing/` (9 个文件引用, 含定义文件与两个自测; 注册失败开关已由 `FakeTunnelFixturesSelfTest` 覆盖);
- `AppIconCache` 私有 object (`ui/screen/whitelist/AppIconCache.kt`) 仍无 JVM 测试 (只经 Compose 入口); `iconCacheKey` 已有 `AppIconCacheKeyTest`, 底层 `SingleFlightLruCache` 已有 `SingleFlightLruCacheTest`;
- 5 个文件仍保留本地 `newStateMachine` 装配 (TcpConnectionLifecycleTest, TcpDomainStatsTest, TcpExitSelectionTest, TcpPacketBuilderTest, TcpUplinkFlushTest); TcpEstablishedGuardTest 里只是 `= fixture.newStateMachine(tunSink = null)` 的一行委托, 不算重复装配;
- `Wait.kt` 仍无 TestScope 感知入口 (在 `TestScopeWait.kt`).

**Recommended next adoptions** (priority order):
1. `FakeSocksServer`/`FakeSocksPlugin` 迁入 `testing/`.
2. 收敛 5 个本地 `newStateMachine`.
3. `AppIconCache` 私有 object 的残余逻辑抽成可测纯函数并补 JVM 用例 (`iconCacheKey` 已覆盖).
