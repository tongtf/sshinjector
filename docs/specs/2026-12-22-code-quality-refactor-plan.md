# 代码质量优化任务规划 (2026-12-22)

> 基线: `main` @ `57701cf`, version 1.3.8。只读体检结论: detekt/ktlint 全绿、948 单测通过;
> 主要债务 = 巨型核心类 + domain→ui/data 分层倒置 + 编排层/UI 测试覆盖低 + 少量重复实现。
> 原则: **行为零变化** (协议语义、并发不变量、日志文案/级别/节流 key 一律不动), 每批可独立回滚,
> 每批单独提交并过五道门: `ktlintCheck` / `detekt` / `lint` / `testDebugUnitTest` / `assembleDebug`;
> 数据面相关批次额外跑 `python3 scripts/mutation_smoke.py`。

---

## 0. 文件拆分与单一职责标准 (所有批次共同遵守)

> 目标: 每个文件**只负责一件事**, 文件数量适中, 不产生 `Utils.kt` / `Helpers.kt` 这类杂物堆。

### 0.1 硬性规则

| 规则 | 标准 | 门禁 |
|---|---|---|
| 一文件一主类型 | 1 个 `class`/`object`/`interface`; 强关联的 sealed 族 / 小 data class 可同文件, 但同文件合计 ≤ 80 行 | 评审 + detekt `MaxLineLength` |
| 文件行数 | 普通文件 200–500 行; **硬上限 600 行** (超出必须拆) | 脚本 `scripts/check_file_size.py` (本期新增, 接入 CI) |
| 类行数 | 类体 ≤ 400 行 (含嵌套类型) | detekt `LargeClass.threshold: 600` (先从 1200 收紧到 600, 期间用 `@Suppress` 仅限未拆批次) |
| 函数数量 | 单类公开+私有函数 ≤ 20 | detekt `TooManyFunctions.thresholdInClass: 20` (先 30, 全部拆完后收到 20) |
| 函数长度 | ≤ 80 行; Composable 函数 ≤ 120 行 (detekt 默认忽略 `@Composable`, 用独立检查或 Code Review 约束) | 评审 |
| 分层依赖 | `ui` 只依赖 `domain` + 资源; `domain` 不 import `ui.*` / `data.*.dao.*` / `data.*.entity.*` / `data.*.preferences.*` 具体实现 | 新增 `scripts/check_layering.py` (禁用 import 白名单式校验) |
| 命名 | 文件名 = 主类型名; 禁止 `Utils`/`Helper`/`Common`/`Misc` 结尾 | 评审 |
| 拆分轴 | 按**职责/变化原因**拆 (编解码 / 状态持有 / 编排 / I/O / 诊断), 禁止按"前 500 行/后 500 行"机械切 | 评审 |
| 小文件约束 | 不拆出 < 80 行的琐碎文件; 若一个职责只有 1–2 个小函数, 合并进同职责主文件 | 评审 |
| 文档同步 | 拆/移文件后同步 AGENTS.md 中的 `file:line` 引用、`docs/diagrams/index.html` | 评审 |

### 0.2 拆分手法 (避免大爆炸与循环依赖)

1. **先搬纯函数/静态工具** (无状态、无锁、易测), 再搬**状态子对象**, 最后才剪**编排胶水**。
2. 跨文件的连接态 helper 首选**顶层 `internal` 函数 + 显式参数** (或在连接类上扩展), 不新建"什么都拿的 Manager"。
3. 原类保留对外签名; 被搬走的部分一律原样迁移 + 改可见性, **不改逻辑、不改文案、不改锁序**。
4. 每个大文件拆完后的预期形态 = 1 个主类 + 3~6 个同包协作者 (250–450 行/文件), 不是十几个碎片。
5. 被 `@Suppress("LargeClass")` / `TooManyFunctions` 掩盖的类, 拆到阈值以下后**删除对应 `@Suppress`** (suppressions 只减不增)。



### 0.3 已拍板的推荐方案 (2026-12-22)

| 决策点 | 结论 |
|---|---|
| `ServerRepository` / `ProxyExitRepository` | **方案 ①**: 迁到 `data/repository/`, 接口留在 domain (`ServerStore` / `ProxyExitStore`), `domain/usecase` 只依赖接口 |
| `AppUsageStore` | **抽持久化端口**: domain 定义 `AppUsagePersistence`, 实现在 `data/local/AppUsagePersistenceImpl`, Hilt `@Binds` |
| `AppLogHub` | **做** (Q1-4): 日志出口从 `VpnController` 抽到 `domain/obs/AppLogHub`, `VpnController.appLog*` 保留转发壳, 调用点 0 改动 |
| 根目录 `adblock_rules.txt` | **保留**: `SettingsDataStore.DEFAULT_ADBLOCK_REMOTE_URL` 指向仓库 `main` 分支的该文件 (jsDelivr 镜像的源), 不是遗留物。只删 `handoff.md` 与根 `evidence/` |
| 执行方式 | **10 路并行滚动** + **先拆分重构、最后统一测试验证** (中间不跑 Gradle, 末轮统一五道门 + mutation smoke) |

### 0.4 拆分施工协议 (强制, 禁止直接改旧文件拆分)

1. **先规划**: 开工前按 §0.1/§0.2 写清目标文件清单 (每个新文件的职责、来源符号、可见性变化); 清单未定不写代码。
2. **先完整复制到新文件**: 备份原文件到 `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/backups/` 后, 按计划为每个新文件写入**完整的最终内容** (从原文件原样复制所需符号, 仅做必要的 `private → internal` / 顶层化 / 显式传参; 不改逻辑/文案/锁序)。
3. **最后一步才切换旧文件**: 所有新文件就绪后, 用 `rename`/整体覆盖把旧文件替换为精简后的主文件 (一次性完整写入, 不用增量删除旧文件的片段); 旧文件若整体改名为新文件则 `mv`。
4. **符号可见性**: 搬出原文件的成员若被其它文件调用, 必须改为 `internal` 或 `internal fun` (同包顶层); 不留 `private` 跨文件引用; 用 `grep` 核对所有调用点。
5. **单一职责文件红线**: 新文件 200–500 行 (硬上限 600), 一个主类型, 不建 `Utils`/`Helper` 杂物文件, 不拆 <80 行碎片。
6. **不跑 Gradle、不提交 Git**: 并行改造阶段只做源码搬迁与静态自查; 全部批次合并后统一编译 + 单测 + 五道门 + mutation smoke, 再由编排者统一修编译问题。
7. **回报格式**: 新文件清单 (行数/职责) + 旧文件剩余行数 + 可见性变化清单 + 已 grep 核对的调用点 + 遗留风险。

