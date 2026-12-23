# 开发者指南

> 面向贡献者/二次开发。最终事实源是仓库根 **`AGENTS.md`**；本页是入口导览。
> 用户文档见 [README](../README.md) / [USER_GUIDE.md](USER_GUIDE.md)。

## 1. 技术栈

| 分类 | 技术 |
|---|---|
| 语言/UI | Kotlin 2.4.20 + Jetpack Compose（Material 3） |
| 架构 | MVVM + Clean Architecture + Repository |
| DI | Hilt 2.60.1（KSP） |
| 数据库 | Room 2.8.4（DB v7，KSP，schema 导出到 `app/schemas`） |
| 偏好 | DataStore Preferences（Flow） |
| SSH | `com.github.mwiede:jsch:2.28.7` |
| DNS | dnsjava 3.6.5 |
| 网络 | Java NIO Selector + kotlinx.coroutines |
| 密钥 | Android Keystore + BiometricPrompt |
| 构建 | AGP 9.3.1 / Gradle 9.x / JDK 17 |

**minSdk 33 / targetSdk 35 / compileSdk 37**；单模块 `app/`，包名 `cn.srv0.sshinjector`。

## 2. 构建

```bash
export JAVA_HOME=/path/to/jdk-17   # 必须 17；更高版本可能失败

./gradlew assembleDebug            # debug APK（按 ABI 拆分）
./gradlew assembleRelease          # release APK
./gradlew bundleRelease            # AAB
./gradlew testDebugUnitTest        # JVM 单测（806）
./gradlew ktlintCheck detekt       # 风格/静态规则
./gradlew lintDebug                # Android Lint

# 覆盖率（JaCoCo，按需开启，不拖慢日常单测）
./gradlew createDebugUnitTestCoverageReport -Pcoverage
python3 scripts/check_coverage.py
```

产物命名：`sshinjector-<version>-<abi>[-debug].apk`、`sshinjector-<version>-release.aab`；
版本号单源在 `app/build.gradle.kts` 顶部 `appVersionCode` / `appVersionName`。
**脚本引用 APK 一律用 glob**。

签名：根目录 `keystore.properties` + `keystore/release.jks`（gitignored），或 CI 的
`KEYSTORE_*` / `RELEASE_KEYSTORE_B64`。debug 构建在缺失时回退本机 debug key 并告警；
**release 构建缺配置或 storeFile 不存在时直接失败**（绝不回退 debug key）。CI Release 会
用 `apksigner` 校验签名指纹。

## 3. 架构

```
UI (Compose + ViewModel)
   ↓
SshVpnService (foreground VpnService, TUN, 白名单/路由)
   ↓
VpnController (会话/状态/统计/日志/DNS 投递)
   ↓
PacketProcessor → TcpStateMachine / UdpRelay / Icmpv6Responder / DnsInterceptor
   ↓
Socks5ProxyServer (127.0.0.1, NIO) → TunnelManager → Socks5TunnelPlugin
   ↓
JschSshClient (3 会话池) → SSH direct-tcpip
```

- 出向：TUN → `TcpStateMachine` → 本地 SOCKS5 → 插件 → JSch。
- 回程：`Socks5ProxyServer` 直通回调 → `writeTcpPayloadToTun`（窗口闸门/批量）→ `TunWriter`。
- 多出口：每出口独立插件 + SSH 池 + SOCKS；主出口名 `default`，附加最多 4 个。

### 关键组件

| 组件 | 职责 |
|---|---|
| `TunWriter/TunSink` | 单写者队列；控制包非阻塞、回程/DNS `writeBlocking` |
| `TcpStateMachine` | 连接表、窗口闸门、`pendingReturn`、关闭语义、假 IP 配对 |
| `Socks5ProxyServer` | SOCKS5 握手/认证/CONNECT、Channel 背压、回程直通 |
| `JschSshClient` | 会话池、keepAlive、往返探活、通道预算、池失败重建 |
| `DnsInterceptor` | 四模式、假 IP 生命周期、缓存、受保护查询 |
| `DomainStatsStore` | 会话级域名统计（4k/8k/20k） |
| `ResourceArbiter`/`AutoTuner` | 档位/分类配额/单应用上限/用量 |
| `SshVpnService` | `connectMutex` 串行、网络切换重连、前台通知 |

## 4. 数据面不变量（改前必读）

1. 上行 `forwardedBytes` 的写+记账同锁；回程 `serverSeq` 分配+TUN 写与关闭包共用
   `downlinkLock`。
