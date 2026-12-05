# OCR 全项目扫描 — 第一批 triage (`domain/vpn`, 78 文件)

生成方式：`ocr scan --path app/src/main/java/cn/srv0/sshinjector/domain/vpn --batch by-directory
--no-plan --no-summary --max-tokens-budget 8000000`，耗时 35分22秒、8.19M tokens（超预算）。
原始结果 `/tmp/ocr-domain-vpn.json`：222 条（critical 1 / high 21 / medium 106 / low 94）。

> 原始输出**不可直接当 bug 清单**：已确认至少 2 条误报、若干条需结合调用链判断。
> 扫描期间 2 次 `code_search`（正则括号）与 1 次 `code_comment`（JSON）失败，少数文件可能漏审。

## 结论分级

### A. 确认属实（建议按序修）

| # | 位置 | 问题 | 依据 / 建议 |
|---|---|---|---|
| A1 | `domain/vpn/BackpressureGate.kt:49`、`:52` | ① 快路径 `channel.trySend` 不看 `full`：单槽已挂起 A、写协程腾出空隙但尚未 `resumeIfSpace()` 时，第二个生产者 B 直接进 Channel → **A/B 乱序**；② 锁内无条件 `pending = data`：槽已占用且 Channel 再次满时，第三个生产者覆盖 A → **静默丢字节**（所有丢弃计数仍为 0，最难排的形态）。 | AGENTS 明确 `enqueueToSsh`(eventLoop) 与 `enqueuePreconnectedData`(sshIoDispatcher) 会并发抢单槽。修：快路径加 `!full`；锁内 `pending != null` 时进有界后备队列或显式拒绝让上层保留 buffer 重试，**不得覆盖**。 |
| A2 | `domain/vpn/IpPacketParser.kt:233` | IPv6 载荷长度用绝对下标 `payloadStart - 40` 算扩展头长度；粘连包场景调用方先 `buffer.position(packetStart)`，`payloadStart` 因此含 `packetStart`，`actualPayloadLength` 少算该偏移（无扩展头也错），大偏移可成负数丢包。 | `parseIpv6ExtensionHeaders` 返回的是绝对 `pos`;调用链按绝对下标工作（AGENTS「地址/偏移均绝对」）。修：解析前记 `fixedHeaderStart = buffer.position()`，用 `payloadStart - fixedHeaderStart - 40`。 |
| A3 | `domain/vpn/Socks5ProxyServer.kt:924-978` | `createDirectChannel()` 成功但 `tunnel.connect(5000)` 抛异常时，`catch (e)` 只发 `0x05`，**没有 `tunnel.disconnect()`**；此刻 `targetTunnel` 尚未赋值，`close()` 也收不到它 → 通道永久挂在 JSch 静态 `Channel.pool`，持续灌 1MB 管道冻结整条 SSH 会话读线程。 | 同文件 `!connected` 与 `closedWhileConnecting` 两个分支都正确调用了 `disconnect()`，唯独异常路径漏掉；这正是文件多处 KDoc 警告的泄漏模式。修：`val tunnel` 提到 try 外，catch 里 `runCatching { tunnel?.disconnect() }` 后再回错误码。 |
| A4 | `domain/vpn/PacketProcessor.kt:72-77` | 100ms 统计/域名淘汰心跳是单个协程，body 无 try/catch；`syncToFlows()`/`maybeTrim()` 抛一次异常就永久停更（`SupervisorJob` 只保护兄弟协程）。 | 与 AGENTS 里 `VpnController.statsFlushLoop` 已加 try/catch 的教训同源。修：循环体 try/catch，`CancellationException` 原样上抛。 |
| A5 | `domain/vpn/AppUsageStore.kt:163-166` | `catch (_: Exception)` 包住 suspend `dao.add(...)`；`CancellationException` 是 `Exception` 子类，断开/VM 关闭时的取消被吞掉，循环继续对剩余 uid 写 Room。 | 与项目「取消必须原样上抛」纪律冲突。修：先 catch `CancellationException` → `requeue` 后 rethrow，再 catch 普通 `Exception`。 |
| A6 | `domain/vpn/GfwListMatcher.kt:29-32` | `matches()` 顺序为 `exceptSuffix → blockSuffix → exceptPattern → blockPattern`；域名同时命中「命中后缀」与「例外通配」时例外被忽略（例外后缀却能覆盖命中）。与「`@@` 例外优先级高于命中」的既定语义不一致。 | 修：先评估全部例外（suffix + pattern）再评估命中规则；补一条交叉用例。 |
| A7 | `domain/vpn/TuningAdvisor.kt:97`、`:108`、`:129` + `UsageRecommendation.kt:59` | ① `CUSTOM` 档建议取 `preset()`=DAY，一键应用会把用户自定义容量全部改回 DAY；无数据时还把 120 悄悄降到 48。② `quotasFromUsage` 返回 null 时跨档仍沿用旧配额，`validateQuotas` 可能拒绝。③ `UsageRecommendation.recommend` 不认 `manualAppUids`，手动锁定的上限被自动建议覆盖。 | AGENTS 明确「手动值永不被覆盖/撤销」。修：CUSTOM 基于 `currentLimits`；换档回退 `suggestedTier.defaultQuotas()`；recommend 接受并过滤 manualUids（或在 advise 合并处过滤）。 |
| A8 | `domain/vpn/routing/ExitRuleParser.kt:336`、`:360` | ① `looksV4` 只查「3 点+全数字」，`300.1.1.1`/半成品 `192.168.1.` 会进 `InetAddress.getByName` 走真实 DNS（编辑器每次按键触发，可卡顿）。② 去重 key 用 `route.network.hostAddress`，但 `CidrRoute` 不把主机位清零，`203.0.113.0/24` 与 `203.0.113.9/24` 被视为两条，first-match-wins 让第二条静默失效。 | 修：逐段校验 0..255；key 先按 prefixLength 规范化网络地址。 |
| A9 | `domain/vpn/tunnel/TunnelConfig.kt:20` | `Socks5` data class 的 `toString()/componentN()/copy()` 会输出明文 `sshPassword`；日志/崩溃上报有泄露风险。 | 修：重写 `toString()` 脱敏（最低成本）。 |
| A10 | `domain/vpn/DnsInterceptor.kt:912` | 受保护 socket 未 `connect` 到上游 DNS，`receive()` 接受任意源应答；查询 ID 顺序递增 → 缓存投毒面。 | 真实面但属既有设计取舍；建议 `socket.connect(dstAddr, 53)`，需真机验证不影响 SYSTEM/白名单路径。 |