---

## 1. 任务总览

| 批次 | 内容 | 风险 | 依赖 | 预估 |
|---|---|---|---|---|
| **B0 清理与基线** | 遗留物、TODO(pkg)、字符串资源、全限定名、文件大小/分层脚本 | 低 | 无 | 0.5–1d |
| **B1 日志模型下沉** | `LogLevel`/`LogLine` 移到 `domain/obs`; 抽 `AppLogHub` | 低 | 无 | 0.5d |
| **B2 分层边界收敛** | domain→data 12 处、ui→data ViewModel、`data/local` 远程职责迁包 | 中 | B1 | 1–1.5d |
| **B3 数据面拆分** | `TcpStateMachine`、`Socks5ProxyServer`、`DnsInterceptor` | 高 | B1 | 2–3d |
| **B4 编排层拆分** | `VpnController`、`SshVpnService` (+ 合并重复网络监听) | 中高 | B1, B2 | 2d |
| **B5 SSH 客户端拆分** | `JschSshClient` (+ 抽出文件内 object) | 中 | B1 | 1–1.5d |
| **B6 UI 拆分与 i18n** | 6 个巨屏拆分、ViewModel 巨类拆分、硬编码用户文案 | 低 | B1 | 1.5–2d |
| **B7 测试补强** | 编排层/ViewModel/UI 关键路径单测 + 覆盖率基线 | 中 | B4, B6 | 1.5d |
| **B8 门禁收紧** | detekt 阈值收紧、删 @Suppress、脚本接 CI、文档/图更新 | 低 | B3–B7 | 0.5d |

关键路径: B0 → B1 → (B2 ∥ B5) → B3 → B4 → B6 → B7 → B8。
每个批次结束时 `git status` 干净、单测 948+ 全绿、覆盖率不降 (改完若行数变动导致基线下降才允许 `check_coverage.py --update`, 且须在提交说明里写明原因)。

> **状态 (2026-12-22)**: 文件拆分基本完成 (`check_file_size.py --strict` 0 超限, 仅 `VpnController` 收尾), B1 模型下沉、B2 端口、B7 测试流与 B8 脚本/CI 基础均已落地; 剩余 = AppLogHub 接线、2 条分层遗留、统一五道门、mutation smoke、覆盖率基线更新 (各批注记见下)。

---

## 2. 分批任务明细

### B0 · 清理与基线

- **Q0-1 删除开发期遗留物** (低): 删除 git 跟踪的 `handoff.md` (内容停在 v1.0.7)、`evidence/{architecture,code-structure,terms}.md` (已被 `docs/` 取代)、根目录 `adblock_rules.txt` (生产只读 `assets/adblock.txt`, `SettingsDataStore.kt:95` 引用的是后者)。先 `grep` 确认无代码/文档引用, 有则改引用后再删。
- **Q0-2 收口 `AppUsageStore` 的 `pkg` TODO** (`domain/vpn/AppUsageStore.kt:66,155`):
  - `recordClose(uid, pkg: String?, ...)` 增加可选 `pkg` 参数; `TcpStateMachine.closeTcpConnection` 调用处传 `appIdentity?.packageOf(uid)` (由 `VpnController` 显式注入 `AppIdentity`, 与 `DomainStatsStore` 注入方式一致, 不依赖测试默认值);
  - DAO 已是 `COALESCE(excluded.pkg, pkg)`, 无需改 schema;
  - 单测: `AppUsageStoreTest` 增"带 pkg 落库 / pkg=null 不覆盖已有值"两例。
- **Q0-3 用户可见文案进 `strings.xml`** (中): ViewModel 里 `_error`/`message`/Snackbar 的硬编码中文 (如 `ServerListViewModel.kt:81,116,128,159`, `MainViewModel.kt:633,700,…`, `ServerWizardViewModel.kt:259,270,303,350`, `WhitelistViewModel.kt:159`) 改为 `@StringRes` + format 参数 (ViewModel 输出资源 id + args, Compose 侧 `stringResource(id, *args)`)。同步 `values{,-en,-ru,-zh-rCN}` 四份; `MainViewModelFormatTest` 增加新 key 解析校验。**日志类中文不动** (应用内日志以中文为判读口径)。
- **Q0-4 小修** (低): `VpnController.kt:115-117` 全限定类名改 `import`; `AppMetrics` 等保留。
- **Q0-5 新增门禁脚本** (低):
  - `scripts/check_file_size.py`: 扫描 `app/src/main/java/**/*.kt`, 校验 ≤ 600 行 (白名单文件带到期日期), 输出当前超标清单;
  - `scripts/check_layering.py`: 校验 `domain/**` 不得 import `ui.viewmodel.*` / `data.local.dao.*` / `data.local.entity.*` / `data.local.preferences.*` / `data.remote.tunnel.*` 实现类; `ui/**` 不得 import `data.local.dao.*` / `data.local.entity.*` / `androidx.room.*`;
  - 先以"warning"模式接 CI, B2/B8 完成后再切 error。两份脚本各配一组自测 (正则只认 import 语句, 不误伤 KDoc)。

> **状态 (2026-12-22)**: ✅ 已完成 (Q0-1~Q0-5) — 遗留物已删 (`handoff.md`、根 `evidence/`; `adblock_rules.txt` 按 §0.3 保留), `pkg` TODO 已收口, 四语种资源 + `MainViewModelFormatTest` 已同步, 两个脚本已落地并接 CI (warning 模式, 见 B8)。

### B1 · 观测模型下沉 (消除 domain→ui 反向依赖)