2. 回程窗口闸门：`flowLock` 内等待（1s 兜底），TUN 写必须在锁外；批量写先 flush。
3. `pendingReturn`：只在 `pendingReturnLock` 访问；溢出必须计数上报（禁止静默丢）。
4. 关闭语义：`REMOTE_CLEAN` → FIN+ACK；`SESSION_LOST` → RST 且单独计数；`LOCAL_ABORT` → RST。
5. 假 IP：按活动连接数配对 acquire/release；归零 60s 宽限；复用撤销待摘除。
6. `markEstablished` 是唯一建立入口（与 close 同锁复查 `Closed`）。
7. SOCKS5 `Connecting`：立即 `suspendLocalRead()`；`onTargetConnected` 先 Relaying/放开
   OP_READ，再写成功应答。
8. 背压：`trySend` 失败与单槽发布同一把 `backpressureLock`；OP_READ 的 RMW 同锁。
9. DNS：无符号 clamp、会话代际、只缓存成功答案、上游 DNS 排除 VPN 网络。
10. 多出口：DNS 提升只看规则文本；会话开始开关决定本次；`selectExit` failover/饱和回退。

完整说明见 `AGENTS.md` 与 `docs/specs/`。

## 5. 测试

```bash
./gradlew testDebugUnitTest
```

- 806 个 JVM 单测；`TestHygieneTest` 禁止假断言/静默跳过；
- 覆盖率 ratchet：`scripts/coverage-baseline.json`（按包只升不降 + 关键包下限）；
- instrumented 回归：夜间模拟器 workflow 已删除，Keystore/Room/DAO 与真机矩阵改为发版前手工执行；
- 变异冒烟：`python3 scripts/mutation_smoke.py`；
- 黄金/属性测试：`DataPlaneSnapshotTest`、`PacketChecksumPropertyTest`。

### 门禁自检

三个结构/覆盖率门禁脚本都带 `--self-test`（合成夹具，不读真实仓库、不跑 Gradle）：

```bash
python3 scripts/check_file_size.py --self-test
python3 scripts/check_layering.py --self-test
python3 scripts/check_coverage.py --self-test
```

- `check_file_size`：临时目录里造超预算/白名单内/白名单过期/陈旧豁免的文件，验证行数预算、
  有效白名单生效、过期条目不再豁免且被点名、非法白名单 JSON 被拒绝。
- `check_layering`：合成 `domain/`、`ui/`、`data/` 源码，验证 import 规则正则
  （domain 引 UI/DAO 报错、注释行忽略、ui 引 Entity/Room 报错、data 不设限）。
- `check_coverage`：用合成 JaCoCo XML 验证按包 ratchet（含 `--max-drop` 放宽）、关键包绝对下限、
  `overall_minimum`、缺根 LINE 计数、旧基线兼容与 `--update`（整体下限只升不降、人工下限保留）。

CI 在 `lint-and-test` 里以纯 Python 步骤运行它们（不占 Gradle/runner 内存）：两条结构门禁先自检再
`--strict`，覆盖率门禁只跑自检。**改门禁脚本必须保持其自检为绿**（自检失败 = 门禁本身回归成静默通过）。

新增测试约定见 [[Testing]]（Wiki）或 `docs/specs/2026-11-30-test-coverage-plan.md`。

### 无 Gradle 的套件验证

Gradle 不可用 (或工作区被并发修改) 时, 用当前工作区源码验证单个套件, **不复用**旧编译产物。
实例与完整报告见 `docs/specs/next-phase/2026-12-23-pure-suite-verification-N.md`。

- **工具链**全部取自本机 Gradle 缓存与已装 SDK: `kotlin-compiler-embeddable` (入口
  `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`)、kotlin-stdlib、`kotlinx-coroutines-core-jvm`、
  `junit` + `hamcrest-core`、Mockito、`platforms/android-37.0/android.jar`; 测试源加
  `-Xfriend-paths=<生产 classes>` 才能访问 `internal`。输出目录放仓库外 (系统临时目录)。
- **先证实产物新鲜度**: `app/build` 里的 `.class` 比 `.kt` 旧时必须从源码重编生产源, 不得静默复用旧 class。
- **Stub 只允许**给 Android/Hilt/生成类型 (如 `android.util.Log`) 提供最小实现, 且必须在报告里记录;
  绝不 stub 被测代码本身。
- **报告契约**: 结果写入 `docs/specs/next-phase/2026-12-23-pure-suite-verification-N.md`, 含
  toolchain / suites / results / failures / limitations 五节; 同时更新
  `docs/specs/next-phase/2026-12-23-verification-index.md`。