### B. 需人工核实（未确认可达/可能被上层闸门挡住）

| 位置 | OCR 问题 | 为什么暂不确认 |
|---|---|---|
| `domain/vpn/Socks5ProxyServer.kt:470` | `selectionKey` 跨 eventLoop/sshIoDispatcher 非 volatile，可能读到 null/失效 key，破坏背压 | AGENTS 说 interestOps RMW 由 `backpressureLock` 保护，但字段可见性本身未被锁完全覆盖；建议加 `@Volatile` + 局部快照，成本低可顺手修。 |
| `domain/vpn/TunWriter.kt:108-113` | `enqueue` 与 `close()` TOCTOU：生产者读到 `accepting=true` 后 close 跑完，条目入队后再无人 `failRemaining`，`await()` 永久搁浅 SSH 回程线程 | AGENTS 的兜底假设是「close 必定 failRemaining」，该交错的窗口确实存在；建议给 await 加超时 + `queue.remove(pending)` 自结算。 |
| `domain/vpn/LruStringMap.kt:63-68` | `removeByValue` 先 filter key 再 `map.remove(k)`，不是 CAS；同名 key 被并发 put 新值时会误删新条目 | `trim()` 已用两参 remove；需确认调用方是否持锁；改成 `map.remove(k, entry)` 成本很低。 |
| `domain/vpn/tunnel/TunnelManager.kt:210` | 附加出口启动成功时无条件 `activePlugin.value = exits[DEFAULT]?.plugin`，可能发布 Failed 出口的死插件 | Failed 条目按设计保留；需查 `getActiveOrFallback()` 的消费者是否只诊断用；建议 `.takeIf { health == Ready }`。 |
| `domain/vpn/ConnectionBudgetHolder.kt:31` | `clearSession()` 无条件置空，旧 teardown 可能清掉新会话预算（fail-open） | `connect/disconnect/autoReconnect` 串行于 `connectMutex`，竞态可能不可达；若确认可达，改按会话身份 CAS 清除。 |