- **Q1-1** 新建 `domain/obs/LogLevel.kt`: 把 `ui/viewmodel/LogLevel.kt` 的 `enum class LogLevel` 原样迁移 (**去掉 `R.string` 依赖**——`labelRes` 改放到 UI 侧映射表 `ui/viewmodel/LogLevelUiLabels.kt` 的 `fun LogLevel.labelRes(): Int`, 避免 domain 依赖 `R`)。`labelRes` 引用只出现在 `LogScreen` 等 UI 文件, 用扩展函数保持调用点尽量不变; `MainViewModelFormatTest` 对映射逐枚举断言。
- **Q1-2** 新建 `domain/obs/LogLine.kt`: `data class LogLine` 从 `MainViewModel.kt:846` 迁出。
- **Q1-3** 批量改 import: 15 个 domain 文件 + `data/remote/ssh/{JschSshClient,SshKeyManager}` + `vpn/{BootReceiver,SshVpnService}` + 相关 ui/test 文件; 不保留 `ui.viewmodel` 的 typealias (避免旧路径复活)。
- **Q1-4** (可选, 收益大但单独提交) 抽出 `domain/obs/AppLogHub.kt`: 把 `VpnController` 的 `addLog/clearLogs/appLog/appLogThrottled/_logFlow/logFlow` 与 `AppMetrics` 计数收进独立单例对象, `VpnController` 静态 `appLog*` 保留为转发壳 (调用点 0 改动), 具体实现移到 Hub。这样"日志出口"与"VPN 编排"解耦, 也是 B4 拆 `VpnController` 的前置。
- 验收: `grep -rn "ui\.viewmodel\.LogLevel\|ui\.viewmodel\.LogLine\|ui\.viewmodel\.Log" app/src/main` 仅 UI 层命中。

> **状态 (2026-12-22)**: ✅ Q1-1~Q1-3 (`domain/obs/{LogLevel,LogLine}` 已下沉, 旧路径无 typealias); **Q1-4 进行中** — `domain/obs/AppLogHub.kt` 已抽出并有 `AppLogHubTest`, 但 `VpnController` 仍在用自己的日志出口, 转发壳尚未切到 Hub。

### B2 · 分层边界收敛

- **Q2-1 domain→data 依赖清单化为接口** (中): 按以下顺序逐个加 domain 侧端口, 实现留在 data 层并由 Hilt `@Binds`:
  1. `AppUsageStore` ← `AppUsageDao`/实体: 定义 `domain/vpn/AppUsagePersistence` (今日聚合写入/读取/清理接口), 实现在 `data/local/AppUsagePersistenceImpl`; 或更小步骤: `AppUsageStore` 下沉到 `data/local`? **二选一在开始前定**, 建议前者 (统计聚合逻辑是领域策略, 持久化是端口)。
  2. `TunnelManager` ← `TunnelPluginFactory`: 定义 `domain/vpn/tunnel/TunnelPluginProvider` 接口, `data/remote/tunnel` 实现, `TunnelModule` 绑定。
  3. `DnsInterceptor` ← `DomainListManager`: 提取 `domain/vpn/DomainMatcher`/`DomainListSource` 只读接口 (现只用于判断直连/代理域名), 实现由 data 提供。
  4. `ServerRepository` / `ProxyExitRepository`: 现位于 `domain/usecase` 却直接 `import` `data.local.dao.*` 与实体。二选一: ① 迁到 `data/repository/` 并抽出接口 (接口在 domain); ② 留在原地但 DAO/Entity 只出现在同包 `data/local` 的 adapter 里。**推荐 ①**, 变更面涉及所有注入点与 2 个测试。
  5. `SettingsDataStore` 在 `RoutingRuleEditor`/`RoutingTableStore`/`StatsListApplier`/`ServerDeleter` 中的直接引用: 定义 `domain/obs` 或 `domain/settings` 的窄端口 (只暴露用到的那几个键), 避免整个偏好存储成为领域依赖。
- **Q2-2 ui→data 收敛** (中): ViewModel 继续直接用 `SettingsDataStore` 读取简单开关可接受 (记录为显式豁免), 但以下必须改走 domain use case / repository: `KeyManagerViewModel`/`KeyAddScreen`/`BiometricAuth` 直接 `SshKeyManager`; `ServerEditViewModel`/`ServerWizardViewModel` 直接 `KnownHostsManager`/`SshKeyManager`; `MultiExitViewModel` 直接 `WhitelistDao`; `AdBlockSettingsViewModel`/`DomainListSettingsViewModel` 直接 manager。目标: `ui/**` 不出现 `data.local.dao.*`、`data.local.entity.*`、`room`。
- **Q2-3 `data/local` 职责归位** (低中): `RemoteListFetcher.kt` + 远程拉取逻辑 (AdBlockManager/DomainListManager 的下载/定时刷新/状态) 迁到 `data/remote/list/` 或 `data/list/`; 保留 `data/local` 只放 Room/DataStore/本地缓存。移动时保持类名与行为不变, 批量改 import; `TunnelModule` 等 DI 同步。
- 验收: `scripts/check_layering.py` 切严格模式 0 命中; 单测全绿; 覆盖率不降。

> **状态 (2026-12-22)**: 端口大部分已落地 (`ServerStore`/`ProxyExitStore`/`LastServerStore`/`TunnelPluginProvider`/`AppUsagePersistence`/`RoutingTableSource`/`RoutingTextStore`/`StatsListStore`, 实现在 data 层经 `@Binds`); `check_layering.py --strict` 剩 **2** 条 (均在 VpnController 拆分族: `VpnController.kt`→`SettingsDataStore`、`VpnResourceController.kt`→`AppLimitEntity`); 仍待办: `DomainMatcher` 端口与 `data/local` 远程职责归位。

### B3 · 数据面拆分 (高风险: 先建"行为锁定"再搬)

**前置**: 跑一遍 `mutation_smoke.py` 把现状作为对照; B3 每完成一个文件都重跑, 必须 23/23 捕获。

#### Q3-1 `TcpStateMachine.kt` (3002 行 / 65 函数) → 1 主类 + 5 协作者 + 1 独立对象

