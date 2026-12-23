# UI / ViewModel 测试覆盖计划 (2026-12-23)

> 范围: `ui.viewmodel` 与 `ui.screen.*` 下的 **16 个 ViewModel** 及其抽出的纯函数协作者。
> 本阶段只做 JVM 单测, 不做 Compose 屏幕渲染测试 (裁决与理由见 §5)。
> 已锁定决策: 不新增 `Manager`/`Utils` 层; 不引入 Robolectric (除非 §5 决策矩阵翻案);
> 测试里禁止 `Thread.sleep` 与无界等待 (允许的等待词汇见 §3.2)。
> 现状口径 (`scripts/coverage-baseline.json`, 覆盖率流 2026-12-23 回写): `ui.viewmodel` **81.87%** · `ui.screen.server` 19.64% ·
> `ui.screen.settings` 13.52% · `ui.screen.routing` 24.89% · `ui.screen.whitelist` 15.60% · `ui.screen.keymanager` **11.69%**。

## 1. 现状盘点

16 个 ViewModel (其中 `MainViewModel` 由 `MainViewModelNetwork`/`MainViewModelSession` 扩展组成,
`DomainStatsViewModel` 由 `DomainStats{UiState,Publishing,Routing,Membership,Actions}` 扩展组成):

| # | ViewModel | 所在包 | 构造依赖 (缩写) | 现有测试 |
|---|---|---|---|---|
| 1 | `MainViewModel` (+Network/Session) | `ui.viewmodel` | `Context`, `VpnController`, `ServerRepository`, `ServerDeleter`, `SettingsDataStore` | `MainViewModelFormatTest` (17, companion/状态映射), `ConnectingStatusTest` (3, helper), `MainViewModel{State,Network,Actions,HostKeyTrust}Test` (8/6/12/7), `PeakRateWindowTest` (10), `ConnectedDurationTest` (9) |
| 2 | `HintSettingsViewModel` | `ui.viewmodel` | `SettingsDataStore` | 无 (无测试文件) |
| 3 | `ResourceProfileViewModel` | `ui.viewmodel` | `SettingsDataStore`, `ResourceLimits`, `AppUsageStore`, `AppUidLabels`, `AppCategoryClassifier`, `Context` | `ResourceProfileViewModelTest` (12) |
| 4 | `SettingsViewModel` | `ui.screen.settings` | `Context`, `SettingsDataStore`, `StatsSuggestionStore`, `DomainStatsStore`, `VpnController` | `SettingsViewModelTest` (16) |
| 5 | `DomainStatsViewModel` | `ui.screen.settings` | 11 个: `DomainStatsStore`, `StatsSuggestionStore`, `DomainListManager`, `VpnController`, `DomainIpResolver`, `SettingsDataStore`, `AppUidProbe`, `AppUidLabels`, `ProxyExitRepository`, `RoutingTableStore`, `RoutingRuleEditor` | `DomainStatsViewModelTest` (24), `DomainStatsViewTest` (10, 仅纯函数 `matchesFilter`/`sortRows`) |
| 6 | `LogViewModel` | `ui.screen.settings` | `VpnController`, `RoutingRuleEditor`, `ProxyExitRepository`, `SettingsDataStore`, `ResourceLimits` | `LogViewModelTest` (6) |
| 7 | `SuggestionReviewViewModel` | `ui.screen.settings` | `StatsSuggestionStore`, `StatsListApplier` | `SuggestionReviewViewModelTest` (5) |
| 8 | `AdBlockSettingsViewModel` | `ui.screen.settings` | `SettingsDataStore`, `AdBlockManager` | `AdBlockSettingsViewModelTest` (24) |
| 9 | `DomainListSettingsViewModel` | `ui.screen.settings` | `DomainListManager`, `SettingsDataStore` | `DomainListSettingsViewModelTest` (10) |
| 10 | `ServerListViewModel` (AndroidViewModel) | `ui.screen.server` | `Application`, `ServerRepository`, `ServerDeleter`, `VpnController` | `ServerListViewModelTest` (7) |
| 11 | `ServerEditViewModel` | `ui.screen.server` | `ServerRepository`, `ServerDeleter`, `SshKeyManager`, `KnownHostsManager`, `SettingsDataStore` | `ServerEditViewModelTest` (11) |
| 12 | `ServerWizardViewModel` | `ui.screen.server` | `ServerRepository`, `SshKeyManager`, `ServerProvisionerContract`, `SettingsDataStore` | `ServerWizardViewModelTest` (12) |
| 13 | `KeyManagerViewModel` | `ui.screen.keymanager` | `SshKeyManager`, `Context`, `SettingsDataStore` | `KeyManagerViewModelTest` (8) |
| 14 | `WhitelistViewModel` | `ui.screen.whitelist` | `ServerRepository`, `InstalledAppsSource`, `SettingsDataStore` | `WhitelistViewModelTest` (6), `WhitelistFilterTest` (7, 仅纯过滤函数) |
| 15 | `MultiExitViewModel` | `ui.screen.routing` | `SettingsDataStore`, `ProxyExitRepository`, `ServerRepository`, `RoutingTableStore`, `VpnController`, `TunnelManager`, `RoutingRuleEditor` | `MultiExitViewModelTest` (7) |
| 16 | `MultiExitRulesViewModel` | `ui.screen.routing` | `SettingsDataStore`, `ProxyExitRepository`, `RoutingRuleEditor`, `InstalledAppsSource` | `MultiExitRulesViewModelTest` (6), `MultiExitRulesSaveTest` (2, 仅 `afterSave`) |