- **硬性规则**: 只读流 (不改源码/测试/脚本/CI); 禁止 sleep 赌时序, 运行必须有界; 只覆盖 JVM 可跑的部分;
  **不能替代** Gradle、覆盖率与变异测试。

## JVM 测试 harness (2026-12-23)

> 纯 JVM 组件测试 + 共享假边界，不引入新框架/新依赖。计划与验收口径见
> `docs/specs/next-phase/2026-12-23-integration-harness-plan.md`。共享代码全部在 test source set：
> `app/src/test/java/cn/srv0/sshinjector/testing/`（SOCKS 服务端夹具仍在 `domain/vpn/`）。

### 文件地图

| 文件 | 提供 |
|---|---|
| `testing/FakeTunSink.kt` | `TunSink` 替身：按序捕获包（`packets()`/`text()`）、`acceptWrites` 全局切失败、`failBatchWrites`（仅批量）、`failWritesWhen`（仅非阻塞 `write` 的逐包谓词）、`gateBlockingWrites()` 卡住阻塞写；计 `writeAttempts`/`batchAttempts`/`dropped`/`failedWrites`/`failedBatches`/`gateTimeouts` |
| `testing/FakeTunnelChannel.kt` | `TunnelChannel` 替身：内存双向流 + `sessionId`/`transportAlive`，`feed`/`closeInput`/`loseSession`，`gateConnect`/`releaseConnect`，`connectResult`/`connectThrows`，`failWrites` |
| `testing/MainDispatcherRule.kt` | JUnit4 规则：用例前 `setMain(StandardTestDispatcher)`、用例后 `resetMain`；`scheduler`/`advanceUntilIdle()`、`runRuleTest(timeout: Duration = 60.seconds)`（= `runTest(testDispatcher, timeout)`）与 companion `unconfined()` |
| `testing/Wait.kt` | 有界等待：阻塞 `awaitUntil`/`awaitUntilLazy`/`awaitCount`/`awaitLatch`/`awaitNever`，挂起 `awaitValue`/`awaitValueLazy` |
| `testing/TestScopeWait.kt` | `TestScope.awaitMainQueueUntil`：每次采样先 `runCurrent()` 再判条件 |
| `testing/ViewModelTestSupport.kt` | `awaitState`/`awaitChannelValue`/`awaitDeferred`/`cancelAndDrain`（内建真实时钟，见下） |
| `testing/TcpStateMachineFixture.kt` | `TcpStateMachineFixture`/`VpnControllerFixture`：各测试文件重复装配的唯一版本；`newStateMachine(tunWriterProvider = …)` 运行中换 TUN 出口、`stubExit(s)`/`stubExitsState(exits)` 配多出口与可推送的运行态快照、`stubActiveOrFallback(vararg plugins)` 定主出口插件序列，自带幂等 `close()`；交互断言 `verifyActiveOrFallbackReads(n)`、`verifyExitLookups(vararg ids)`、`verifyNoExitLookups()`、`verifyExitStops(vararg ids)`、`verifyNoExitStops()`、`verifyNoTunnelStart()` |
| `domain/vpn/FakeTunnelFixtures.kt` | 共享 `FakeSocksServer`（真 loopback SOCKS5，多连接）/ `FakeSocksPlugin`（TUN/EOF 回调捕获）：服务端 `stallConnectReply`+`releaseConnectReply`、`beforeConnectReply`、`bannerThenClose`，观测 `awaitConnect`/`received()`；插件 `registerTunCallbackThrows` |

### 用法