| 新文件 | 迁入内容 | 预估 |
|---|---|---|
| `domain/vpn/TcpStateMachine.kt` (保留) | 字段/companion/`processTcpPacket`/`createTcpConnection`/`closeTcpConnection`/`markEstablished`/`reset`/`cleanupStaleConnections`/`target`/`statsKey`/会话计数器/连接 map | ~750 |
| `domain/vpn/TcpConnection.kt` | 从 `TcpStateMachine` 迁出 `data class TcpConnection` (顶层 `internal`), 及其状态枚举 (若有嵌套) | ~250 |
| `domain/vpn/TcpPacketBuilder.kt` | `browserAckNumber`/`buildTcpResponsePacket`/`buildSynAckPacket`/`buildSynAckWithSeq`/`buildAckPacket`/`buildClosePacket`/`writeSynAck`/`parseSynWindowScale` (无状态, 输入包头/连接快照, 返回 `ByteArray?`) | ~450 |
| `domain/vpn/TcpDownlink.kt` | 回程路径: `writeTcpPayloadToTun`/`flushReturnBatch`/`flushPendingReturn`/`flushPendingReturnAsync`/`awaitFlowCapacity`/`flowAvailable`/`reportReturnQueueOverflow`/`reportDownstreamDrop`/`closeAfterFailedBatch` (持有 `pendingReturn*` + `flowLock`, 以类持有 `TcpStateMachine` 引用或回调) | ~500 |
| `domain/vpn/TcpUplink.kt` | 上行: `forwardToSocks`/`bufferPendingUpstream`/`flushPendingUpstream`/`logUpstreamStall` + 结尾的 `UplinkDrain`/`UplinkDrainResult` (现 `TcpStateMachine.kt:2898-3000`) | ~400 |
| `domain/vpn/TcpHandshake.kt` | SOCKS 握手与建连: `forwardSynToTunnel`/`forwardThroughBypass`/`readSocksFully`/`writeSocksFully`/`socksNegotiate`/`awaitLoopbackConnect`/`buildSocks5ConnectRequest`/`forwardThroughLocalSocks`/`selectExit`/`retryOnPrimaryIfAllowed`/`canRetryOnPrimary`/`releaseHandshakeResources`/`ForwardOutcome` | ~800 (若超 600, 把纯协议帧拆 `Socks5ClientFrames.kt` ~250, 剩下的编排 ~550) |
| `domain/vpn/TcpFakeIpLease.kt` | `acquireFakeIp`/`releaseUnusedFakeIps`/`fakeIpActiveConnCount`/`acquireCategoryPermitLocked`? (分类配额归 `TcpAdmission.kt` 或留在主类; 假 IP 一组单独成文件) | ~200 |
| `domain/vpn/TcpDiagnostics.kt` | `diagnostics`/`routingDiagnostics` + `reportTunnelBlackHole`/`reportSlowHandshakeRate`/`enqueueAppUidLookup` | ~300 |

> 锁纪律不变: `backpressureLock`/`flowLock`/`uplinkWriteLock`/`downlinkLock`/`synchronized(conn)` 的所有权**原样跟着状态字段走**, 协作者通过构造注入的 `TcpConnection`/回调访问; 迁移后逐条核对 AGENTS.md「关闭语义三条纪律」「回程缓存三条纪律」「单连接写序列原子性」并保持注释随代码迁移。

#### Q3-2 `Socks5ProxyServer.kt` (1640 行 / 47 函数) → 1 主类 + 4 协作者

| 新文件 | 迁入内容 | 预估 |
|---|---|---|
| `Socks5ProxyServer.kt` (保留) | 生命周期/accept/selector 事件环/回调注册表 (`registerTunCallback`/`registerTargetEofCallback`)/`close` | ~450 |
| `Socks5Connection.kt` | 现嵌套 `Socks5Connection` 类 (~139 行起, 含 `buffer`/`pendingWrites`/`pendingConnectData`/`backpressureLock`/`closeAfterFlush`) 提为同包 `internal class` | ~300 |
| `Socks5Handshake.kt` | 协议解析/应答构造: 认证协商、CONNECT 请求解析、`sendReply`/`sendErrorReplyAndClose`、非阻塞 `readSocksFully`/`writeSocksFully`、data 预读提取 | ~350 |
| `Socks5Relay.kt` | `relayFromTarget`、`handleWrite`/`pendingWrites` 排空、`closeWhenReturnFlushed`、零回程/空转诊断、背压 `enqueueToSsh`/`resumeLocalReadIfSpace` | ~500 |
| `Socks5TargetConnector.kt` | `connectToTarget`、`createDirectChannel` 调用/饱和拒绝/预算错误分类 | ~250 |

#### Q3-3 `DnsInterceptor.kt` (1611 行 / 56 函数) → 1 门面 + 4 协作者 (纯编解码可单测)

| 新文件 | 迁入内容 | 预估 |
|---|---|---|
| `DnsInterceptor.kt` (保留) | 对外公开 API + 会话代际 (`sessionGeneration`/`resetSessionState`) + 查询路由编排 (`processDnsQuery` 的决策骨架) + `protectSocket` | ~500 |
| `DnsMessageCodec.kt` | 纯 JVM DNS 报文解析/构造: 读问题/答案/附加记录、TTL/rcode 提取、`buildResponse`、`nextQueryId`、`OpenDns` 等 | ~400 |
| `FakeIpPool.kt` | 假 IP 分配/无符号 clamp/释放宽限 (`pendingFakeIpRelease`/`sweepPendingFakeIpRelease`/`cancelFakeIpRelease`)/`domainToIp`/`ipToDomain` 反向表维护/reuse | ~400 |
| `DnsCache.kt` | `dnsCache` 条目/只缓存成功答案/策略标签 `cacheEntryKey`/LRU trim/容量下限 (`applyMapLimits` 下发) | ~250 |
| `DnsSystemResolver.kt` | 受保护 socket 直查 (`sendDnsOverProtectedSocket`/`resolveLocally`/非 A-AAAA 回退/`onDnsResponse` 的 `realIpToDomain`)；过滤 `VpnNetwork.TUN_IP` 的上游选择 | ~350 |
| `DnsDiagnostics.kt` (可并入主类) | `diagnostics()` 文案拼装 | ~150 |