判读: 直接测到 ViewModel **实例**的现有 #1/#3/#4/#5/#6/#7/#8/#9/#10/#11/#12/#13/#14/#15/#16 (仅 #2 `HintSettingsViewModel` 仍无测试; 旧盘点只有 #7/#11/#12);
低覆盖的主因不是难测, 而是 `SettingsDataStore`/`VpnController` 这类重依赖没有统一的测试替身 (本波次已建 `testing/MainDispatcherRule`、`ViewModelTestSupport`、`Wait`)。

## 2. 纯 JVM 可测面 (逐 ViewModel 的精确用例)

> 记号: `[纯]` = 可直接调用的顶层/companion 纯函数或 data class 逻辑 (无需实例); `[实例]` = 需要构造
> ViewModel (依赖 mock/假实现); `[需 seam]` = 需先做 §4 末尾的最小抽取。

1. **MainViewModel** (+Network/Session)
    - `[纯]` `ratioLevel` 边界: `<0.5` OK / `0.5..0.99` WARNING / `>=1.0` BAD (现有 `MainViewModelFormatTest` 未覆盖;
      `formatBytes`/`formatMemorySize`/`formatDuration`/`buildStatusDisplay`/`nextDnsMode`/`dnsModeLabel` 已覆盖)。
    - `[实例]` `applyVpnStateToUi`: serverId=0 → 行状态表清空; Connected+verified+无 failedStep → `"Connected"`;
      Connected 未验证 → `"Degraded"`; Failed → 状态名; `exitIp` 只在 Connected 时透出, 断开恒 `-`;
      状态表只保留当前 serverId 一行; `resetPeakRate` 三个字段与 UiState 的 peak 同时归零。
    - `[实例]` `connect`: 已连接同一台 → 完全 no-op; 权限分支 (需 static mock `VpnService.prepare`) 只置
      `vpnPermissionIntent`/`pendingConnectServerId`, **不**置 Connecting; `startForegroundService` 抛错时
      收回 Connecting。
    - `[需 seam]` `observeSessionStats` 的 1s 峰值窗口与 `connectedDurationMs` 的单调锚点
      (`SystemClock`/`System.currentTimeMillis` 是静态调用, 现在不可控) → 抽纯函数后可测"计数器回退清窗 /
      窗口裁剪 / span<500ms 不出峰值 / wall 时钟回拨不倒退"。
    - 明确不测: `getDeviceIpv4/v6`、`getNetworkDetail`、资源监控死循环 (Android 服务 + 无界循环, 需 Robolectric)。
2. **HintSettingsViewModel**: `[实例]` 初值来自 flow; `setEnabled` 写库。2 例即可, 低优先。
3. **ResourceProfileViewModel**
    - `[实例]` init refresh 发布 tier/limits/quotas/caps/recommendations/labels/busy=false;
      `selectTier(CUSTOM)` 用 `customMaxConnections` 覆盖 preset, 非 CUSTOM 忽略自定义值。
    - `[实例]` `setCustomConnections` 夹在 `32..SshIoDispatcher.MAX_THREADS`。
    - `[实例]` `setCategoryPercent` 归一化后总和恒 100, 且置 `category_percents_manual=true`;
      `resetCategoryQuotas` 清键并回到档位默认。
    - `[实例]` 非法 CSV (`"1,2,3"`) → quotas 回落默认 (经 refresh 观察)。
    - `[实例]` `applyAnalysis` 后 `undoAnalysis` 原样回写快照 (tier/自定义上限/配额/手动标志/autoOptimize/caps)。
4. **SettingsViewModel**
    - `[实例]` 各 `StateFlow` 镜像 DataStore; `statsSuggestionCount = suggestionStore.state.size`。
    - `[实例]` `domainStatsCount` 每 30s 轮询一次 (`advanceTimeBy(30_000)` 断言 `size()` 调用次数),
      WhileSubscribed 5s 后停止。
    - `[实例]` `setDnsMode`: 未运行 → 只写库, **不** startService; 运行中 → `ACTION_REBUILD`; startService 抛错 →
      WARNING 进 `AppLogHub`。
    - `[实例]` `setProbeUrl("  ")` → `setProbeUrl(null)`; `clearMtu`/`clearKeepAlive` 委托。