```kotlin
// 1) runTest 与规则共用同一个 scheduler（否则报 "Detected use of different schedulers"）
@get:Rule val mainRule = MainDispatcherRule()

@Test
fun `case`() = runTest(mainRule.testDispatcher) { /* ... */ }

@Test
fun `case 2`() = mainRule.runRuleTest { /* 等价 runTest(testDispatcher)，不依赖 Main 当前状态 */ }

@Test
fun `short watchdog`() = mainRule.runRuleTest(timeout = 5.seconds) { /* 显式 timeout 覆盖默认 60s */ }

// runRuleTest(timeout: Duration = 60.seconds) { … } = runTest(testDispatcher, timeout)
//   timeout 是墙钟看门狗，不是虚拟时间预算：
//   delay(10.seconds) 在 timeout = 50.milliseconds 下照样通过（虚拟时钟瞬间推进）
//   协作式：只在挂起点抢占；不挂起的死循环/阻塞调用要靠 JUnit Timeout 或 CI 兜底
//   默认 60s；显式 timeout 覆盖 kotlinx.coroutines.test.default_timeout 系统属性
//   （runRuleTest 总是把 timeout 显式传给 runTest）

// 2) 有界等待（Wait.kt）
awaitUntil(5_000, "TUN 收到首包") { sink.packetCount >= 1 }   // 阻塞：真实线程/普通用例
awaitNever(200, "不得再发关闭包") { sink.packetCount > 1 }     // 反向：窗口内必须始终不成立
awaitUntilLazy(5_000, description = { "队列深度 ${queue.size}" }) { queue.isEmpty() } // 描述只在超时求值
awaitValue(description = "上行包", supplier = { sink.packetCount }, predicate = { it > 0 }) // 挂起：TestScope 下走虚拟时间
awaitValueLazy(description = { "最后观测 ${last.get()}" }, supplier = { last.get() }, predicate = { it > 0 })

// 3) Main 队列上有真实 IO 续体 / 无限轮询时（TestScopeWait.kt）：每次采样先 runCurrent()，绝不 advanceUntilIdle
awaitMainQueueUntil(timeoutMs = 5_000, description = "列表加载") { vm.items.isNotEmpty() }

// 4) FakeTunSink：捕获 + 失败/阻塞开关
val sink = FakeTunSink()
sink.write(controlPacket)          // 控制包：失败只计 dropped，不抛
sink.writeBlocking(returnPacket)    // 回程：返回真实结果
assertEquals("ab", sink.text())     // 按写入顺序拼接（UTF-8）
sink.acceptWrites = false           // 全局：之后写入全部失败且不捕获（断言 dropped）
sink.failBatchWrites = true         // 只让 writeBlockingBatch 整体失败（测“批量失败 → 锁外关闭”）
sink.failWritesWhen = { it.isNotEmpty() && it[0] == 0x45.toByte() } // 只让命中的非阻塞 write 失败

// 5) FakeTunnelChannel：喂回程 / EOF / 建连异常
val channel = FakeTunnelChannel(sessionId = "S1")
channel.feed("HTTP/1.1 200 OK\r\n\r\n")  // 回程数据（内部复制，调用方可复用缓冲区）
channel.closeInput()                    // 回程 EOF：之后 read 恒 -1
val rejected = FakeTunnelChannel(connectThrows = IOException("boom")) // connect 记录后原样抛出
// 另有 connectResult=false / gateConnect()+releaseConnect() / loseSession()

// 6) ViewModelTestSupport：等状态 / 通道 / Deferred / 收尾（超时按真实毫秒）
awaitState(vm.state, description = "列表加载") { it.items.isNotEmpty() }
awaitChannelValue(vm.messages, description = "错误提示")
awaitDeferred(vm.loadJob, description = "加载任务")
vm.cancelAndDrain()  // 只 cancel 不 join 会偶发失败（在途 Default 续体漏进下一个用例）

// 7) 夹具：始终在 finally / @After 关闭
val fixture = TcpStateMachineFixture()
try {
    val sm = fixture.newStateMachine(plugin = FakeSocksPlugin(port))
    // 运行中切换 TUN 出口：provider 在每个写点重新求值
    val switched = fixture.newStateMachine(tunSink = null, tunWriterProvider = { if (cond) sinkA else sinkB })
    // 交互断言：stub 调用不计数，stub → 触发被测代码 → verify，例如
    fixture.stubExit("hk", hk); /* … 触发被测连接 … */ fixture.verifyExitLookups("hk")
    // 这些 helper 只断言夹具自己的 tunnelManager；给 newStateMachine(tunnelManager = other) 传了别的实例时，
    // 对 other 直接 Mockito verify。还有 verifyActiveOrFallbackReads(n) / verifyNoExitLookups() /
    // verifyExitStops(vararg ids) / verifyNoExitStops() / verifyNoTunnelStart()。
} finally {
    fixture.close()  // reset 状态机 + 关闭自建 SshIoDispatcher；幂等
}
val vpn = VpnControllerFixture()
try { vpn.newController() } finally { vpn.close() }

// 8) FakeTunnelFixtures：真 loopback SOCKS5 + 可控服务端行为
val server = FakeSocksServer(beforeConnectReply = { /* 应答写出前注入回程数据 */ })
// 其它控制点（均可省略，无参 = 原语义）：
//   FakeSocksServer(bannerThenClose = true)  应答后回 banner 再关闭（clean EOF 用例）
server.stallConnectReply = true                  // 卡住 CONNECT 应答（必须在 CONNECT 到达之前设置）
// … 触发被测连接 …
assertTrue(server.awaitConnect(5, TimeUnit.SECONDS)) // CONNECT 已解析
server.releaseConnectReply()                     // 放行
val upstream = server.received()                 // CONNECT 之后实际收到的上行字节
val plugin = FakeSocksPlugin(port, registerTunCallbackThrows = IllegalStateException("no callback"))
```