### C. 误报（已对照代码确认，不要改）

| 位置 | OCR 说法 | 实际 |
|---|---|---|
| `domain/vpn/AdBlocker.kt:55` | IPv4 正则缺 `$`，`1.2.3.4.tracker.example.com` 会绕过拦截 | **误报**：Kotlin 的 `Regex.matches()` 要求整串匹配，不需要 `$`。 |
| `domain/vpn/SessionTeardown.kt:40` | `CancellationException` 跳过剩余步骤，违反「清理链不得中途放弃」契约 | **误报**：契约明确「普通异常继续、取消原样上抛」，`SessionTeardownTest` 已锁定该语义。 |

## 关于其余 200 条的口径修正

初版把剩余 200 条写成「可维护性噪音，暂不处理」，**该说法不成立**：

- 这 200 条里按 OCR 自己的分类是 **bug 104 / 性能 19 / 安全 6 / 可维护性 56 / 文档 11 / 风格 1 / 其它 3**，并非主要是可维护性问题。
- 当时的实际依据只是：按 `severity` 一刀切（medium/low 视为低置信）+ 控制整理成本，**没有逐条验证**。
- 抽样反证（均为 low，但看起来是真实正确性问题，尚未逐条核实）：
  - `Socks5ProxyServer.kt:1475` — `startTimeoutChecker()` 被 eventLoop 与 sshIoDispatcher 并发调用，`timeoutCheckJob` 非 volatile、check-then-act 无锁。
  - `Socks5ProxyServer.kt:378` — `tunCallbackKey` 直接用源端口，端口为 0 时所有连接共用键，回程回调/TargetEof 键碰撞。
  - `TunWriter.kt:212` — `try` 同时包住写流与 `onWritten()` 回调；回调抛异常会把**已成功写入 TUN** 的包记成失败并二次触发失败回调。
  - `UdpRelay.kt:164` — DNS 异常处已 `stats.addError()`，`processUdpPacket` 返回 false 后可能再次计数（重复计错）。
  - `StageCounters.kt:66` — `reset()` 逐字段清零，与热路径 `incrementAndGet()` 之间非原子。
  - `DataPlaneSnapshot.kt:109` — 计数器回退时 `up - prevUp` 未防护，可能出现负速率。
  - `GfwListMatcher.kt:117` — 只去掉尾部 `^`，未处理 gfwlist 的尾部 `|` 锚，规则永远匹配不上。
  - `ExitRuleParser.kt:125` — `TOO_MANY_RULES` 行号写死 `MAX_RULES + 1`，注释/空行会让 UI 标错行。
  - `RoutingProbe.kt:47` — 粘贴 URL 只截 `/` 和 `?`，未截 `#`/userinfo。
  - `AppUidProbe.kt:170` — `getLoopbackAddress()` 在 Android 上常返回 `::1`，与只绑 IPv4 的探测端口不匹配。

修正后的口径：剩余 200 条应标记为**未验证**，而不是「已判定为噪音」；需第二轮按 `category=bug|security` + 关键字（race/leak/order/loss/null/exception/counter/key）筛选并逐条核实后再决定。

## 建议执行顺序

1. **先修 A1/A2/A3**：数据损坏与通道泄漏，且都能用纯单测锁死；A1 补并发用例，A2 补粘连 IPv6 用例，A3 补异常路径通道释放断言。
2. 再修 A4/A5/A6（低成本、静默失效类）。
3. A7/A8 涉及 UI 语义与解析规则，单独提交并补测试。
4. B 组按「低成本顺手修」处理：`selectionKey @Volatile`、`LruStringMap` 两参 remove、`TunnelManager.takeIf Ready`。
5. C 组不改；如后续仍有类似报告，把误报模式反馈给评审规则。

## 范围外

- 第二批（SSH + 编排 32 文件）后台运行中；第三批（UI + 剩余 data 72 文件）待跑。
- 测试文件（134 个 `.kt`）被 OCR 默认路径过滤排除，`--path`/config 均无法覆盖，需宿主模型人工审。