5. **DomainStatsViewModel** (最大缺口)
    - `[纯]` `mergePending` (待确认方向合入 marks, 未知域名新建)、`isMatchableDomain` (IP 字面量/`.arpa` 大小写)、
      `noteFor` (命中行取用量, 缺行全 0)、`resolveAppLabels` (去重、`MAX_APP_LABELS` 截断、负 uid 跳过)。
    - `[实例]` `setQuery` 300ms debounce: 期间二次输入取消前一次, 到期只发布一次 (断言 `publishGeneration`)。
    - `[实例]` `setSort`/`setFilter` 立即发布; `publishRows` 代际过期不写; `replaceAllRowsIfCurrent`
      代际不符返回 false 且不覆盖, 相符返回 true 并写入。
    - `[实例]` `refresh` 取数异常 → `MSG_REFRESH_FAILED` 且 `loading=false`。
    - `[实例]` `resolveRealIp` 单飞 (resolving 非空时忽略)、空结果 → `MSG_IP_UNAVAILABLE`、
      `LOCAL_FALLBACK` → `remoteUnavailable=true`、成功 → `attachRealIp` 后行数据更新。
    - `[实例]` `applyDomainExit`: 非法域名 → 失败哨兵且不可撤销; APPLIED/APPLIED_DISABLED/UNCHANGED 三种映射;
      异常 → 失败且不可撤销; `undoRouting` 原样回写并清 canUndo; `clear` 重置 rows/total 并使在途发布失效;
      `applyRoutingState` 代际过期不写。
6. **LogViewModel**
    - `[实例]` 环形缓冲: cap 取 `limits.limits.logUiMax`, 超限只淘汰队首, `id` 单调递增, 快照 newest-last。
    - `[实例]` `clear` 按 `clearedAt` 剔除回放存量 (clear 前的 replay 不再出现); `formatEntries` 固定格式 golden。
    - `[实例]` `applyDomain` 三种结果 + 异常; `undo` 失败必须恢复 `routingCanUndo=true`; 连续同结果仍各弹一次
      (`token` 递增)。`LogDomainParser.domainOf` 已有独立测试, 不重复。
7. **SuggestionReviewViewModel** (在现有 5 例上补)
    - `[实例]` `undo` 失败保留撤销记录 → 再次 `undo` 会重试; 成功后才清空。
    - `[实例]` `discard`/`discardAll` 只动待确认列表; `applying=true` 时 `applySelected`/`undo` 直接忽略;
      `consumeTransient` 一次清三个一次性标志。
8. **AdBlockSettingsViewModel**: `[实例]` 初始规则 = 已保存内容; `setRules` 去掉行尾换行、空串落库 null;
    初始读取失败后空草案**不得**落库; `resetToDefault` 清键; `setRefreshInterval` 夹到 MIN..MAX。
    `[纯]` 计数/过滤 (注释与 `[` 头行剔除、大小写不敏感、预览上限 200 行) 经 `visibleRuleCount`/`filteredLines` 断言。
9. **DomainListSettingsViewModel**: `[纯]` `isValidDomainListUrl` 矩阵 (http/https 且有 host → true;
    空串/ftp/file/无 host → false); `[实例]` 非法 URL 不落库, `resetToDefault` 写默认, `updateList` 委托 manager。
10. **ServerListViewModel**
    - `[实例]` 首个发射后 `loading=false`; 流抛错 → `error` 带资源 + 保留上次列表 + `loading=false`;
      `connectedServerId` 只在 Connected/Disconnecting 且 server 非空时设置。
    - `[实例]` `connect`: 未知 id → 错误; 乐观 Connecting → 基线终态不收起; 见到 Connecting 后再终态才收起;
      Connected 需 id 匹配; Failed/Disconnecting 收起; 30s 超时收起; 旧 watchdog 不得清掉后续连接。
    - `[实例]` `toggleDefault` 读-改-写串行 (连点两次: 第二次看到第一次的结果)。
11. **ServerEditViewModel** (在现有 11 例上补)
    - `[实例]` 指纹读取"最新请求胜出": 第一次阻塞在闩锁, 第二次立即返回新值, 放行第一次后仍是新值;
      `resetHostKey` 使在途读取作废; 全局设置 combine 的每次发射映射成 `GlobalNetworkSettings`。
    - `[实例]` `refreshKeys` 失败 → error; `generateAndAssociate` 成功回调 alias / 失败 error;
      `load(-1)` no-op 且读不到配置时不回调。
12. **ServerWizardViewModel** (在现有 12 例上补)
    - `[实例]` `submitServerInfo` 会 trim name/host; 用户名非法 → 对应资源且不进入 provisioning;
      `retry` 只在 Failed/Tampered 时回收别名, Success 后重试复用同一别名。
    - `[实例]` `save` 幂等 (双调用只写一次, IN_FLIGHT 守卫); LocalOnly 用隧道账号保存;
      密钥生成失败 / `getPublicKey` 失败 → RESULT + Failed, 不卡在 PROVISIONING。
