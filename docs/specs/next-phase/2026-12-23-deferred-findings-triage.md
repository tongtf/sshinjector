# 暂缓问题三分流 (2026-12-23)

> 输入: `docs/specs/2026-12-22-handoff.md` §3.4 的 7 条 + `docs/specs/2026-12-22-static-audit.md` 里仍未收口的项。
> 方法: 只读复验当前源码 (grep / 读文件), 已修的条目直接剔除并在 §4 留证; 每条结论都带 `file:function:line`。
> 决策口径已锁定: **最小修复 + 确定性单测**, 不做大重构; 优先级 P0 (立即) / P1 (下一批) / P2 (有空再说)。
> 复验基线: 2026-12-23 工作区 (五道 Gradle 门全绿的那一版)。

## 0. 总览

| # | 条目 | 现状 | 影响面 | 可能性 | 优先级 | 建议 | 工作量 |
|---|---|---|---|---|---|---|---|
| 1 | `DnsFakeIp.applyMapLimits` 淘汰顺序 | 仍成立 | 缓存命中率 | 每次降档 | P2 | later | S |
| 2 | `onDnsResponse` 不比对 QUESTION | 仍成立 | 缓存 + 路由映射 | 低 | P1 | fix now | S |
| 3 | 损坏应答产出两条 WARNING 归因 | 仍成立 | 归因噪声 | 低 | P2 | fix now | S |
| 4 | `AppUsageStore` 清理契约 | 时钟已修, 其余已文档化且有用例 | 无 | - | P2 | won't fix | - |
| 5 | `ChannelOpenPlanner` 账本/墙钟 | 仍成立 | 归因 + 预算 | 低 | P2 | fix now (5a) / later (5b) | S |
| 6 | 等长域名插入序 | 仍成立 | 文本行序 | 每次等长新增 | P2 | later | S |
| 7 | `isFakeHost` 的 mapped IPv6 | 仍成立 (已文档化) | 建连 5–9s | 极低 | P2 | won't fix | S (如需) |