> 必须保留的公开面 (调用方: `VpnController`/`UdpRelay`/`TcpStateMachine`/`DomainIpResolver`): `lookupDomain`/`resolveLocally`/`processDnsQuery`/`onDnsResponse`/`applyResourceProfile` 对应的 `applyMapLimits`/`diagnostics` 等, 以编译期约束 + 既有 `DnsInterceptorTest`/`DnsInterceptorTest.real ip mappings...`/`resetFakeIpCounterNeverFallsBelowBase` 锁死。

#### Q3-4 其它 domain/vpn 大文件评估

- `AppUsageStore.kt` / `ResourceArbiter.kt` / `TuningAdvisor.kt` (~400–600 行) 暂不动 (已在合理区间); B3 完成后用 `check_file_size.py` 看剩余超限。

> **状态 (2026-12-22)**: ✅ 已完成 (`TcpStateMachine` 599 + 8 协作者、`Socks5ProxyServer` 390 + 4 协作者、`DnsInterceptor` 411 + 6 协作者, 全部 ≤600 行); 数据面单测随各流补强, **mutation smoke 本轮未运行**, 待最终统一跑并确认 23/23。

### B4 · 编排层拆分

#### Q4-1 `VpnController.kt` (2484 行 / 65 函数) → 门面 + 5 协作者

| 新文件 | 迁入内容 | 预估 |
|---|---|---|
| `domain/usecase/VpnController.kt` (保留) | `connect`/`disconnect`/`forceReset`/`updateDnsMode`/`rebuildTunInterface`/`setVpnInterface`/`updateState`/`reportHealth`/`reportConnectFailure`/`reportConnectStage`/`isVpnRunning`/`evaluateStageHealth`/`runSessionTeardown`/`connectMutex` 与状态流 | ~700 |
| `domain/usecase/VpnTunIo.kt` | `packetLoop`/`handlePacketLoopFailure`/`drainPackets`/`processPacket`/`extract*`/`shouldBypassVpnRaw`/`shouldBypassTcp`/`forwardDnsBypassPacket`/`writeDnsResponse`/`dnsResponseDeliveryLoop`/`startTunWriter`/`closeTunWriter`/`writeToTun` | ~750 (若超 600: 把 `forwardDnsBypassPacket`+`extract*` 放 `VpnPacketRouting.kt` ~350) |
| `domain/usecase/VpnStatsPublisher.kt` | `statsFlushLoop`/`emitDataPlaneSnapshot`/统计原子计数/快照格式化 (委托纯函数 `DataPlaneSnapshot`)/`resourceDiagnostics`/`appUidDiagnostics` | ~450 |
| `domain/usecase/VpnResourceController.kt` | `applyResourceProfile`/`recommendedTierForDevice`/`parseQuotas`/`autoOptimize`/`memoryWatchdog`/`handleMemoryPressure`/`trimCaches` | ~450 |
| `domain/usecase/VpnExitCoordinator.kt` | `startAdditionalExits`/`startAdditionalExit`/`onExitDisabled`/`evaluateExitHealth`/`exitDiagnostics`/出口对账 collector | ~300 |
| `domain/usecase/VpnRoutePlanner.kt` | `baseExcludedRoutes`/`dnsHostRouteOrNull`/`addSystemDnsBypassRoutes`/`getSystemDnsServers` (+ `SystemDnsNetwork.kt` 合并或保留) | ~250 |
| `domain/obs/AppLogHub.kt` (Q1-4 产物) | `addLog`/`clearLogs`/`appLog`/`appLogThrottled`/`logFlow`/`AppMetrics` 接线 | ~250 |

> 构造参数已是 16 个 (有 `LongParameterList` 注), B4 是顺带把"会话装配"改成 `@Inject` 协作者唯一入口, VpnController 只保留它们 + 对外方法。`connectMutex` 串行语义、`disconnectInternal`/`rebuildVpnInterfaceInternal` 不可重入约束原样保留。

#### Q4-2 `SshVpnService.kt` (1710 行 / 51 函数 + 1 个匿名类) → 服务壳 + 5 协作者

| 新文件 | 迁入内容 | 预估 |
|---|---|---|
| `vpn/SshVpnService.kt` (保留) | Service 生命周期 (`onCreate`/`onStartCommand`/`onRevoke`/`onTaskRemoved`/`onDestroy`/`onTrimMemory`)、动作分发、连接会话编排 (`connect`/`switchServer`/`performSwitch`/`disconnect`/`disconnectInternal`/`forceDisconnect`/`teardownSession`/`autoReconnect`/`canReconnectOnNetworkChange`/`scheduleReconnect`/`schedulePoolFailReconnectRetry`) | ~650 (若仍超: 重连调度的 `ReconnectScheduler` 独立) |
| `vpn/VpnNotificationController.kt` | `createNotificationChannel`/`startForegroundCompat`/`startForegroundWithNotification`/`updateNotification`/`updateHealthNotification`/`buildNotification`/`connectingLabel` | ~220 |
| `vpn/VpnNetworkMonitor.kt` | `registerNetworkCallback`/`networkCallback`/`validatedNetworks`/`currentPhysicalNetworkId`/`networkIdOf`/`handleNetworkBecameUsable`/`handleNetworkEvent`; 使用 `NetworkSwitchDecider` | ~330 |
| `vpn/VpnHealthProbeRunner.kt` | `startHealthMonitor`/`stopHealthMonitor`/`triggerHealthProbeNow`/`runHealthProbe`/`reportMergedHealth`/`resetReportedHealthStep`/`fetchExitIpIfNeeded`/`reserveExitIpFetchAttempt`/`mapConnectFailureToStep` | ~320 |
| `vpn/VpnInterfaceFactory.kt` | `buildVpnBuilder`/`establishVpnInterface`/`rebuildVpnInterfaceInternal`/`mergeGlobalSettings`/`whitelistSelection` | ~330 |
| `vpn/VpnObservers.kt` | `observeVpnControllerState`/`observeJschConnectionState`/`reportObserverFailure`/`registerUnlockReconnectReceiver`/`startWhitelistObserver`/`disconnectIfIdleOnFailure` | ~300 |

#### Q4-3 合并重复的网络监听/枚举