13. **KeyManagerViewModel**
    - `[实例]` 单把坏密钥不拖垮整表 (逐条 catch); activeKey 仍在列表则保留, 否则回落第一把;
      列表整体失败 → error 且不清空旧列表。
    - `[实例]` 生成/导入成功 → success + 刷新, 失败 → error; `deleteKey`/`deleteAllKeys` 返回 true/false
      并上报 error; `selectKey` 未知别名 no-op。
14. **WhitelistViewModel**
    - `[实例]` `togglePackage` 已是目标状态时跳过写库; 否则 add/remove; `setPackagesEnabled`: 空列表 no-op;
      只提交与最新集合不同的条目且**只调用一次** `setWhitelistPackages`。
    - `[实例]` 写操作经 `writeMutex` 串行 (第一个写入用可挂起的假实现卡住, 第二个不会先落库)。
    - `[实例]` `loadApps` 单飞 (在途时二次调用不再调 source); 失败 → `loadFailed=true` 且 `appsLoaded=true`
      且保留旧缓存; `refreshApps` 强制刷新。
15. **MultiExitViewModel**
    - `[实例]` 不支持原因矩阵: SYSTEM_DNS / 空白名单 → `supported=false`; DOMAIN_SPLIT → `supported=true`
      但 reason 保留; 其余 null。
    - `[实例]` 行映射: 无服务器名 → `"—"`, `referencedRules` 按规则文本计数, runtime 来自 `exitsState` 快照;
      `addExit` 上限 4 → `MSG_MAX_EXITS` 且不建, 唯一约束失败 → `MSG_NAME_TAKEN`, 其它 → `MSG_ADD_FAILED`。
    - `[实例]` `renameExit`/`deleteExit` 有活跃连接 → `MSG_EXIT_BUSY` 且不写库; 成功后 `routingTableStore.refresh()`;
      `deleteRules=true` 时删规则行; `setExitEnabled(false)` 调 `onExitDisabled(name)`, 运行中开启多出口 →
      `MSG_RECONNECT_REQUIRED`。
16. **MultiExitRulesViewModel**
    - `[实例]` init: 出口/已知出口来自启用项, apps 加载后 `appsLoading=false`; 任一失败 `finally` 收两个 loading。
    - `[实例]` `updateText`: issues 按行号排序、unresolved 去重排序、tooManyRules、hasNetworkRule、dirty。
    - `[实例]` `setMode` 矩阵: SIMPLE→ADVANCED 不凭空 dirty; ADVANCED→SIMPLE 不可表达时留在 ADVANCED +
      `MSG_SIMPLE_UNSUPPORTED`; 简单模式: 默认出口/应用 upsert/删除、非法域名 → `MSG_DOMAIN_INVALID`、
      非法出口引用 no-op。
    - `[实例]` `save`: 不可保存不写; SIMPLE 落规范化文本; 落库期间继续输入 → 只更新 savedText;
      无变化 → `MSG_SAVED`; 写失败 → `MSG_SAVE_FAILED`; `applyImportedText` 不自动保存 + `MSG_IMPORT_OK`;
      `exportText` SIMPLE 返回规范化文本。

## 3. 假实现 vs mock

### 3.1 选型

| 依赖 | 形态 | 选择 | 理由 |
|---|---|---|---|
| `ServerStore` / `ProxyExitStore` | domain 接口 | **假实现** (MutableStateFlow 承载状态) | 状态是断言语义的一部分; 每个用例都 stub 一遍会把行为散进测试 |
| `RoutingTextStore` / `RoutingTableSource` | domain 接口 | **假实现** + 真实 `RoutingRuleEditor`/`RoutingTableStore` | 直接测真实互斥读-改-写, 比 mock 掉 editor 更有价值 |
| `StatsListStore` | domain 接口 | 假实现或 mock | 视用例; `SuggestionReview` 沿用 mock `StatsListApplier` |
| `ServerProvisionerContract` | domain 接口 | 假 flow | 事件序列是输入, 用 `flowOf(...)` 最直观 |
| `DomainStatsStore` / `StatsSuggestionStore` / `ResourceLimits` | 纯 JVM 具体类 | **真实实例** | 无 Android 依赖、无参构造; 假数据经 `recordClose` 注入 |
| `SettingsDataStore` | data 具体类 (DataStore) | **mock** | 60+ 成员 + 需要 Android DataStore; 现有测试已用 `doReturn(flowOf(...)).whenever(settings).dnsMode` 模式 |
| `VpnController` | domain 具体类 (16 参构造 + 静态日志) | **mock 实例** | 构造成本高; 静态 `appLog*` 不受实例 mock 影响 → 见 3.2 的 Hub 复位 |
| `DomainListManager` / `AdBlockManager` / `InstalledAppsSource` / `AppUidLabels` / `SshKeyManager` / `KnownHostsManager` / `DomainIpResolver` / `TunnelManager` / `AppUidProbe` / `AppUsageStore` / `AppCategoryClassifier` | 具体类 | **mock** | 都带 Android/重依赖; Mockito inline 可 mock final Kotlin 类 |
| `Context` / `Application` | Android 框架 | **mock + 显式 stub** | `returnDefaultValues=true` 只兜底未 stub 的框架方法; `getString` 必须显式给值, 否则非空参数校验会 NPE |