结论: 7 条里 **5 条值得动作** (#1/#2/#3/#5/#6), **#4 已收口**, **#7 维持文档化例外**。

---

## 1. 逐条

### 1. `DnsFakeIp.applyMapLimits` 按迭代序淘汰, 过期条目没有优先权

- **现状**: `domain/vpn/DnsFakeIp.kt:applyMapLimits` (:100–131) 的淘汰段 (:118–129) 只按
  `dnsCache.entries.iterator()` 的顺序删 `toRemove = size - cache` 条。`dnsCache` 是
  `ConcurrentHashMap` (`domain/vpn/DnsInterceptor.kt:204`), 迭代序与过期时间无关。
  对照 `domain/vpn/DnsCache.kt:cacheDns` (:49–67): 那里是"先 `removeIf` 清掉**全部**过期条目,
  仍超限才按迭代序删"。
- **为什么只影响命中率**: 30s 清理线程 (`domain/vpn/DnsInterceptor.kt:init` :241–259) 本来就会
  `dnsCache.entries.removeIf { expireAt < now }`, 所以过期条目最多再活 30s; 淘汰顺序不会让谁读到错答案。
- **既有用例已刻意钉住当前行为**: `DnsMapLimitsTest.kt:129–142`
  (`cache trim gives expired entries no priority`), 文件 KDoc :17 也写明"淘汰只看迭代顺序"。
  修复必须同步改这两处, 否则就是改代码不改契约。
- **修复 (S)**: 把 `cacheDns` 的淘汰段抽成 `DnsCache.kt` 的同包 helper
  `trimDnsCacheTo(capacity)`, `cacheDns` 与 `applyMapLimits` 共用; 语义统一为"过期全清 → 仍超限按迭代序"。
- **测试计划**: `DnsMapLimitsTest` ① 混合 3 条过期 + 2 条新鲜, 容量压到 2 → 断言只剩 2 条新鲜条目;
  ② 保留原 `10 → 4` 的精确容量断言 (全新鲜时仍恰好压到容量)。
- **改动文件**: `domain/vpn/DnsCache.kt`、`domain/vpn/DnsFakeIp.kt`、`app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsMapLimitsTest.kt`。
- **依赖/冲突**: 无; 与 DNS 相关的其它流 (若有) 需要错开这两个文件。

### 2. `DnsSystemResolver.onDnsResponse` 不比对 QUESTION

- **现状**: `domain/vpn/DnsSystemResolver.kt:onDnsResponse` (:213–309): 头部只校验 QR 与
  `header.id == queryId` (:235–243), 随后 `takePendingQueryOrNull(queryId)` (:245) 并直接拿
  `pending.question` 做缓存键 (:253) 与真实 IP → 域名映射 (:273–281)。应答里的 QUESTION 段从未参与比较。
- **影响**: ID 对得上但问题段不同的报文会被当成该查询的答案: 别人的 ANSWER 被写进**受害域名**的缓存键,
  且应答 IP 被映射到受害域名。`realIpToDomain` 反查不只喂日志/统计, 也是 CONNECT 与多出口路由的判据
  (`lookupDomain`), 所以这是状态污染而不只是缓存污染。
- **可能性**: 需要同时猜中 16 位 ID 与受保护 socket 的临时源端口, 且只能来自上游或本机伪造。低。
- **修复 (S)**: 在 `take` 之前取 `pendingQueries[queryId]`, 与 `response.question` 比对
  name + type (dnsjava 的 `Name.equals` 大小写不敏感), 不匹配就按现有"头部不匹配"分支打 DEBUG 丢弃,
  **保留 pending** (交给 30s 超时清理)。QUESTION 缺失也按不匹配处理 —— "缺失即放行"等于给伪造报文开后门。
- **测试计划** (`DnsOnResponseTest`): ① ID 相同、qname 不同 → `pendingQueries` 仍为 1、无应答入队、
  `dnsCache` 为空、`lookupDomain(应答 IP)` 为 null; ② 无 QUESTION 段的 NOERROR 应答被丢弃
  (钉住"缺失不放行"); ③ 既有 A/AAAA/TXT 成功用例保持绿。
- **改动文件**: `domain/vpn/DnsSystemResolver.kt`、`app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsOnResponseTest.kt`。
- **依赖/冲突**: 与 #3 同文件, 建议同批改、同批跑该测试类。

### 3. 损坏 DNS 应答产出两条 WARNING 归因键

- **现状**: 解析失败路径 `DnsSystemResolver.kt:onDnsResponse` (:226–231) 先打
  `DNS 响应解析失败` WARNING, 再调 `sendErrorResponse`; 后者在
  `domain/vpn/DnsQueryPipeline.kt:sendErrorResponse` (:478–491, 日志在 :485–491) 又打一条
  `DNS 应答错误` WARNING。第二个 catch (:299–307) 是同样的组合。
- **影响**: 一次损坏应答在「故障归因」里记成 **2 类 2 次** (`AppMetrics.normalize` 按 ` — ` 切静态前缀,
  两个键不同), 稀释占比。功能上已经回过 SERVFAIL, 无正确性问题。
- **可能性**: 每个损坏/截断应答必现; 事件本身少见。
- **修复 (S)**: 两处改成 `sendErrorResponse(pending, Rcode.SERVFAIL, logAsFailure = false)`
  —— 与 `abortPendingQuery` 同口径 (`domain/vpn/DnsResponseQueue.kt:21–28`, 那里已注释"调用方已按真实成因记过日志")。
- **测试计划**: `DnsOnResponseTest` 的 malformed 用例补断言 `AppMetrics.countsForTest()` 只含
  `DNS 响应解析失败` 且不含 `DNS 应答错误`; 保留现有 SERVFAIL / `StageCounters.dnsErrors` 断言。
- **改动文件**: `domain/vpn/DnsSystemResolver.kt`、`app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsOnResponseTest.kt`。
- **依赖/冲突**: 与 #2 同文件同测试类, 一起改最省验证成本。

### 4. `AppUsageStore` 清理契约 (trim 上限 / 并发删除 / 时钟)

- **时钟项已修, 不再成立**: `domain/vpn/AppUsageStore.kt:flushLocked` (:131–140) 只在开头取一次
  `LocalDate.now()`, 门控日 `day` 与 `pruneRetentionLocked(today)` 都从它派生; `pruneRetentionLocked`
  (:193–211) 不再读时钟, `retentionCutoff` (:385) 是纯函数。
- **并发删除**: 所有删行 (`deleteBefore` / `deleteOldestDay`) 与 `add` 都在同一把 `writeLock` 内
  (:126–129), 单进程内没有第二个删行入口; `deleteOldestDay` 的 `MIN(day)` 子查询在单条 SQL 内原子
  (`data/local/dao/AppUsageDao.kt:53–55`)。
- **契约已文档化且有用例**: 单轮 `MAX_TRIM_DAYS_PER_CYCLE` 上限 (KDoc :196–204、:372–376;
  `AppUsageStoreTest.kt:586–599`), `deleteOldestDay() <= 0` 提前停 (:601–611), 跨日重新武装 (:613–627),
  取消原样上抛 (:530–548)。
- **唯一残留**: 循环里每轮都 `countAll()` (:198–203), 而 `deleteOldestDay()` 本身返回删除行数
  → 至多 30 次多余的 COUNT。表上限 2 万行、每天一次, 没有可测收益。
- **结论**: **won't fix** (P2)。将来若动: `rows -= persistence.deleteOldestDay()` 即可, 不加新契约。

### 5. `ChannelOpenPlanner`: `attempted` 无自身上界 + 墙钟 deadline

- **现状**: `data/remote/ssh/ChannelOpenPlanner.kt`: `deadlineAtMs = clock() + totalBudgetMs` (:32),
  `attempted` (:34), `nextAttemptMs()` (:49–59) 只在 `attemptMs > 0` 时自增、**自身不设上界**;
  秒拒判据要求 `attempted == candidateCount` (`data/remote/ssh/ChannelOpenBudget.kt:45–49`);
  唯一调用方按候选列表循环 (`data/remote/ssh/JschSshClient.kt:377–381`)。
- **5a 影响**: 目前等式恰好成立, 靠的是调用方纪律而不是 planner 不变量。将来任何"重试/二次遍历"的调用方
  都会让 `attempted > candidateCount` → 秒拒 INFO 静默退化成 ERROR, 或者多烧总预算做重复尝试。
- **5b 影响**: 墙钟 deadline 无回跳防护: `currentTimeMillis` 回跳会**延长**总预算
  (代理 10s 关连接的前提失效); 前跳会提前 break, 把秒拒错归成 ERROR (保守方向)。
- **可能性**: 低 (需要改调用方, 或 NTP/手动改时间)。
- **修复**: 5a (S, 现在) `nextAttemptMs()` 开头 `if (attempted >= candidateCount) return 0`;
  5b (S, 以后) planner 内用"已见最大 now"夹住回跳 (`lastNowMs`), 或默认时钟改单调时钟
  (注意 `ChannelOpenBudget.isRecentlyStalled` 用的是另一套墙钟, 不要混)。
- **测试计划** (`ChannelOpenPlannerTest`): ① 5a: `candidateCount = 2`, 连续取 3 次 →
  第 3 次为 0、`attempted` 仍为 2、秒拒判据仍为 true; ② 5b: 注入回跳时钟 (0, 8500, 7000) →
  第三次尝试的超时不得大于 `9000 - 8500 = 500`。
- **改动文件**: `data/remote/ssh/ChannelOpenPlanner.kt`、`app/src/test/java/cn/srv0/sshinjector/data/remote/ssh/ChannelOpenPlannerTest.kt`。
- **依赖/冲突**: 无; `JschSshClient` 不用改。

### 6. `RoutingRuleText` 等长域名插到已有规则之前, 与 codec 规范排序不一致

- **现状**: `domain/vpn/routing/RoutingRuleText.kt:domainInsertIndex` (:85–100, 判据 `<=` 在 :92)
  把同长度的新域名插到已有规则**之前**; `SimpleRoutingPolicyCodec.toText` 的规范序是
  长度降序、同长按字母 (`domain/vpn/routing/SimpleRoutingPolicy.kt:227–236`)。
  `RoutingRuleTextTest.kt:43–51` 当前钉住的正是"b.example.com 插到 a.example.com 之前"。
- **影响**: 简单模式保存一次就把行序翻成字母序 (往返不幂等)。行序即优先级, 但等长且互不为后缀的域名
  不可能同时匹配同一主机 → **路由语义不变**, 纯粹是稳定性/可读性。
- **可能性**: 每次给等长域名加规则。
- **修复 (S)**: `domainInsertIndex` 收新后缀, 判据改为
  `d.length < n || (d.length == n && d > newSuffix)`; 同步改 `RoutingRuleTextTest.kt:43–51`。
- **测试计划**: ① `a` 在前时新增 `b` 仍排在 `a` 之后; ② 新增 `0` 排在 `a` 之前;
  ③ 往返幂等: `SimpleRoutingPolicyCodec.toText(parse(result))` 与 `result` 的域名块逐字节一致。
- **改动文件**: `domain/vpn/routing/RoutingRuleText.kt`、`app/src/test/java/cn/srv0/sshinjector/domain/vpn/routing/RoutingRuleTextTest.kt`。
- **依赖/冲突**: 与任何改 routing 文本的流冲突; 本批无。

### 7. `VpnNetwork.isFakeHost` 不识别 IPv4-mapped IPv6

- **现状**: `domain/vpn/VpnNetwork.kt:isFakeHost` (:56–71) 只认 `198.18.`/`198.19.` 前缀与
  `fdXX:` 首段; `::ffff:198.18.0.1` 不命中。字节形 `isFakeIp` (:37–48) 对同一字面量命中,
  因为 `InetAddress.getByName` 会把 mapped 形态还原成 IPv4。
  该偏差已被 `VpnNetworkTest.kt:108` 与 :119–127 显式钉住, 注释写明"零分配快判, 不拆包"。
- **实际可达性**: SOCKS 的 ATYP=IPv6 走 `InetAddress.getByAddress(bytes).hostAddress`
  (`domain/vpn/Socks5Handshake.kt:153–163`), mapped 形态已经坍缩成 `198.18.x.x` → 命中。
  只有客户端把 mapped 字面量当**域名** (ATYP=DOMAIN) 发送才会漏。
- **影响**: 漏判时 `domain/vpn/Socks5TargetConnector.kt:connectToTarget` (:57–77) 把它当真实主机交给 sshd
  → 5–9s 尝试后失败; 若识别出来, 反查成功就直连域名, 失败则立刻 0x03。
- **可能性**: 极低 (现实客户端不会发这种 hostname)。
- **修复 (如需, S)**: `isFakeHost` 先零分配剥 `::ffff:` 前缀再判 IPv4 前缀, 并更新
  `VpnNetworkTest` 的 `documentedStringFormDiffs` 例外表。
- **结论**: **won't fix** (P2); 真机见到这种 hostname 再改。

---

## 2. 审计新增 (verified still open)

- **A. 测试卫生债**: 实测 `Thread.sleep` 27 处, 其中 1 处是 `TestHygieneTest.kt:27` 的说明文字
  → 真实 26 处 (Socks5AuthTest 5 / TcpCloseBannerTest 4 / TunWriterTest 3 / TcpWindowGateTest 3 …);
  `.await()` 31 处 (审计时 30, 有文件新增)。`TestHygieneTest` 明确暂不纳入 sleep。
  **建议 later P2**: 只在正好改到那个文件时顺手换有界 latch / `withTimeout`, 不做批量 rewrite。
- **B. 文件行数余量**: `TcpStateMachine.kt` 600/600、`SshVpnService.kt` 594、`VpnController.kt` 557。
  任何新增逻辑必须进协作者, 否则 `check_file_size.py --strict` 立刻红。
  **建议 later P2**: 纯纪律项, 不需要代码改动。

## 3. 复验记录 (已收口, 不再列入)

- `AppUsageStore` 的 day/cutoff 两次时钟读数 —— 已统一为一次 `LocalDate.now()` (`AppUsageStore.kt:131–140`)。
- `DnsFakeIp.applyMapLimits` 的欠删计数 —— 超出量已在循环前一次算出 (`DnsFakeIp.kt:121–128`)。
- `LruStringMap` 快照后并发 `put` 导致误删新条目 —— `trim` / `removeByValue` 已用两参 `remove`
  (`LruStringMap.kt:76–84`、:86–95), 并有 `afterVictimSnapshot` 确定性复现钩子。
- `CidrRoute` 的地址族/越界守卫 —— 构造期 `require(prefixLength in 0..maxPrefix)` (`CidrRoute.kt:30–35`),
  `matchesRaw` 显式 `ipSize` 检查 + 无溢出的减法边界 (`CidrRoute.kt:97–123`)。
- 静态审计里的 stale diagram —— `docs/diagrams/architecture-system.html` 已无 `SystemDnsNetwork` (0 命中)。

## 4. 首批建议 (2–3 项)

1. **#2 QUESTION 交叉校验** (P1, 安全面, S) —— 唯一影响路由映射状态的一条。
2. **#3 双 WARNING 归因** (P2, 观测面, S) —— 与 #2 同文件同测试类, 同批改、同批验证。
3. **#5a `attempted` 自限** (P2, 不变量, S) —— 3 行代码 + 1 条确定性用例。

验收 (JDK 17): `./gradlew testDebugUnitTest`、`./gradlew ktlintCheck`、`./gradlew detekt`;
改动 `DnsSystemResolver.kt` 后另跑 `./gradlew assembleDebug`。三项都不新增文件, 不触碰 600 行预算。