- **Q4-3a**: `MainViewModel.kt:94-129` 的 `networkCallback`/`registerNetworkCallback` 仅用于延迟 500ms 刷新 UI 网络信息。目标: 删除该监听, 改为订阅 `VpnController` 或 `SshVpnService` 已发布的网络事件/状态流 (如没有现成流, 在 `VpnNetworkMonitor` 暴露 `StateFlow<PhysicalNetworkSnapshot>` 给 ViewModel 只读消费)。避免"两份回调、两套语义 (一份缺 `NOT_VPN`/`VALIDATED`)"。
- **Q4-3b**: 把"枚举非 VPN、INTERNET、Wi‑Fi/蜂窝、VALIDATED 优先的物理网络"抽成 `domain/vpn/PhysicalNetworkSelector.kt` (纯函数, 接受网络快照列表), 由 `SshVpnService.currentPhysicalNetworkId()`、`SystemDnsNetwork`/`VpnRoutePlanner.getSystemDnsServers()` 共用; 新增单测覆盖"白名单模式下 activeNetwork 是 VPN 时必须排除"与"VALIDATED 优先"。

> **状态 (2026-12-22)**: `SshVpnService` ✅ 已拆 (591 + 6 协作者); `VpnController` **收尾中** (598 行, 已拆 `VpnTunIo`/`VpnStatsPublisher`/`VpnResourceController`/`VpnExitCoordinator`/`VpnRoutePlanner`/`VpnPacketRouting`/`VpnSessionLifecycle`) — 距 600 上限仅 2 行, 后续改动须先腾出行数; Q4-3 已抽 `PhysicalNetworkSelector`。

### B5 · SSH 客户端拆分 (`data/remote/ssh/JschSshClient.kt`, 2215 行 / 65 函数)

| 新文件 | 迁入内容 | 预估 |
|---|---|---|
| `JschSshClient.kt` (保留) | 公开 API/会话池生命周期 (`connect`/`disconnect`/共享池/健康检查入口/`createDirectChannel` 顶层编排/`getPoolDiagnostics`) | ~700 |
| `SshSessionPool.kt` | `PooledSession` 池数据结构/选中逻辑 (`healthy`/`suspect`/`lastOpenStallAtMs` 后置)、`candidates` 过滤、重建槽位 | ~350 |
| `JschChannelFactory.kt` | 通道打开: 窗口/包大小反射 (`setLocalWindowSizeMax`/`setLocalWindowSize`/`setLocalPacketSize` 及其缓存 Method)、通道配置 | ~350 |
| `JschTunnelChannel.kt` | `TunnelChannel` 实现 + `sessionId`/`transportAlive` + 读写桥接 | ~250 |
| `JschKnownHosts.kt` | 内嵌 `KnownHosts` 实现 (含 `KnownHostsRepositoryID`)、`saveTofu`/`parseChost`/主机密钥指纹信息 | ~350 |
| `TunedSocketFactory.kt` | 行 111 起的 `SocketFactory` 实现 + `SSH_SOCKET_BUFFER_SIZE` 缓冲设置 | ~150 |
| `RemoteCommandRunner.kt` | `execSingleShot`/`resolveIps`/`runDnsLookup`/`runExecLookup`/`BoundedSink` + TCP DNS 53 远端查询接线 | ~350 |
| `ChannelOpenBudget.kt` / `RoundTripProbe.kt` | 把文件内 `internal object ChannelOpenBudget` (行 547) / `RoundTripProbe` (行 578 附近) 各自独立成文件 (纯逻辑, 已有单测 `ChannelOpenBudgetTest`) | 各 ~150 |

> `RemoteLookup.kt`/`RemoteResolvePlanner.kt`/`ChannelCandidateOrdering.kt`/`AndroidKeyStoreIdentity.kt` 保持不动。Jsch 两处 session 工厂的 `max_input_buffer_size` 设置与 `JschAlgorithmWhitelistTest` 必须保持通过。

> **状态 (2026-12-22)**: ✅ 已完成 (`JschSshClient` 495 行 + `SshSessionPool`/`JschChannelFactory`/`JschTunnelChannel`/`JschKnownHosts`/`TunedSocketFactory`/`RemoteCommandRunner`/`ChannelOpenBudget`/`RoundTripProbe`/`JschPoolHealth`/`JschSessionAlgorithms`)。

### B6 · UI 拆分与 i18n

> Composable 拆分标准: 主屏文件只做状态采集 + Scaffold/导航 + 区块拼装; 每个区块一个 `private @Composable` 抽到同包独立文件或同文件内 ≤ 120 行; 公共组件放 `ui/component/`。避免把每块拆成独立文件导致碎片化——同屏区块函数可留在该屏的 `XxxSections.kt` 里 (一个屏 = 1 个 Screen 文件 + 0~2 个 Sections 文件)。