### 3.2 Mockito 能力与测试基座约定

- **能 mock**: final Kotlin 类与 final 方法 (mockito-kotlin 5.4.0 → Mockito 5 默认 inline mock maker;
  仓库已有 `SshKeyManager`/`SettingsDataStore` 的 mock 先例)。
- **不能/不应 mock**: 扩展函数 (编译成静态方法; 所以生产代码保留了成员入口, 如 `SshKeyManager.getPublicKey`);
  `object` 单例 (`AppLogHub`、`VpnNetworkMonitor`) 的普通 mock; `@JvmStatic` companion 成员经实例 mock;
  `inline` 函数。`mockStatic` 只在 `VpnService.prepare` 这类静态系统入口上偶尔使用 (一个用例, 不是默认手法)。
- **suspend 依赖**: 用 mockito-kotlin 的挂起 stub 或 `doSuspendableAnswer` + `CompletableDeferred` 控制交错 (不要用阻塞闩锁占住测试调度线程)。
- **Main 调度器**: 构造 ViewModel 之前 `Dispatchers.setMain(StandardTestDispatcher(testScheduler))`
  (建议落成 `testing/MainDispatcherRule.kt`, 用 `TestWatcher`); 构造之后再设会漏掉 init 里的 launch。
- **生命周期与静态状态**: 每个用例 `finally { vm.viewModelScope.cancel() }` (仓库既有写法) 或 `ViewModelStore.clear()`;
  触到错误分支的用例必须在 `@Before`/`@After` 调 `AppLogHub.resetForTest()` + `clearLogs()` (照抄 `AppLogHubTest`),
  否则协程、`AppMetrics` 归因与节流表都会跨用例泄漏。
- **有界等待词汇** (只允许这些): `advanceTimeBy`/`runCurrent`; `withContext(Dispatchers.Default) { withTimeout(2_000) { flow.first { … } } }`
  (跨到真实 Default/IO 线程时, timeout 必须在真实调度器上才按真实时间计); Mockito `timeout(ms)` 校验;
  由测试自己完成的 `CompletableDeferred`; `CountDownLatch.await(2, SECONDS)` 只在 mock answer 内且由测试线程释放。
  **禁止**: 测试代码里的 `Thread.sleep`/`delay()`; 无超时的 `first()`/`join()`/`await()`; 对带死循环轮询的
  ViewModel (`MainViewModel`/`SettingsViewModel.domainStatsCount`) 调 `advanceUntilIdle` (会永不返回)。

## 4. 优先级 backlog (10–15 条)

### P0 (先做: 确定性高、锁的是已发生过的缺陷)

**P0-1 ServerListViewModel 连接转圈的终态判定** · `ui/screen/server/ServerListViewModelTest.kt` (新建)
设置: `Application` mock (`getApplication` 返回自身); `FakeServerStore` 首发一台服务器; `VpnController` mock,
`vpnState = MutableStateFlow(VpnState(status = Failed))`; StandardTestDispatcher 作 Main。
断言: `connect(id)` 后 `connectingServerId == id`; 同一 Failed 帧**不**收起 (基线排除); 发 Connecting 再发 Connected(同 id)
才收起; Connected(别的 id) 不收起; 30s 虚拟时间后一定收起; 旧的 30s watchdog 不得清掉新一次连接。

**P0-2 DomainStatsViewModel 搜索 debounce 与发布代际** · `ui/screen/settings/DomainStatsViewModelTest.kt` (新建)
设置: 真实 `DomainStatsStore` (用 `recordClose` 灌 3 行) + 真实 `StatsSuggestionStore`; 其余 mock
(`settingsDataStore.useRemoteResolve = flowOf(false)`, `proxyExitRepository.allExitsFlow = flowOf(emptyList())`,
`routingTableStore.current() = RoutingSnapshot.DISABLED`)。
断言: `setQuery("a")` → `advanceTimeBy(299)` 无新代际 → `advanceTimeBy(300); runCurrent()` 恰好一次; 期间再输入只保留
最后一次; `setSort`/`setFilter` 立即发布; 最终 `rows` 已过滤排序 (真实线程结果用 §3.2 的有界等待)。