### 规则

1. **只允许有界等待**：用 `Wait.kt` / `ViewModelTestSupport` / latch deadline；禁止 `Thread.sleep`、
   禁止 `while (...) yield()` 类无界自旋（有 CI 挂死 26 分钟的前例）。
2. **fake vs mock**：边界需要可观测状态或真实字节流时用手写 `Fake*`（`TunSink`、`TunnelChannel`、
   真 loopback `FakeSocksServer`）；只关心调用与返回值的协作者用 Mockito `mock()` + `whenever`
   （`TunnelManager`、Repository、`Context`）。命名：`Fake*` 替身 / `*Fixture` 装配器 / `*Rule` JUnit 规则。
3. **ViewModel 里的无限轮询不能被虚拟时间推进**：有 `while (true)` 轮询协程时（如 `MainViewModel.init`），
   不要 `advanceUntilIdle`，也不要在 `runTest` 里用挂起版 `awaitValue`（调度器会把虚拟时间一路推光 → 假超时）；
   改用 `awaitMainQueueUntil`（每次采样先 `runCurrent()`）或 `ViewModelTestSupport` 的真实时钟等待。
4. **等真实线程就切真实调度器**：`withContext(Dispatchers.Default) { withTimeout(...) { ... } }`；
   `ViewModelTestSupport` 已内建这层，`awaitValue` 需自己包（`runTest` 的虚拟时钟推不动 `Dispatchers.IO/Default`）。
5. **夹具必须关闭**：`TcpStateMachineFixture`/`VpnControllerFixture.close()` 放进 `finally` 或 `@After`，
   否则自建的 `SshIoDispatcher` 线程与会话/对账 scope 会泄漏到后续用例。

### 采纳策略

**只在本来就要改某个测试文件时迁移**（机会式替换），一次一个文件并跑全量单测；禁止批量重写，
禁止为了统一风格改动已绿的用例。本地替身引用归零后再删除（grep 计数为证），
`scripts/check_test_baseline.py` 的用例下限只允许上调。harness 自身也有自测
（`HarnessSelfTest`/`WaitNegativeTest`/`WaitLazyDescriptionTest`/`TestScopeWaitTest`/`ViewModelTestSupportTest`/
`TcpStateMachineFixtureSelfTest`）：新增能力先补自测。

## 6. 发布

```bash
# 1) 改 appVersionCode / appVersionName
git commit -am "chore: bump version to X.Y.Z"
git push origin main
# 2) tag 触发 CI：lint/test → assembleRelease + bundleRelease →
#    签名指纹断言 → GitHub Release（APK ×2 + AAB）
git tag vX.Y.Z && git push origin vX.Y.Z
```

## 7. 项目结构

```
app/src/main/java/cn/srv0/sshinjector/
├── data/        local(Room/DataStore) + remote(ssh/tunnel/config)
├── domain/      model / usecase / vpn(核心) / obs(归因)
├── di/          Hilt modules
├── ui/          screen / component / theme / viewmodel
└── vpn/         SshVpnService / BootReceiver
app/src/test/    806 JVM 单测
app/src/androidTest/  真机测试（夜间跑）
docs/            用户指南、服务端、specs、diagrams
scripts/         覆盖率/用例基线/变异冒烟
```

## 8. 常见坑（摘要）

- Android 上 JSch 的 curve25519 不可用：KEX 必须含 ECDH，否则连 OpenSSH 10 失败。
- `keepAlive = 0` 是关闭心跳，不是 `delay(0)`。
- minSdk 33 的前台服务类型必须走 `startForegroundCompat`（`specialUse` 仅 34+）。
- 白名单空名单要退化为 SYSTEM DNS，否则假 IP 无路由断网。
- JSch 单 Session 单读线程：`max_input_buffer_size` 必须 1MB。
- Play 下载卡“等待中”可能是服务器 `gai.conf` 强制 IPv4 优先（见 Wiki Troubleshooting）。
- 多语言：用户可见文案不硬编码，四份 `values{,-en,-ru,-zh-rCN}` 同步。

更多见 `AGENTS.md`「Key Gotchas」。