| 文件 | 现状 | 拆分方案 | 目标 |
|---|---|---|---|
| `ui/screen/settings/SettingsScreen.kt` | 849 / 单函数 654 | `SettingsScreen.kt` (状态+Scaffold+对话框); `SettingsSections.kt` (管理/网络/广告拦截/安全/关于 5 个区间函数, 每个 ≤120 行); `ui/component/SettingsComponents.kt` (`SettingsSection`/`SettingsRow`/`TextButton`/`ExactValueDialog`) | ≤ 350 / 400 / 250 |
| `ui/screen/server/ServerEditScreen.kt` | 810 / 单函数 521 | `ServerEditScreen.kt` (表单骨架+保存); `ServerEditFields.kt` (基础/隧道/密钥/高级字段区块); 共享 `OutlinedTextFieldRow`/`SwitchRow`/`KeyAliasSelector` 移 `ui/component/ServerFormComponents.kt` | 各 ≤ 400 |
| `ui/screen/keymanager/KeyManagerScreen.kt` | 817 / 451 | `KeyManagerScreen.kt` (列表+事件); `KeyDialogs.kt` (`GenerateKeyDialog`/`ImportKeyDialog`); `KeyListItem.kt` (`KeyListItem`/`KeyKindIcon`) | 各 ≤ 350 |
| `ui/screen/whitelist/WhitelistScreen.kt` | 645 / 360 | `WhitelistScreen.kt`; `WhitelistAppComponents.kt` (`AppListItem`/`AppIconCache` 独立 `AppIconCache.kt`) | ≤ 350 |
| `ui/screen/dashboard/DashboardScreen.kt` | 1166 | `DashboardScreen.kt` (骨架); `DashboardStatusCard.kt` (状态卡+InfoRow+pulse); `DashboardServerList.kt` (`ServersSection`/`ServerListItem`/`ServerContextMenu`/`ContextMenuItem`/`EmptyState`); `DashboardKeysSection.kt`; 颜色/内存比辅助函数同上 | ≤ 400 |
| `ui/screen/settings/DomainStatsScreen.kt` + `DomainStatsViewModel.kt` | 831 + 816 | Screen 拆 `DomainStatsScreen.kt` + `DomainStatsRow.kt`/`DomainStatsDialogs.kt`; ViewModel 拆纯逻辑: `DomainStatsPresentation.kt` (搜索/排序/筛选/展示行映射, 纯函数单测)、`DomainStatsMembership.kt` (membership 预算 60ms + `membershipLock`)、`DomainStatsCsvExport.kt`; ViewModel 只留状态与事件 (~350) | 各 ≤ 450 |
| `ui/screen/routing/MultiExitRulesScreen.kt` (827) / `MultiExitScreen.kt` (565) / `ResourceProfileScreen.kt` (775) | 中 | 同理: 每个 Screen 抽 1 个 `XxxSections.kt` + 共享组件; `ResourceProfileScreen.kt:766` 的 `formatBytes` 与 `MainViewModel.formatBytes` 合并到 `ui/component/Formatters.kt` | 各 ≤ 500 |
| 其余 500–600 行屏 (`ServerListScreen`/`ServerWizardScreen`/`AdBlockSettingsScreen`/`DomainListSettingsScreen`/`LogScreen`/`HelpScreen`) | 边缘 | 仅当 `check_file_size.py` 超 600 或函数超 120 行时处理 | — |

- **Q6-1**: `ui/screen/settings/LogScreen.kt` 等内嵌 `fun toast/exportableText` 提为管理 `remember` 的局部策略对象或 file-level helper, 减少超长 Composable。
- **Q6-2**: 弹窗/Toast/Snackbar 文案全部走资源 (与 Q0-3 合并验收)。

> **状态 (2026-12-22)**: ✅ 已完成 (6 个巨屏 + ViewModel 已拆且全部 ≤600 行; 用户可见硬编码文案已进 `strings.xml` 四语种, Q6-2 与 Q0-3 合并验收)。

### B7 · 测试补强 (覆盖率短板)

- **Q7-1 编排层可测性**: 为 `VpnController` / `SshVpnService` / `VpnController` 拆出的协作者引入最小可注入依赖 (假 `TunSink`、假 `TunnelPlugin`、假时钟/调度器); 先测已抽出的纯协作类:
  - `VpnRoutePlanner` / `PhysicalNetworkSelector`: 路由排除/系统 DNS 选择/白名单模式排除 VPN (对齐 `DnsInterceptorTest` 既有断言)。
  - `VpnStatsPublisher`: 快照文案/速率算术 (已有 `DataPlaneSnapshotTest` 覆盖纯函数) + 计数清零。
  - `ReconnectPolicy` 相关已有 `NetworkReconnectPolicy`/`PoolFailReconnectDecision`/`ConnectIntent`, 补 `VpnNetworkMonitor` 的去重/闸门顺序 (检验 `NetworkSwitchDecider` 接线)。
  - `AppLogHub`: `AppMetrics` 归因仍在唯一出口计数、节流 key 行为。
- **Q7-2 ViewModel**: 补 `ServerListViewModel` (error 并发/取消)、`DomainStatsViewModel` 拆出的展示纯函数、`KeyManagerViewModel` 列表加载失败不静默; 用现有 `MainViewModelFormatTest` 的 `R.string` 解析器风格。
- **Q7-3 覆盖率基线**: B7 结束后跑 `./gradlew createDebugUnitTestCoverageReport -Pcoverage && python3 scripts/check_coverage.py --update`; 目标: 整体 31.5% → **≥ 40%**, `domain.usecase` ≥ 50%, `vpn` ≥ 30%, `ui.viewmodel` ≥ 30% (按实际可测面在任务单确认时微调, 不设虚高目标)。
- **Q7-4 守卫**: 新增/调整测试不得触发 `TestHygieneTest` (禁 `@Ignore`/`Assume.`/恒真断言/`runCatching.isSuccess`); 断言面棘轮只升不降; 新单测同步 `test-baseline.json`。

> **状态 (2026-12-22)**: 进行中 — 各拆分流已补新单测 (11 个新测试文件: `AppLogHubTest`/`VpnPacketRoutingTest`/`PhysicalNetworkSelectorTest`/`Socks5HandshakeTest`/`TcpPacketBuilderTest`/`TcpSocksHandshakeTest`/`RoomAppUsagePersistenceTest`/`Settings*StoreTest` ×4 + 既有测试更新); **覆盖率基线未重跑**, `scripts/test-baseline.json` 仍为 927, 待统一 Gradle 运行后再 `--update`。

### B8 · 门禁收紧与收尾

- **Q8-1** detekt 阈值收紧: `LargeClass` 1200→600, `TooManyFunctions.thresholdInClass` 40→30 (最终 20); 逐个删除已达标文件的 `@Suppress("LargeClass","TooManyFunctions")` (清单: `TcpStateMachine`/`VpnController`/`SshVpnService`/`JschSshClient`/`Socks5ProxyServer`/`DnsInterceptor` 等); 仍超标的必须附理由与拆分计划日期。
- **Q8-2** `check_file_size.py` / `check_layering.py` 从 warning 切 error 接入 `.github/workflows/ci.yml` 的 `lint-and-test` job (单独步骤, 与 detekt/lint 分开, 避免同进程 OOM)。
- **Q8-3** 同步 `AGENTS.md` (Key Gotchas 中全部 `file:line` 与文件归属)、`docs/diagrams/index.html` (架构/序列图 file:line)、`docs/DEVELOPER_GUIDE.md` 目录结构。
- **Q8-4** 全量回归: 五道门 + `mutation_smoke.py` (23/23) + 手工核对 `docs/specs/2026-10-18-device-verification-checklist.md` 中受影响的文件路径引用。