**P0-3 LogViewModel 环形缓冲与一键路由** · `ui/screen/settings/LogViewModelTest.kt` (新建)
设置: `VpnController.logFlow = MutableSharedFlow(replay=0)`; 真实 `ResourceLimits` 并
`apply(DAY, DAY.preset().copy(logUiMax = 3), DAY.defaultQuotas())` 把上限调小;
`RoutingRuleEditor` mock 返回 `ApplyResult(previousText, enabled, changed)`。
断言: cap=3 时只留最新 3 条且 id 递增; clear 后旧 replay 不回来; APPLIED/APPLIED_DISABLED/UNCHANGED 三种 outcome;
undo 失败恢复 `routingCanUndo`; 同 outcome 连续两次 token 不同。

**P0-4 WhitelistViewModel 写路径串行与单飞** · `ui/screen/whitelist/WhitelistViewModelTest.kt` (新建)
设置: `FakeServerStore` (带 `enabledWhitelistFlow` 与可挂起的写闸门); `InstalledAppsSource` mock。
断言: 已启用时 toggle(true) 不写库; 批量启用只提交差异且只调一次; 第一个写入被挂起时第二个写入不会先落库;
`loadApps` 在途时二次调用 source 只调一次; 失败置 `loadFailed` 且 `appsLoaded=true`。

**P0-5 MultiExitRulesViewModel 重算与保存纪律** · `ui/screen/routing/MultiExitRulesViewModelTest.kt` (新建)
设置: `settingsDataStore.multiExitRules = flowOf(text)`; `proxyExitRepository.getEnabled()` / `allExitsFlow`;
`installedAppsSource.load()` 返回固定列表; `routingRuleEditor.replaceText` 用 `CompletableDeferred` 卡住。
断言: `updateText` 的 issues/unresolved/tooMany/hasNetwork/dirty; ADVANCED→SIMPLE 不可表达时留 ADVANCED + 消息;
保存期间继续输入 → `text` 不丢、`savedText` = 本次落库文本; 保存成功后 `canSave=false`, 失败后仍可重试。

### P1 (价值高, 需要稍多胶水)

**P1-1 MainViewModel.applyVpnStateToUi 状态矩阵** · `ui/viewmodel/MainViewModelStateTest.kt` (新建)
设置: mock `Context` (`getString(anyInt()) → "文案"`)、mock 依赖; 构造后不推进调度器, 直接调函数, 末尾取消 scope。
断言: §2-1 的五行矩阵 (serverId=0 清表、Connected/Degraded/Failed、exitIp 只在连接时)。

**P1-2 ServerEditViewModel 指纹请求竞态** · `ui/screen/server/ServerEditViewModelTest.kt` (扩展现有)
设置: `KnownHostsManager.getStoredFingerprint` 第一次阻塞在 `CountDownLatch` (由测试线程放行), 第二次立即返回 "new"。
断言: 放行第一次后 `storedFingerprint == "new"`; `resetHostKey` 之后的在途读取不写回。

**P1-3 ServerWizardViewModel 保存幂等与密钥回收** · `ui/screen/server/ServerWizardViewModelTest.kt` (扩展现有)
断言: 两次 `save` 只调一次 `saveServerEdit`; LocalOnly 用隧道账号; 密钥生成失败 → Failed 且 `deleteKey` 被调用;
`getPublicKey` 失败 → RESULT 而不是停在 PROVISIONING。

**P1-4 DomainStatsViewModel 真实 IP 解析单飞与回退** · `ui/screen/settings/DomainStatsViewModelTest.kt`
断言: resolving 期间的第二次点击被忽略; 空结果 → `MSG_IP_UNAVAILABLE`; `LOCAL_FALLBACK` → `remoteUnavailable`;
成功 → 真实 store 的行拿到 IP 并发布。

**P1-5 DomainStatsViewModel 一键出口与撤销** · 同上文件
断言: 非法域名 → `MSG_ROUTING_FAILED*` 且 `routingCanUndo=false`; 三种 outcome 映射; 异常路径; 撤销原样回写并清标志。

**P1-6 MultiExitViewModel 不支持原因与出口变更闸门** · `ui/screen/routing/MultiExitViewModelTest.kt` (新建)
断言: §2-15 的四类 reason; busy 时 rename/delete 拒绝且不写库; 上限 4; 唯一约束 → `MSG_NAME_TAKEN`。

**P1-7 SettingsViewModel DNS 模式副作用与统计轮询** · `ui/screen/settings/SettingsViewModelTest.kt` (新建)
断言: 未运行只写库; 运行中发 `ACTION_REBUILD`; startService 抛错 → `AppLogHub` 里一条 WARNING;
`advanceTimeBy(30_000)` 后 `domainStatsStore.size()` 多调一次, 取消订阅 5s 后停止。

### P2 (补洞, 可在覆盖率收口时做)

**P2-1/2 KeyManagerViewModel 列表容错、ResourceProfileViewModel 档位/配额/撤销** ·
`ui/screen/keymanager/KeyManagerViewModelTest.kt`、`ui/viewmodel/ResourceProfileViewModelTest.kt` (新建)
**P2-3/4 AdBlockSettingsViewModel、DomainListSettingsViewModel** · 各自同名测试文件 (新建)

### 需要的最小生产代码 seam (只列必要)

1. **S1** `MainViewModelSession`: 把 1s 峰值窗口计算抽成 `internal fun peakRates(...)` (纯函数),
   `observeSessionStats` 只负责取时钟并喂它。
2. **S2** `MainViewModelSession`: 把 `connectedDurationMs` 的锚点计算抽成
   `internal fun connectedDuration(startTimeMs, nowElapsedMs, nowWallMs, anchor: DurationAnchor)`。
3. **S3** (可选) 若 `ServerListViewModel.connect()` 因 `Intent(context, SshVpnService::class.java)` 在 JVM
   上不可构造而卡住: 把 `watchConnecting` 的终态判定抽成 `internal fun isConnectAttemptTerminal(...)` 纯函数;
   **不要**为测试引入新的 Service 包装层。`DomainStatsViewModel`/`MultiExitViewModel` 的 `Dispatchers.Default`
   段用 §3.2 的有界真实等待即可, 只有 CI 实测抖动时才考虑实例级 `internal var` 调度器钩子 (最后手段)。

## 5. Compose UI 测试: 本期**不做**

| 方案 | CI 能否执行 | 新增依赖/成本 | 能抓到什么 | 裁决 |
|---|---|---|---|---|
| Compose instrumented (`androidTest` + `ui-test-junit4`) | 否: 无设备/模拟器; 夜间 emulator workflow 已删, PR 只 `assembleDebugAndroidTest` | 已有依赖, 但永远只编译 | 布局/点击/语义树 | **否决 (本期)**: 写了也不会跑 = 死代码 |
| Robolectric + Compose | 是 (JVM) | 新依赖 + android-all jar 下载 + `@Config`/graphics 模式; 慢且易碎 | 组合期状态绑定 | **否决**: 收益集中在 VM 状态映射, §2 已覆盖; 违反"无新依赖"倾向 |
| Screenshot / Paparazzi | 是 | 新框架 | 视觉回归 | **否决**: 明确不做新框架 |
| ViewModel 状态测试 (本计划) | 是 | 无 | 文案/开关/校验/一次性消息映射 | **采纳** |
| 手工真机清单 | 手工 | 无 | 真实交互与渲染 | 保留 (`docs/specs/2026-10-18-device-verification-checklist.md`) |

理由: 屏幕 Composable 基本是 `collectAsState` + 布局, 真正会坏的是"状态 → 文案/开关/可点性"的映射,
那部分全在 ViewModel 里 (§2/§4 已覆盖); 等 CI 有模拟器 lane 或 Robolectric 决策翻案再补 UI 测试。

## 6. 验收标准与命令

- 全部新增用例通过, 且 `python3 scripts/check_test_baseline.py` 通过 (全绿后 `--update` 上调 `min_tests`, 当前下限 1668)。
- `TestHygieneTest` 通过: 新测试无 `@Ignore`/`Assume.`/`assertTrue(true)`/裸 `assert(`/`runCatching{}.isSuccess`;
  断言面棘轮只升不降。
- 每个用例: 有界等待 (§3.2 词汇表), ViewModel 作用域被取消, `AppLogHub` 被复位;
  `check_file_size.py --strict` 仍通过 (测试文件不受 600 行预算约束, 但生产 seam 改动必须守住)。
- 覆盖率: `ui.viewmodel` 与 `ui.screen.*` 各包行覆盖上升; 不允许下降后 `--update`。

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17