> **状态 (2026-12-22)**: Q8-2 已接入 CI `lint-and-test` 的两个独立 Python 步骤 (warning 模式, 不判红): `check_file_size.py --self-test` + 扫描、`check_layering.py --self-test` + 扫描。Q8-1 **部分**: `@Suppress` 只剩 `DnsInterceptor` 的 `TooManyFunctions` 一条, 但 detekt 阈值**未收紧** (`LargeClass` 仍 1200, `TooManyFunctions` 仍 40)。Q8-3 已同步 `AGENTS.md` 文件地图与 `docs/diagrams/{index,architecture-system}.html`。
> **待办 (切 strict 前)**: 清掉 2 条分层遗留 (见 B2) 后把 CI 两个步骤改成 `--strict`; 收紧 detekt 阈值并删最后一条 `@Suppress`; Q8-4 全量回归 (五道门 + `mutation_smoke.py` 23/23 + 清单路径核对) 本轮尚未运行。`scripts/file_size_allowlist.json` 现为空 `{}` (`check_file_size.py --strict` 已通过)。

---

## 3. 验收总表

| 批次 | 验收 |
|---|---|
| B0 | 无引用断裂; 资源补齐 4 语种; `MainViewModelFormatTest` 新 key 全解析; 两个脚本自测通过 |
| B1 | domain 无 `ui.viewmodel.*` import; 948+ 测试绿; `LogScreen` chip 标签照常 |
| B2 | `check_layering.py` error 模式 0 命中; UI 无 DAO/Entity/Room import; `data/local` 仅本地存储 |
| B3 | 拆分后每个文件 ≤ 600 行; `TcpWindowGateTest`/`TcpCloseBannerTest`/`Socks5BackpressureTest`/`Socks5EofFlushTest`/`DnsInterceptorTest`/`UdpRelayTest` 等全绿; `mutation_smoke.py` 23/23 |
| B4 | `VpnController`/`SshVpnService` ≤ 600 行; 网络监听仅一份; 连接/重连/切换测试与 `SshVpnService` 相关既有纯策略测试全绿; `VpnControllerTest` 扩展通过 |
| B5 | `JschSshClient` ≤ 600 行; `JschAlgorithmWhitelistTest`/`ChannelOpenBudgetTest`/`RemoteLookup` 相关测试绿 |
| B6 | 所有 screen ≤ 600 行、单 Composable ≤ 120 行; 硬编码用户文案为 0; UI 截图/手测关键页 (设置/首页/服务器/统计) 正常 |
| B7 | 覆盖率目标达成且基线已提交; TestHygieneTest 通过; 新增测试全部有界等待/确实断言 |
| B8 | 脚本进 CI; 阈值收紧后 detekt 0 告警; 文档/图同步完成 |

## 4. 明确不做 / 保留项

- 不重写数据面算法、不改协议语义、不做"顺手性能优化"(纯搬迁批次)。
- `TcpStateMachine.forwardThroughLocalSocks` 等长流程函数因锁序与上下文耦合, 只做**按职责切文件**与必要的局部函数抽取, 不为凑行数硬拆。
- 不新增"Manager/Utils"式中间层; B2 的领域端口以"调用方实际用到的成员"为限, 不预造全面抽象。
- 不使用新框架/新依赖 (无新增库; 测试沿用 JUnit4 + 现有假实现)。
- 不支持重命名的公开 API 保持兼容 (调用点由编译器兜底)。

## 7. 剩余主体文件拆分计划 (2026-12-22, 锁定推荐方案后执行)

> 施工协议同 §0.4: 先写全新文件, 最后一次性覆盖/改名旧文件; 不直接在旧文件上增量删改。

| 原文件 | 目标文件 (同包) | 职责 | 状态 (2026-12-22) |
|---|---|---|---|
| `domain/vpn/DnsInterceptor.kt` | `DnsInterceptor.kt` / `DnsFakeIp.kt` / `DnsCache.kt` / `DnsSystemResolver.kt` / `DnsQueryPipeline.kt` / `DnsDiagnostics.kt` | 公共配置门面 / 假 IP 分配·宽限·映射 / 应答缓存 / 受保护 socket 与本地解析 / 远端查询·回包·建议 / 诊断与测试钩子 | ✅ 已完成 (主文件 411 行) |
| `domain/vpn/TcpStateMachine.kt` | `TcpStateMachine.kt` / `TcpConnection.kt` / `TcpPacketBuilder.kt` / `TcpDownlink.kt` / `TcpUplink.kt` / `TcpHandshake.kt` / `TcpFakeIpLease.kt` / `TcpDiagnostics.kt` | 会话·连接表·关闭·建立入口 / 连接状态 / 组包 / 回程闸门 / 上行排空 / SOCKS 握手·旁路 / 假 IP 与分类许可 / 诊断 | ✅ 已完成 (主文件 599 行) |
| `domain/usecase/VpnController.kt` | `VpnController.kt` / `VpnTunIo.kt` / `VpnStatsPublisher.kt` / `VpnResourceController.kt` / `VpnExitCoordinator.kt` / `VpnRoutePlanner.kt` / `VpnPacketRouting.kt` (已拆出) | 生命周期门面 / TUN 读写·包循环 / 统计发布 / 资源档位·看门狗 / 附加出口 / 路由与系统 DNS / 旁路判定 | 🔄 收尾中 (598 行, 距上限 2 行) |
| `data/remote/ssh/JschSshClient.kt` | `JschSshClient.kt` / `SshSessionPool.kt` / `JschChannelFactory.kt` (已拆出) / `JschTunnelChannel.kt` / `JschKnownHosts.kt` (已拆出) / `TunedSocketFactory.kt` (已拆出) / `RemoteCommandRunner.kt` / `ChannelOpenBudget.kt` (已拆出) | 公共 API·池生命周期·通道编排 / 会话池状态·重建 / 通道工厂 / TunnelChannel 实现 / known_hosts / socket 工厂 / 远端 exec·解析 | ✅ 已完成 (主文件 495 行) |

> 四个主体文件现均 ≤600 行; `scripts/file_size_allowlist.json` 为空 `{}`, `check_file_size.py --strict` 通过。