./gradlew testDebugUnitTest
python3 scripts/check_test_baseline.py            # 全绿后再 --update
./gradlew ktlintCheck
./gradlew detekt
./gradlew lint
./gradlew createDebugUnitTestCoverageReport -Pcoverage
python3 scripts/check_coverage.py                 # 只升不降; --update 由覆盖率流统一执行
```

## 7. 与其它计划的依赖

- **VPN 数据面计划**: `LogViewModel`/`MainViewModel` 消费 `VpnController.{logFlow, connectionStats, vpnState}`,
  `DomainStatsViewModel` 消费 `DomainStatsStore`(`recordClose`/`snapshot`) 与 `RoutingSuggestions`/`RoutingSnapshot`;
  数据面若改这些签名/语义, 本计划的测试构造器必须同批更新 (尤其是 `recordClose` 的 8 参接口)。
- **覆盖率计划**: 本计划的包 (ui.viewmodel / ui.screen.*) 直接喂 `coverage-baseline.json` 的 ratchet;
  `--update` 只允许一个流执行 (建议交给覆盖率流), 本计划只交代"新增了哪些包、涨了多少"。
- **测试基座 (harness) 计划**: `MainDispatcherRule` 与 `testing/Fake{Server,ProxyExit}Store` 只实现一次 (harness 流已建则复用, 否则本计划建在 `app/src/test/java/cn/srv0/sshinjector/testing/`)。
- **复用收口计划**: `formatBytes` 合并成 `ByteSizeText` 后, `MainViewModelFormatTest` 是既有守卫, 必须保持绿;
  本计划不重复它的 golden。

## Implementation status (2026-12-23)

静态盘点 (`grep -c '@Test'`, 本波次未跑 Gradle); 基座 `testing/{MainDispatcherRule,ViewModelTestSupport,Wait}.kt` 已被复用。

| 文件 | @Test | 对应计划项 |
|---|---|---|
| `ui/screen/server/ServerListViewModelTest.kt` | 7 | P0-1 |
| `ui/screen/settings/DomainStatsViewModelTest.kt` | 24 | P0-2 + P1-4 + P1-5 + MAX_APP_LABELS 预算 |
| `ui/screen/settings/LogViewModelTest.kt` | 6 | P0-3 |
| `ui/screen/whitelist/WhitelistViewModelTest.kt` | 6 | P0-4 |
| `ui/screen/routing/MultiExitRulesViewModelTest.kt` | 6 | P0-5 |
| `ui/viewmodel/MainViewModelStateTest.kt` | 8 | P1-1 |
| `ui/screen/server/ServerEditViewModelTest.kt` | 11 | P1-2 (部分: 指纹映射/reset, 缺"最新请求胜出"竞态) |
| `ui/screen/server/ServerWizardViewModelTest.kt` | 12 | P1-3 (部分: 新增主机指纹钉扎, 缺 save 幂等/密钥回收) |
| `ui/screen/routing/MultiExitViewModelTest.kt` | 7 | P1-6 |
| `ui/screen/settings/SettingsViewModelTest.kt` | 16 | P1-7 |
| `ui/screen/keymanager/KeyManagerViewModelTest.kt` | 8 | P2-1 |
| `ui/viewmodel/ResourceProfileViewModelTest.kt` | 12 | P2-2 |
| `ui/screen/settings/AdBlockSettingsViewModelTest.kt` | 24 | P2-3 |
| `ui/screen/settings/DomainListSettingsViewModelTest.kt` | 10 | P2-4 |
| `ui/viewmodel/{MainViewModelNetwork,MainViewModelActions}Test.kt` | 6+12 | §2-1 [实例] connect/disconnect/toggleDefault |
| `ui/viewmodel/{PeakRateWindow,ConnectedDuration}Test.kt` | 10+9 | §2-1 [需 seam] S1/S2 |
| `ui/screen/settings/SuggestionReviewViewModelTest.kt` | 5 | §2-7 (断言增强, 用例数未变) |

### 覆盖情况 (Top backlog 16 条)
- 完成 **14**: P0-1..P0-5、P1-1、P1-4、P1-5、P1-6、P1-7、P2-1..P2-4。
- 部分 **2** (未完成 **0**): P1-2 (指纹映射/reset, 缺"最新请求胜出"竞态)、P1-3 (缺 save 幂等/密钥回收)。
- §2 非 backlog 项: `HintSettingsViewModel` 仍无测试。

### 已知 harness 缺口 (各流反馈)

- **真实线程等待**: `Dispatchers.Default/IO` 段不随虚拟时钟走, 只能靠 `ViewModelTestSupport` 的 `withTimeout` (必须在真实调度器上计时); 带轮询的 ViewModel 禁止 `advanceUntilIdle`。
- **无 JUnit `@Rule Timeout`**: 防挂死只靠每处有界 `withTimeout` / Mockito `timeout(ms)` / 有界闩锁的约定, 漏一处就会挂 CI。
- **scheduler 共享靠约定**: 裸 `runTest` 只在 Main 是 TestDispatcher 时复用其 scheduler, 否则报 "Detected use of different schedulers" (故有 `MainDispatcherRule.runRuleTest`)。
- **Mockito 不能 mock 扩展函数/`object`**: 生产保留成员入口 (如 `SshKeyManager.getPublicKey`), `AppLogHub` 只能 `resetForTest()`, `mockStatic` 仅 `VpnService.prepare` 一处。

### 下一步建议 (3)
1. P1-2: `ServerEditViewModel` 指纹读取"最新请求胜出"竞态 + `resetHostKey` 作废在途读取。
2. P1-3: `ServerWizardViewModel` 的 `save` 幂等 (IN_FLIGHT 守卫) 与密钥生成失败回收。
3. §2 非 backlog: `HintSettingsViewModel` 2 例 (初值来自 flow / `setEnabled` 写库)。
