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


## 第二轮：全量逐条核实（340 条，无按严重度丢弃）

四组并行逐条读代码核对；`CONFIRMED` 包含真实 bug，也包含已确认但非功能性问题（死代码/文档漂移/性能微优化），**全部列出、不合并、不忽略**。

| 批次 | CONFIRMED | NEEDS_VERIFY | FALSE_POSITIVE | 合计 |
|---|---|---|---|---|
| 第一批 medium/low (200) | 86 | 50 | 64 | 200 |
| 第二批 medium/low (103) | 20 | 70 | 13 | 103 |
| 第二批 high (15) | 9 | 4 | 2 | 15 |
| 第一批 high/critical (22, 见前文 A/B/C) | 15 | 5 | 2 | 22 |
| **合计** | **130** | **129** | **81** | **340** |

### 第二批 high/critical 逐条结论

| ID | OCR 类别 | 位置 | 结论 | 依据 |
|---|---|---|---|---|
| 103 | security | RemoteCommandExecutor.kt:8 | NEEDS_VERIFY | Auto-generated `toString()` of `SshConnectionTarget` does include the plaintext `password`, but no code in `app/src/main` logs or interpolates this object (it is only constructed at ServerProvisioner.kt:258-264), so the credential leak is latent rather than demonstrated. |
| 104 | bug | JschTunnelChannel.kt:44 | FALSE_POSITIVE | `onClose` is wired exactly once at JschSshClient.kt:1695 and every production `disconnect()` goes through `Socks5Connection.close()`'s `state == Closed` early return (Socks5ProxyServer.kt:1492) which then nulls `targetTunnel` (1540), so no reachable double-decrement path exists. |
| 105 | security | RemoteLookup.kt:134 | NEEDS_VERIFY | `parseAnswers` indeed checks only framing/dnsjava A/AAAA records and ignores QR/ID/RCODE, but `askOnce` (JschSshClient.kt:1284-1293) writes one query then reads exactly one frame sequentially on a fresh channel and the ID is documented as "与事务匹配无关", so no actual stale/injected answer reaching stats is shown. |
| 106 | bug | JschSshClient.kt:1466 | CONFIRMED | `createSession` is a blocking, non-cancellable call, so if `disconnect()`/`handleError()` sets `isConnectedFlag=false` and `drainPool()` cancels `pooled.scope` (1541/1565) during it, the resumed code still executes `pool.add(newPooled)` + `created.commit` with no flag re-check, leaving a live Session/read thread in the reported-Disconnected pool. |
| 107 | bug | JschSshClient.kt:1684 | CONFIRMED | On `channel.connect` failure the catch only decrements `activeChannels` and rethrows, never calling `channel.disconnect()`, unlike `runDnsLookup`'s `finally` at 1328-1331 whose comment explicitly states a residual channel in JSch's static `Channel.pool` is a leak that keeps feeding the input pipe. |
| 108 | bug | SshKeyManager.kt:132 | FALSE_POSITIVE | For `algorithm == 3` the key is generated with `KeyPairGenerator.getInstance("Ed25519", "AndroidKeyStore")` at 73-96, so `keyStore.containsAlias(fullAlias)` is always true and the file-writing/`encoded`-null branch is unreachable dead code rather than an active defect. |
| 109 | security | DomainModels.kt:24 | NEEDS_VERIFY | `ServerConfig.password` is a data-class field (so generated `toString`/`equals` include it) and `VpnState.server` embeds it, but a grep of `app/src/main` finds no log or string interpolation of `ServerConfig`/`VpnState`, so no concrete leak path is present. |
| 110 | bug | SshKeyManager.kt:347 | CONFIRMED | `getOrCreateImportWrapperKey()` does an unsynchronized `containsAlias` → `generateKey` check-then-act, and Android Keystore replaces an existing alias (the exact hazard already guarded with `@Synchronized` in CredentialCrypto.kt:28-29), so a concurrent UI `importPrivateKey` and SSH-thread `loadImportedPem` can overwrite the wrapper key and make previously imported keys undecryptable. |
| 111 | security | ServerProvisioning.kt:87 | NEEDS_VERIFY | `LoginCredential.password` does appear in generated `toString()`, but `ServerProvisioner` only reads its fields into `SshConnectionTarget` (line 258-264) and no main-source log prints the object, so the claimed leak is not demonstrated. |
| 112 | bug | ProxyExitRepository.kt:89 | CONFIRMED | `rename` loads the whole entity with `getAllBlocking().firstOrNull` then `dao.update(current.copy(...))` (full-row `@Update`, Daos.kt:137-138), so a concurrent targeted `setEnabled`/`setPriority` UPDATE (Daos.kt:156-168, invoked from MultiExitViewModel.kt:242) between read and write is silently overwritten. |
| 113 | bug | ServerRepository.kt:133 | CONFIRMED | The loop has no per-row try/catch despite the comment at 131 promising per-row resilience, so one `credentialCrypto.encrypt` failure aborts migration of all later legacy plaintext rows and the startup caller (SshInjectorApplication.kt:39) only catches the escaped exception (so no crash, but plaintext rows persist and the returned count is just the candidate count). |
| 114 | bug | ServerRepository.kt:85 | CONFIRMED | `mergeForEdit` (98-117) copies `hostKeyFingerprint` from the stale entity read at 81 and `insertOrUpdateAndActivate` performs a whole-row `@Update` (Daos.kt:56-67) with no re-read or conditional fingerprint write, so a TOFU `updateHostKeyFingerprint` (Daos.kt:83-88) landing in that window is reverted and pinning is silently weakened. |
| 115 | bug | SshVpnService.kt:706 | CONFIRMED | `rebuildVpnInterfaceInternal` runs directly inside `collectLatest` (744) and `updateDnsMode()` (suspends on `dnsMode.first()` at 1030) lies between `establishVpnInterface()` — which already closed the old fd at 672 — and `rebuildTunInterface(fd)` (705), so cancellation is swallowed by `catch (e: Exception)` and the controller keeps reading the closed descriptor. |
| 116 | bug | VpnController.kt:577 | CONFIRMED | The per-session reset at 569-580 clears other counters but never resets `consecutiveReadFailures` (only written at 1176/1193) or `watchdogTightened` (1985/1998), while `applyResourceProfile()` re-arms `setForcedMax(0)` (1807), so a stale >=20 failure count can instantly fail the new session at 1202 and a stale `true` disables the 92% memory guard. |
| 117 | bug | VpnController.kt:774 | CONFIRMED | `++tunGeneration` is evaluated inside the `launch` lambda, so a synchronous `rebuildTunInterface` (1138) can capture an earlier generation and cancel that job before it starts while its own loop runs, and `packetLoopJob?.cancel()` (1155) is cooperative while both loops share the single `readBuffer` (146), allowing concurrent reads to corrupt packet framing. |

### 第一批 medium/low — CONFIRMED（含非功能性问题，全部保留）

| ID | OCR 类别 | 位置 | 结论 | 依据 |
|---|---|---|---|---|
| 0 | performance | AdBlocker.kt:46 | CONFIRMED | `host.trim().lowercase().trimEnd('.')` duplicates `GfwListMatcher.normalize()` (line 36), and only IPv4/`.arpa` are skipped (line 49), so IPv6 literals fall through to the matcher despite KDoc line 42. |
| 1 | maintainability | AppCategoryRules.kt:34 | CONFIRMED | `parts` comes from `split(' ','\t').filter{isNotBlank()}` (line 30), so `parts[1].trim()` and `pkg.isEmpty()` can never trigger. |
| 3 | maintainability | AppIdentity.kt:48 | CONFIRMED | `runCatching { packageManager.getNameForUid(uid) }.getOrNull()` catches `Throwable`, converting fatal errors to "no owning app" (no coroutine caller here, so the CancellationException half is hypothetical). |
| 5 | maintainability | AppCategoryClassifier.kt:63 | CONFIRMED | `catch (_: Exception) {}` swallows SecurityException/dead-system failures from `getApplicationInfo` with no log, unlike `loadRules`'s `Log.w` at line 82. |
| 6 | performance | AppCategoryClassifier.kt:31 | CONFIRMED | `rules by lazy { loadRules() }` is first evaluated inside `classify` (line 66), and `ResourceProfileScreen.kt:304` calls `autoCategoryOf` during composition (main thread); a failed `loadRules` permanently caches `emptyMap()` (line 83). |
| 8 | maintainability | AppUidResolver.kt:61 | CONFIRMED | `lookup` is referenced only in `AppUidResolverTest.kt:45/53/64`; production uses `request`, leaving the "兼容入口" as a dead async-only second entry. |
| 10 | maintainability | AutoTuner.kt:110 | CONFIRMED | `if (!eligible) { /* 注释 */ } else { ... }` is an empty branch used solely as a comment holder. |
| 11 | documentation | AutoTuner.kt:155 | CONFIRMED | KDoc says "一半以上, 或连接数 10%+", but `isBigUser` (line 165) only checks `summary.peakConns * 2 >= share`; the `conns >= 50` BROWSER gate (line 150) is also absent from its KDoc. |
| 12 | bug | CidrRoute.kt:21 | CONFIRMED | `val networkBytes: ByteArray = network.address` is a public mutable array read by both `matches` (line 48) and `matchesRaw` (line 88), with no copy/accessor guarding against caller mutation. |
| 14 | maintainability | CategoryQuotaMath.kt:79 | CONFIRMED | `maxByOrNull { alloc[it] ?: 0 }` picks the largest current allocation, contradicting line 69's "离理论值最远" comment. |
| 17 | bug | ConnectivityAppUidResolver.kt:56 | CONFIRMED | `DisableWindow(DISABLE_WINDOW_MS) { System.currentTimeMillis() }` uses non-monotonic wall time for the 30s pause, so clock/NTP jumps can expire or extend it. |
| 18 | bug | ConnectivityProber.kt:308 | CONFIRMED | `readLine` returns a truncated line at `MAX_STATUS_LINE` without draining to `\n`, leaving the tail to be parsed as a header at line 222 or desyncing `httpExchange` (line 146). |
| 19 | maintainability | ConnectivityProber.kt:186 | CONFIRMED | `socksHandshake(...) != null → return null` and `readIpBody() → null` both return silently; only the `catch` at line 191 logs the failure. |
| 21 | documentation | DomainStatsCsv.kt:28 | CONFIRMED | KDoc says APP_SEPARATOR separates both columns, but uids use `","` while labels are joined with `"$APP_SEPARATOR "` (", "). |
| 23 | performance | DomainStatsCsv.kt:91 | CONFIRMED | `listOf(...).filter{ }` plus two `joinToString` calls allocate intermediate list/strings per row as claimed. |
| 24 | maintainability | DomainSuffixSet.kt:22 | CONFIRMED | `normalize` strips trailing dots, so `substring(dot+1)` can never be empty and the loop's `cur.isNotEmpty()` guard is unreachable after the initial check. |
| 25 | maintainability | DnsInterceptor.kt:1051 | CONFIRMED | `onDnsResponse` caches real answers under `CACHE_TAG_DIRECT`, but REMOTE/WHITELIST reads use `CACHE_TAG_TUNNEL` (line 248), so REMOTE non-A/AAAA answers (line 1211) never hit the cache. |
| 29 | maintainability | IpPacketParser.kt:269 | CONFIRMED | `buffer.get(pos)` result is discarded; line 281 re-reads the same byte as `currentNextHeader`, so line 269 is dead. |
| 31 | maintainability | NetworkSwitchDecider.kt:41 | CONFIRMED | `snapshot(): Pair<Long, Boolean>` exposes unnamed `first`/`second` dedupe keys exactly as claimed. |
| 35 | maintainability | PacketProcessor.kt:48 | CONFIRMED | `dnsInterceptor` is assigned only in `setDnsInterceptor` and never read in the class (grep finds only those two occurrences). |
| 36 | style | PacketProcessor.kt:167 | CONFIRMED | Protocol numbers `0x06`/`0x11`/`0x3A` are bare hex literals in both dispatch `when` blocks. |
| 37 | documentation | PacketWriter.kt:31 | CONFIRMED | KDoc calls `ipv4Flags` the "identification/flags 字段", but line 54 writes the auto-counter as identification and line 55 writes the param only to flags/fragment offset; current callers pass 0/0x4000 so no present misuse. |
| 38 | bug | ResourceLimits.kt:105 | CONFIRMED | `summary()` reads volatile `state` three times, so a concurrent `apply()` can mix tier/limits/targetPss from different snapshots (same in `snapshotText()` line 102). |
| 41 | documentation | SshIoDispatcher.kt:22 | CONFIRMED | Docs say max 128 while `MAX_THREADS = 176` (line 84, AGENTS 128→176 bump); a reader could "fix" 176 back to 128 and starve Bulk. |
| 42 | bug | SshIoDispatcher.kt:70 | CONFIRMED | `callerRunsCount.incrementAndGet()` runs before `if (!pool.isShutdown)`, so tasks discarded after shutdown are counted as "饱和回执" while the comment at line 69 claims no tasks are dropped. |
| 43 | maintainability | Socks5ProxyServer.kt:316 | CONFIRMED | Local `val serverChannel = key.channel()` shadows the outer field declared at line 100. |
| 46 | bug | Socks5ProxyServer.kt:838 | CONFIRMED | `String(bytes)` decodes SOCKS5 domain bytes with the platform default charset rather than an explicit US_ASCII/UTF-8. |
| 47 | performance | StatsRuleText.kt:52 | CONFIRMED | `lines(text)` re-splits/trims/filters the whole text on every `addLine`/`removeLine`/`contains`, which `StatsListOps.kt:51-57` calls in a loop. |
| 48 | bug | StatsSuggestionStore.kt:77 | CONFIRMED | `toggle` returns false both for an empty normalized domain and for "cancelled", while `DomainStatsViewModel` pre-normalizes; the boolean conflates three outcomes. |
| 49 | maintainability | StatsSuggestionStore.kt:79 | CONFIRMED | The `(domain, target)` predicate is hand-written four times instead of using `Suggestion.key`/`SuggestionKey` declared at lines 28-48. |
| 50 | maintainability | StatsSuggestionStore.kt:89 | CONFIRMED | `put`/`pendingDirection` have no `src/main` call sites (grep shows only StatsSuggestionStoreTest), so they are dead public API (maintainability only). |
| 51 | maintainability | StatsSuggestionStore.kt:43 | CONFIRMED | `createdAt` is assigned at 85/100 but never read in `src/main`; only unit-test constructor calls reference it, so it exists solely for `equals`. |
| 52 | maintainability | TunSink.kt:46 | CONFIRMED | `tunSinkOf` is defined in production but all 8 call sites are under `src/test`; its `write` always returns `true`, so queue-full tests need a custom fake. |
| 53 | bug | TunWriter.kt:137 | CONFIRMED | enqueue deadline uses `System.currentTimeMillis()`, so wall-clock jumps stretch/skip the 10s bound; a monotonic `nanoTime()` is required. |
| 55 | maintainability | TunnelChannel.kt:63 | CONFIRMED | `ConnectionResult(success, error)` admits contradictory states; no invariant is enforced, callers (JschSshClient.kt:769/837/845/848) merely construct consistent values by convention. |
| 56 | maintainability | TunnelChannel.kt:12 | CONFIRMED | `connect(timeoutMs): Boolean` collapses all failures and has no documented blocking/idempotency contract; note the SOCKS path actually uses `createDirectChannel` (Socks5ProxyServer.kt:924), so the reply-code part of the claim is overstated. |
| 57 | maintainability | ExitHealth.kt:9 | CONFIRMED | enum declares states only; transition guards live ad hoc in ExitHealthEvaluator.shouldProbe/decide and TunnelManager.startExit:153-165. |
| 58 | maintainability | UsageRecommendation.kt:65 | CONFIRMED | `if (!eligible(summary))` has an empty body used only to hold a comment, forcing the entire body into `else`. |
| 59 | maintainability | UsageRecommendation.kt:22 | CONFIRMED | `kind` is referenced only in UsageRecommendationTest; UI (ResourceProfileScreen.kt:669) derives INITIAL/RAISE from `currentMaxConns`, giving two sources of truth. |
| 60 | bug | UdpRelay.kt:164 | CONFIRMED | exception path calls `stats.addError()` then returns false; PacketProcessor.kt:143/181-183 turns that into `dropUnhandled()` → a second `stats.addError()` for the same packet. |
| 61 | maintainability | UdpRelay.kt:147 | CONFIRMED | `buffer.slice()` already yields position 0 and limit=remaining, so `dnsBuffer.limit(dnsPayloadLen)` is a no-op and `dnsPayloadLen` is unused afterwards. |
| 62 | performance | UdpRelay.kt:85 | CONFIRMED | `ConcurrentHashMap.merge(dstPort, 1L){a,b->a+b}` autoboxes the literal, lambda result and map value on every dropped packet in the QUIC flood hot path. |
| 65 | bug | ExitRuleParser.kt:125 | CONFIRMED | overflow issue is reported at hardcoded `MAX_RULES+1=513` instead of the actual `lineNo`, so with comments/blanks the UI marks the wrong line. |
| 66 | performance | ExitRule.kt:90 | CONFIRMED | `".$suffix"` allocates on every `domainSuffixMatch` call, which RoutingTable.select/domainExitFor invoke per rule per SYN/DNS query. |
| 67 | maintainability | ExitRule.kt:88 | CONFIRMED | `domain` is normalized inside the matcher but `suffix` is used verbatim; correctness depends implicitly on the sole construction site ExitRuleParser.kt:304-308 having normalized it (no current runtime failure). |
| 68 | maintainability | LogDomainParser.kt:55 | CONFIRMED | line 56 already returns for `':'`, and line 57 duplicates `parseIpLiteral`'s looksV4 predicate, so line 58 is unreachable dead code tied to another class's private heuristic. |
| 69 | bug | ExitRuleText.kt:66 | CONFIRMED | for `"a\n\n"` lineSequence+join yields `"a\n"`, which already ends with `\n`, so one trailing newline is lost despite the "逐字节保留" contract. |
| 70 | maintainability | ExitRuleText.kt:56 | CONFIRMED | `removed++` inside the `filter` predicate is a side effect that only works because `joinToString` consumes the whole sequence; a short-circuit/parallel terminal op would silently break the count. |
| 71 | maintainability | RouteTarget.kt:23 | CONFIRMED | KDoc documents null semantics but not `port`∈1..65535 or non-empty `domain`/`pkg`; `portMatches` uses exact equality, so a `0` silently misses every port-qualified rule. |
| 72 | documentation | RoutingSnapshotSource.kt:14 | CONFIRMED | KDoc promises only immutability, not the non-blocking and concurrent-visibility contract required by the packet-loop reader in TcpStateMachine. |
| 73 | bug | RoutingProbe.kt:47 | CONFIRMED | URL stripping stops at `/` and `?` but not `#`, so `https://example.com#anchor` becomes `example.com#anchor` and fails `isValidDomain` with "域名非法". |
| 74 | bug | RoutingProbe.kt:20 | CONFIRMED | placeholder `0.0.0.0` can be matched by accepted low-prefix CIDRs such as `0.1.2.3/1` (parser rejects only prefix 0 and literal 0.0.0.0), producing a false hit for domain/app queries. |
| 76 | performance | RoutingTableStore.kt:88 | CONFIRMED | `refreshMutex` is held across DataStore `.first()` calls and Room `getEnabled()` I/O, while teardown `reset()` (line 104) waits on the same mutex. |
| 77 | documentation | RoutingTableStore.kt:80 | CONFIRMED | KDoc says "两次写 (`current` / StateFlow) 必须成对完成" but this class exposes no StateFlow — only `@Volatile current` at line 84. |
| 78 | maintainability | RoutingTableStore.kt:25 | CONFIRMED | `knownExitNames` is a computed getter building a fresh `HashSet` per access and duplicates `build()`'s `mapTo(HashSet())` at line 50. |
| 80 | performance | RoutingSuggestions.kt:59 | CONFIRMED | all candidates (up to MAX_DOMAINS=20000) are mapped into `RoutingSuggestion` objects and fully sorted before `take(limit=5)`. |
| 81 | maintainability | TunnelConfig.kt:21 | CONFIRMED | default `"ECDSA_P256"` hand-copies the enum name (DomainModels.kt:28); renaming the enum silently produces an invalid config until `valueOf` downstream fails. |
| 83 | maintainability | RoutingTable.kt:70 | CONFIRMED | `withKnownExits` has only RoutingTableTest.kt:156 as caller; RoutingTableStore.refresh (line 93-95) always rebuilds via `fromText`, leaving a second untested rebuild path. |
| 84 | performance | RoutingTable.kt:62 | CONFIRMED | `d` is already lowercased/trimmed, then `domainSuffixMatch` lowercases it again (ExitRule.kt:88) for every rule in `domainExitFor`/`select`. |
| 85 | performance | RoutingTable.kt:27 | CONFIRMED | `hasAppRule` is a getter that rescans all rules on each access; TcpStateMachine.kt:1121 reads it once per new TCP connection. |
| 86 | maintainability | SimpleRoutingPolicy.kt:92 | CONFIRMED | `TOO_MANY_RULES` is in FATAL_ISSUES, so `parse` always returns `INVALID_RULE` first; `SimplePolicyUnsupported.TOO_MANY_RULES` can never be produced. |
| 87 | maintainability | SimpleRoutingPolicy.kt:40 | CONFIRMED | `upsertApp`/`upsertDomain` replace only `indexOfFirst` while `removeApp`/`removeDomain` use `filterNot` on all matches, so a policy constructed with duplicates retains them after upsert. |
| 88 | maintainability | RoutingRuleText.kt:40 | CONFIRMED | `joinToString("\n")` on an empty list already returns `""`, so `removed.isEmpty() -> ""` is a no-op branch. |
| 89 | bug | RoutingRuleText.kt:63 | CONFIRMED | neither upsert checks `ExitRuleParser.MAX_RULES`; inserting the 513th rule makes parse return an empty rule list (ExitRuleParser.kt:91-93,125-127), silently disabling all routing. |
| 90 | maintainability | TunnelPlugin.kt:8 | CONFIRMED | `SessionTraffic.connections` is `Long` while `activeConnections` is `Int` for the same connection-count concept, with no documented rationale, inviting narrowing casts. |
| 91 | maintainability | TunnelManager.kt:238 | CONFIRMED | the `CancellationException` and `Exception` catch blocks have byte-identical bodies, and cancellation is already an `Exception`. |
| 92 | maintainability | TunnelManager.kt:34 | CONFIRMED | `ActiveExit` is a `data class` whose mutable `@Volatile` fields participate in `equals`/`hashCode`/`copy`, although the map uses identity checks (`!==` at line 200, `remove(id, entry)` at 195/204). |
| 95 | bug | AppCategoryRules.kt:56 | CONFIRMED | the `FLAG_SYSTEM` check returns SYSTEM before the built-in table is consulted, while `app_categories.txt:8,15,20,45` declares `BROWSER com.chrome.beta`, `com.android.browser`, `com.sec.android.app.sbrowser` and `DOWNLOAD com.android.providers.downloads` — those entries are unreachable on preinstalled ROMs. |
| 98 | performance | AppIdentity.kt:30 | CONFIRMED | a cache miss performs synchronous `PackageManager.getNameForUid` binder IPC on the per-connection packet-loop path, and null results are deliberately never cached, so unresolved uids pay it on every connection. |
| 99 | bug | AppUidProbe.kt:171 | CONFIRMED | `Socket(host, port)` uses the OS-default (effectively unbounded) connect timeout, and DomainStatsViewModel.kt:489 runs `probe()` under `Dispatchers.Default`, so a stalled loopback connect pins a shared CPU thread. |
| 120 | bug | DataPlaneSnapshot.kt:61 | CONFIRMED | `$ipv6Diagnostics · $tunnelDiagnostics` is unconditional, so empty `tunnelStats` (VpnController.kt:1701 when no active plugin) leaves a trailing ` · ` in the sole diagnostic log. |
| 125 | security | DomainStatsCsv.kt:99 | CONFIRMED | `escape` only RFC4180-quotes commas/quotes/newlines, so attacker-influenced `domain`/`app` values starting with `=`/`+`/`-`/`@` are exported as live spreadsheet formulas. |
| 126 | security | DnsInterceptor.kt:1047 | CONFIRMED | `onDnsResponse` trusts the caller-supplied `queryId` and never checks `response.header.id`, so any UDP packet arriving on the unconnected socket can be cached and mapped as the pending answer. |
| 148 | bug | ResourceArbiter.kt:90 | CONFIRMED | `diagnostics()` prints `limits.limits.maxConnections` instead of the enforced `min(forcedMaxConnections, maxConnections)`, misleading the "分类配额已满" rejection log at TcpStateMachine.kt:2633. |
| 153 | bug | ResourceLimits.kt:97 | CONFIRMED | `apply()` (:93) and `applyQuotas()` (:98) both do unsynchronized volatile `state` read-modify-write; UI `ResourceProfileViewModel:172` and `VpnController.autoOptimize:1895` can interleave and lose tier/limits. |
| 154 | bug | SessionTeardown.kt:29 | CONFIRMED | `disconnect` (:930) and `forceReset` (:1100) both call `runSessionTeardown` with no guard, and `SshVpnService.forceDisconnect:1037-1045` explicitly tears down WITHOUT the mutex when it is busy — chains can interleave. |
| 159 | security | Socks5ProxyServer.kt:1453 | CONFIRMED | Handshake/AuthMethods timeout uses `elapsed = now - lastActivity` (:1450) refreshed on every read (:585) with no absolute `openedAt` cap — a local app dripping 1B/<3s holds a `MAX_CONNECTIONS` slot indefinitely. |
| 162 | bug | StatsListOps.kt:53 | CONFIRMED | A second identical `REMOVE` finds no `//d^` and appends `@@//d^` (:57), contradicting `StatsListApplier:34` "同一批应用两次结果相同" and the class KDoc idempotency claim. |
| 163 | bug | StageHealthEvaluator.kt:71 | CONFIRMED | `null` verdict is a no-op leaving `consecutiveFailures`; two isolated failures separated by idle windows reach the threshold, contradicting KDoc "连续 failThreshold 个失败窗口才降级". |
| 164 | bug | StageHealthEvaluator.kt:98 | CONFIRMED | FAIL needs `delivered == errors`, but `DnsInterceptor:1368` increments errors before enqueue while `onDnsDelivered` fires only on successful TUN write (`VpnController:1508`) — a failed error response yields errors>delivered and returns `null`, silently disabling DNS attribution. |
| 172 | bug | TuningAdvisor.kt:69 | CONFIRMED | `peak = maxOf` over per-uid `AppUsageStore.peakConns` is compared against the global `maxConnections`; 4 apps×30 under cap 96 gives peak 30 ≤ 38.4 → false "建议调小" and possible BULK→DAY downgrade. |
| 184 | bug | ExitRuleText.kt:85 | CONFIRMED | `prependAppRule` skips only an identical whole line; appending `app:com.foo -> jp` when `hk` exists creates a duplicate, and the parser keeps the first (`:116-117`) so the user's exit is silently ignored. |
| 186 | bug | RoutingProbe.kt:85 | CONFIRMED | `parseBracketed` accepts any `parseIpLiteral` result, while `ExitRuleParser:200` requires `Inet6Address` — the test box reports a hit for `[1.2.3.4]` that the real parser rejects. |
| 188 | bug | RoutingTableStore.kt:89 | CONFIRMED | `refresh()` has no error handling and the exit-reconcile collector (`VpnController:217-237`) has no try/catch, so a DataStore/Room exception kills it and stale exits are never reclaimed. |
| 192 | bug | SimpleRoutingPolicy.kt:164 | CONFIRMED | `toText` puts all app lines before domain lines while `RoutingTable:39` is first-match-wins and `TcpStateMachine:1140-1146` sets both `pkg` and `domain` — a round trip flips example.com routing from jp to us. |
| 198 | performance | TunnelManager.kt:93 | CONFIRMED | `publishExits()` is unsynchronized and assigns a freshly computed snapshot; `noteDegraded` (:297) and `startExit/stopExit` (:188/:264) can interleave so an older snapshot lands last, leaving stale chip state. |

### 第一批 medium/low — NEEDS_VERIFY

| ID | OCR 类别 | 位置 | 结论 | 依据 |
|---|---|---|---|---|
| 2 | maintainability | AppCategoryRules.kt:28 | NEEDS_VERIFY | Parser uses `substringBefore('#').trim()` + `split(' ','\t')`, so BOM/full-width space/swapped columns are silently dropped; current `assets/app_categories.txt` has no BOM, so impact requires a future hand edit of that form. |
| 4 | bug | AppUidProbe.kt:170 | NEEDS_VERIFY | `InetAddress.getLoopbackAddress()` family and `ServerSocket` bind success are device/runtime-dependent; need device evidence that `::1` binding fails on target ROMs to show a false `ERROR` verdict. |
| 15 | maintainability | ConnectionBudget.kt:65 | NEEDS_VERIFY | `release()` clamps at 0 with no over-release counter; need evidence of a caller releasing twice (or after a failed `tryAcquire`) to show a live permit is actually stolen. |
| 27 | bug | GfwListMatcher.kt:117 | NEEDS_VERIFY | `extractHost` trims only `'^'`, so a rule like `example.com/` would be stored literally; need to check whether `assets/adblock.txt` gains `/`-terminated rules (current file has none). |
| 30 | bug | IpPacketParser.kt:437 | NEEDS_VERIFY | The test-only constructor copies addresses into a private buffer but sets `frame = frameId`; need a test that builds via it, calls `newFrame()`, then asserts `staleAddressReads` to show metric pollution (current `IpPacketParserTest` does not). |
| 34 | documentation | NetworkReconnectPolicy.kt:74 | NEEDS_VERIFY | `reset()` default `-1L` is the value `shouldTrigger` rejects (line 34), so it cannot suppress an echo; need to check whether `currentPhysicalNetworkId()` (SshVpnService:1261) returns -1 at registration while a later VALIDATED event reaches `onEvent` with `canReconnect=true`. |
| 40 | bug | StageCounters.kt:66 | NEEDS_VERIFY | `reset()` is six non-atomic `set(0)` calls and `VpnController:570-571` resets the evaluator separately; need to check whether hot-path increments or a health snapshot can overlap that window. |
| 45 | bug | Socks5ProxyServer.kt:378 | NEEDS_VERIFY | `clientPort` falls back to 0 when `remoteSocketAddress` is null and is used as the shared callback key; need device evidence of null remote addresses or reused ports across local addresses to show cross-connection callback theft. |
| 54 | bug | TunWriter.kt:212 | NEEDS_VERIFY | `onWritten` sits inside the `try`; a throw would mark a successfully written packet failed and invoke `onWriteFailed`, but current wiring (VpnController.kt:1572-1576) is only atomic increments — check whether any injected callback can throw. |
| 75 | maintainability | RoutingRuleEditor.kt:63 | NEEDS_VERIFY | `enabled` is read before `write()`→`refresh()` re-reads multiExitEnabled (RoutingTableStore.kt:89); a toggle in that window yields a wrong "APPLIED/APPLIED_DISABLED" verdict — verify with a concurrent toggle test. |
| 79 | bug | RoutingSuggestions.kt:58 | NEEDS_VERIFY | `distinctBy` case-sensitivity and arbitrary survivor matter only if snapshot rows can contain case variants of one domain; keys come from a map (`statsKey` = dnsjava lookup or `ip:port`) — check whether those keys can differ only by case. |
| 93 | other | TunnelManager.kt:221 | NEEDS_VERIFY | `entry.failTotal++` is unsynchronized while `noteHandshakeFailure`/`noteConnection` are `@Synchronized` (271-286); verify that a concurrent failure on the same just-failed exit can actually race before calling it a lost update. |
| 96 | bug | AppCategoryRules.kt:32 | NEEDS_VERIFY | `fromName("OTHER")` returns OTHER and line 33 drops the line, so an explicit `OTHER pkg` rule cannot be expressed; check whether any asset/imported rule file actually contains such a line — current `app_categories.txt` has none. |
| 100 | bug | AppCategoryClassifier.kt:57 | NEEDS_VERIFY | only `packages.first()` is queried for FLAG_SYSTEM/category while `AppCategoryRules.classify` scans all packages; harm needs a shared UID with mixed flags/categories, not provable from code. |
| 101 | other | AppCategoryClassifier.kt:34 | NEEDS_VERIFY | `cache[uid]?.let` / `cache[uid] = category` is non-atomic; duplicate compute is benign and `invalidate()` has no callers, so the stale-backfill race needs a future caller. |
| 102 | performance | AppUsageStore.kt:147 | NEEDS_VERIFY | `uids.forEach { dao.add(...) }` runs N Room writes while holding `writeLock`; actual UI blocking depends on how many uids are pending in a flush. |
| 103 | bug | AppUsageStore.kt:160 | NEEDS_VERIFY | `pkg = null` is hardcoded, so `aggregate()`'s `firstNotNullOfOrNull` is always null, but the only downstream consumer (`UsageRecommendation.pkg`) is unused by the UI, which resolves labels via `uidLabels`. |
| 107 | bug | BackpressureGate.kt:40 | NEEDS_VERIFY | No `close()` exists; a stuck `full=true` requires the early-return at Socks5ProxyServer.kt:1309-1311 (`targetTunnel`/`outputStream` null) to leave the gate unconsumed, which needs runtime confirmation. |
| 108 | bug | AutoTuner.kt:228 | NEEDS_VERIFY | Step-4 can push `pct[adjust]` below its floor only for unvalidated `current`; `quotasFromUsage` line 84 rejects invalid results and tests lock the valid domain. |
| 110 | bug | AutoTuner.kt:118 | NEEDS_VERIFY | Only create/revoke branches exist (no upward adjustment by design); whether a growing app is actually pinned depends on long-term usage data. |
| 111 | bug | AutoTuner.kt:126 | NEEDS_VERIFY | The comment claims consecutive windows but the code checks only this window's `peakConns`; whether revocation churn occurs depends on usage patterns. |
| 112 | bug | CidrRoute.kt:32 | NEEDS_VERIFY | `getByName` would do DNS for a hostname; production callers pre-validate literals (ExitRuleParser.kt:255), so harm depends on an unvalidated external caller. |
| 113 | bug | CidrRoute.kt:13 | NEEDS_VERIFY | No `init` range check, but all production constructors validate prefix (CidrRoute.kt:35, ExitRuleParser.kt:265-269, VpnController.kt:1015); only a future caller could trigger AIOOBE/wrong bypass. |
| 114 | bug | CategoryQuotaMath.kt:70 | NEEDS_VERIFY | The silent `break` yielding sum≠100 needs Σfloors>100 from unvalidated input; `CategoryQuotaMathTest` exhaustively locks sum==100 and callers validate quotas. |
| 121 | bug | ConnectivityAppUidResolver.kt:136 | NEEDS_VERIFY | `handle.complete(result)` sits after `finally`; it is skipped only if a non-Exception `Throwable` escapes the try (e.g. LinkageError from reflection), which requires runtime confirmation. |
| 127 | bug | DnsInterceptor.kt:1125 | NEEDS_VERIFY | Fast-path `domainToIp.get`+`reuseFakeIp` runs outside `fakeIpAllocLock` while `resetAllFakeIpsLocked` (line 603) swaps tables and counters; a cross-domain duplicate needs that rare exhaustion race. |
| 128 | performance | DnsInterceptor.kt:197 | NEEDS_VERIFY | `ThreadPoolExecutor(2,2,...,LinkedBlockingQueue())` is real, but whether queued queries actually time out depends on burst rate and packet loss. |
| 129 | bug | DnsInterceptor.kt:980 | NEEDS_VERIFY | `protectSocket?.invoke(socket)`'s Boolean is ignored here (warned on in `sendDnsOverProtectedSocket` at :901-909); harm requires `protect()` to return false with a valid upstream. |
| 130 | performance | DomainStatsStore.kt:265 | NEEDS_VERIFY | The 30s gate suppresses trimming regardless of map size; unbounded growth depends on a sustained burst of unique domains. |
| 131 | performance | DomainStatsStore.kt:302 | NEEDS_VERIFY | `sortedBy { synchronized(it) { ... } }` re-invokes the selector per comparison, but the actual pause depends on live map size (capped near 20000). |
| 132 | bug | DomainStatsStore.kt:295 | NEEDS_VERIFY | `lastSeenAt` is read under the entry lock but `map.remove` happens after release, so a concurrent `recordClose` can accumulate into an entry that is then discarded. |
| 134 | bug | GfwListMatcher.kt:126 | NEEDS_VERIFY | `if (r.contains(':')) return null` drops host:port rules too; impact depends on whether the downloaded rule list actually contains such rules. |
| 135 | bug | LruStringMap.kt:76 | NEEDS_VERIFY | `remove(key, entry)` succeeds after `get()` refreshes `lastAccessNanos` on the same Entry, and the cleanup thread (DnsInterceptor.kt:330) can interleave; depends on that race. |
| 138 | bug | Icmpv6Responder.kt:77 | NEEDS_VERIFY | A DAD NS from `::` does produce an NA destined to `::`, but whether that harms neighbor discovery depends on kernel ND behavior (dropping the NA actually lets DAD succeed). |
| 139 | bug | Icmpv6Responder.kt:125 | NEEDS_VERIFY | `0xC0` is R=1,S=1,O=0 while the comment claims R=0,S=1,O=1; any stale-cache impact of O=0 depends on client state and is locked by the test's raw byte assertion. |
| 140 | bug | Icmpv6Responder.kt:92 | NEEDS_VERIFY | RA uses ULA `fd00::1` and is unthrottled, but routes are configured explicitly by `addAddress`/`addRoute`, so whether Android ignores the RA is runtime-dependent. |
| 141 | bug | NetworkReconnectPolicy.kt:61 | NEEDS_VERIFY | Once a dedupe key is consumed it is never released on reconnect failure (`networkReconnect.reset` only at registration), but other recovery paths (pool-fail autoReconnect) may still rescue Failed. |
| 144 | bug | PoolFailReconnectDecision.kt:41 | NEEDS_VERIFY | The `lastReconnectAtMs == 0` sentinel is not special-cased; misclassification requires the device clock to be <10s after epoch. |
| 147 | bug | ResourceArbiter.kt:36 | NEEDS_VERIFY | `limits.limits`/`limits.quotas` are re-read from a `@Volatile state` inside one critical section; a mixed snapshot requires a concurrent `apply()`/`applyQuotas()`. |
| 150 | documentation | RemoteDomainResolver.kt:19 | NEEDS_VERIFY | `Ok(emptyList())` is not forbidden and `DomainIpResolver.tryRemote:89-92` explicitly handles it, so ambiguity is real but documentation-only — no runtime defect provable. |
| 151 | documentation | RemoteDomainResolver.kt:58 | NEEDS_VERIFY | `JschSshClient:1240` runs probes in `pooled.scope.async`, so `CancellationException` can escape and is caught at `DomainIpResolver:80`; doc mismatch only, no runtime bug. |
| 152 | security | RemoteDomainResolver.kt:61 | NEEDS_VERIFY | `JschSshClient:1204` guards input with `RemoteLookup.isValidHost`; missing interface precondition is a doc concern, no reachable flaw today. |
| 155 | bug | SessionTeardown.kt:51 | NEEDS_VERIFY | Code catches only `Exception` and calls `onStepError` unguarded, but KDoc scopes the contract to `Exception` and no step/reporter actually throwing an `Error` is shown. |
| 158 | bug | Socks5ProxyServer.kt:194 | NEEDS_VERIFY | Only `IOException` is caught and `stop():232` does overwrite `Error` with `Stopped`, but `open()/Selector.open()/bind()` here throw `IOException` in practice and `serverState` has no external consumer. |
| 160 | bug | Socks5ProxyServer.kt:578 | NEEDS_VERIFY | `read == -1` calls `close()` (drops `pendingWrites`) instead of `closeWhenReturnFlushed()`, but the production SOCKS client only fully closes (`TcpStateMachine sock.close`, no `shutdownOutput`), so a half-close data-loss scenario is not demonstrated. |
| 177 | documentation | VpnNetwork.kt:13 | NEEDS_VERIFY | `SshVpnService:761` adds `TUN_GATEWAY` via `addAddress` while `:762`/`:806` use `TUN_IP` for DNS/route, so KDoc is inverted — documentation-only, no runtime defect. |
| 181 | documentation | ExitReconcile.kt:4 | NEEDS_VERIFY | Caller `VpnController:219-222` explicitly passes all exits including disabled, so KDoc "启用出口" is wrong — documentation-only maintenance hazard. |
| 187 | bug | RoutingRuleEditor.kt:57 | NEEDS_VERIFY | `undo` writes `previousText` unconditionally as designed (AGENTS "撤销 = 原样回写应用前快照"); whether a stale Snackbar token can overwrite a later rules-page save depends on UI token lifecycle not shown. |
| 189 | bug | RoutingTableStore.kt:89 | NEEDS_VERIFY | Three separate DataStore `.first()` reads can straddle a write, but impact requires a write landing exactly between reads — interleaving not provable from code alone. |
| 194 | bug | RoutingRuleText.kt:33 | NEEDS_VERIFY | `lineSequence()/joinToString` normalizes CRLF to LF and `split("\n")` treats CR-only as one line, but impact depends on users importing non-LF files, for which no evidence exists. |

### 第一批 medium/low — FALSE_POSITIVE

| ID | OCR 类别 | 位置 | 结论 | 依据 |
|---|---|---|---|---|
| 7 | bug | AppUsageStore.kt:88 | FALSE_POSITIVE | Sole caller `TcpStateMachine.kt:2640` passes `arbiter.activeOfUid(uid)`, an active-connection count ≥1, so non-positive `current` cannot reach `merge`. |
| 9 | maintainability | AppUidResolver.kt:58 | FALSE_POSITIVE | Platform impl `ConnectivityAppUidResolver` does override `enqueue` (line 82), and `NONE` overrides `request` (line 83); the default `enqueue → NO_UID` only serves test doubles. |
| 13 | maintainability | CidrRoute.kt:99 | FALSE_POSITIVE | Duplication is real but the `CidrRouteTest` equivalence matrix (KDoc line 71) guards it and the sign-extended mask arithmetic is correct; no behavioral impact. |
| 16 | bug | DataPlaneSnapshot.kt:109 | FALSE_POSITIVE | Counters are process-monotonic cumulative totals (AGENTS.md) and a `windowSec > 0` baseline guard exists, so negative deltas cannot occur in current code. |
| 20 | maintainability | DnsTransportPolicy.kt:10 | FALSE_POSITIVE | Modes are 0..3 and `DNS_MODE_COUNT = 4` is currently correct; a fifth mode is a hypothetical future edit, not a present defect. |
| 22 | bug | DomainStatsCsv.kt:56 | FALSE_POSITIVE | Format is explicitly UTF-8 by contract and `DomainStatsCsvTest` locks the exact header bytes; a BOM would break the frozen export contract, so consumer import is outside this code. |
| 26 | bug | HealthTracker.kt:12 | FALSE_POSITIVE | Only production caller `SshVpnService.kt:193` and `HealthTrackerTest` construct it, always with the default threshold 2; no caller passes 0/negative. |
| 28 | maintainability | GfwListMatcher.kt:79 | FALSE_POSITIVE | Builder collections are freshly created at lines 60-63 and never mutated after `parse`; concurrent reads are safe and `AdBlocker.matcher` is `@Volatile` for publication. |
| 32 | maintainability | Icmpv6Responder.kt:28 | FALSE_POSITIVE | AGENTS.md explicitly specifies "对 fd00::/8 段内任意 NS 回 NA"; ignoring `ignoredDstIp` matches that design, and outgoing NA hop limit 255 is set at line 117. |
| 33 | maintainability | NetworkReconnectPolicy.kt:48 | FALSE_POSITIVE | `registerNetworkCallback(request, callback)` (SshVpnService:1247) delivers callbacks on one looper and `handleNetworkEvent` calls `onEvent` synchronously (line 1334), so no cross-thread race exists. |
| 39 | maintainability | ResourceLimits.kt:93 | FALSE_POSITIVE | All callers pass freshly built maps (`VpnController:1805`, `AppUsageStore:190-199`, `ResourceProfileViewModel`), none retains/mutates them afterwards, so by-reference storage is safe today. |
| 44 | bug | Socks5ProxyServer.kt:1475 | FALSE_POSITIVE | `handleAccept` calls `startTimeoutChecker()` at line 399 before the connection is started, so the job field is published before `onTargetConnected` (line 1011) runs on the SSH dispatcher; no overlapping check-then-act. |
| 63 | bug | ExitHealthEvaluator.kt:44 | FALSE_POSITIVE | zero sentinel is ambiguous only if `now==0L`, but the sole production caller passes `System.currentTimeMillis()` (VpnController.kt:2345) and tests use 1000L, so the stuck-Degraded scenario is unreachable. |
| 64 | maintainability | ExitHealthEvaluator.kt:43 | FALSE_POSITIVE | non-probeable states cannot reach `decide`: VpnController.kt:2349 filters candidates with `ExitHealthEvaluator.shouldProbe` first, and the reviewer admits unreachability today. |
| 82 | bug | TunnelConfig.kt:48 | FALSE_POSITIVE | every production caller passes the same source value (`VpnController.kt:615` `password`, `SshVpnService.kt:533/1464` `cfg.password`/`merged.password`), so an empty string cannot override a different stored password via `?:`. |
| 94 | maintainability | AdBlocker.kt:3 | FALSE_POSITIVE | although KDoc claims no Android dependency, `app/build.gradle.kts:25-29` sets `isReturnDefaultValues = true` and AdBlockerTest.kt:19 calls `setEnabled` without failure, so the claimed JVM test crash does not occur (doc drift only). |
| 97 | bug | AppIdentity.kt:31 | FALSE_POSITIVE | the only production construction (AppModule.kt:48) is `fromPackageManager`, whose lambda wraps `getNameForUid` in `runCatching`; no throwing lookup reaches `packageOf` on the packet path. |
| 104 | bug | AppUidResolver.kt:41 | FALSE_POSITIVE | D-19 intentionally requires 4/16-byte addresses and throws early; production passes `conn.srcIpBytes`/`dstIpBytes` copied from parsed packets (TcpStateMachine.kt:2443), so the data plane cannot hit this. |
| 105 | performance | AppUidResolver.kt:136 | FALSE_POSITIVE | `completed()`/`NONE` are test doubles; DI injects `ConnectivityAppUidResolver` (AppModule.kt:60) whose `PendingUidRequest` path does not allocate per connection. |
| 106 | bug | AppUidResolver.kt:140 | FALSE_POSITIVE | Every synchronous completion path yields `NO_UID`, so `classify(-1)` returns `OTHER` at AppCategoryRules.kt:55 before any binder IPC; the stated packetLoop hazard cannot occur. |
| 109 | bug | AutoTuner.kt:188 | FALSE_POSITIVE | `maxByOrNull` re-evaluates `exact - pct` each iteration, so after a category is incremented its score drops and remainders spread; the equal-weight case is covered by AutoTunerTest.kt:201. |
| 115 | bug | ChecksumCalculator.kt:96 | FALSE_POSITIVE | Both callers pass even lengths (Icmpv6Responder.kt:106 `24+8`, :150 `16+8`), so `while (pos < limit())` cannot underflow; checksum validity is asserted in the test. |
| 116 | bug | ChecksumCalculator.kt:89 | FALSE_POSITIVE | The only call sites (Icmpv6Responder.kt:139,182) pass 16-byte IPv6 addresses, making the 4-byte-address scenario unreachable. |
| 117 | bug | ChecksumCalculator.kt:64 | FALSE_POSITIVE | Production callers supply same-family 4/16-byte addresses and valid bounds; `PacketChecksumPropertyTest` locks correctness for 400 random cases. |
| 118 | bug | ChecksumCalculator.kt:0 | FALSE_POSITIVE | Sole caller `PacketWriter.writeIpv4HeaderChecksum` uses BIG_ENDIAN and even 20B header and restores position on the happy path; no runtime failure path exists. |
| 119 | bug | ConnectionBudgetHolder.kt:24 | FALSE_POSITIVE | `maxConnections` comes from profile constants 48/96/144 or `coerceIn(32, MAX_THREADS)`, so `ConnectionBudget`'s `require(limit>0)` cannot be violated. |
| 122 | bug | ConnectivityProber.kt:51 | FALSE_POSITIVE | `runHealthProbe` constructs a fresh `ConnectivityProber` per call (SshVpnService.kt:251-260), so `phase` is never shared across concurrent probes. |
| 123 | bug | ConnectivityProber.kt:119 | FALSE_POSITIVE | The prober connects only to the local `Socks5ProxyServer`, whose `buildSuccessReply` (line 1136) always returns a 10-byte ATYP=IPv4 reply, so the fixed read is correct. |
| 124 | bug | DnsTransportPolicy.kt:37 | FALSE_POSITIVE | The `else -> REMOTE` fallback is explicitly locked by `DnsTransportPolicyTest.kt:33-36` and no fifth mode constant exists. |
| 133 | bug | HealthTracker.kt:14 | FALSE_POSITIVE | All writers (`onSuccess`/`onFailure`) run immediately before `@Synchronized reportMergedHealth` on the same coroutine, whose service monitor unlock/lock gives readers a happens-before edge. |
| 136 | bug | IpPacketParser.kt:260 | FALSE_POSITIVE | Production clamps `buffer.limit(packetStart + totalLen)` and rejects oversized totals (VpnController.kt:1328-1337), so `maxPos` never exceeds the limit. |
| 137 | bug | IpPacketParser.kt:442 | FALSE_POSITIVE | Returning a stale "valid-looking" address while incrementing `staleReads` is the documented design, explicitly locked by `IpPacketParserTest.kt:298`. |
| 142 | performance | PacketProcessor.kt:44 | FALSE_POSITIVE | `packetLoop` inherits `Dispatchers.IO` (VpnController.kt:127,775), not `Dispatchers.Default`; the `@Singleton` 100ms loop's lifetime is intentional. |
| 143 | maintainability | PacketStats.kt:15 | FALSE_POSITIVE | No production code writes `stats.errors.value` outside `syncToFlows()` (only `PacketProcessor.kt:68` exposes it), so the mutable exposure has no observable effect. |
| 145 | bug | PacketWriter.kt:104 | FALSE_POSITIVE | Checksums are written last and all production buffers are `ByteBuffer.allocate`, so position movement and `arrayOffset()` cannot corrupt subsequent writes. |
| 146 | bug | PacketWriter.kt:43 | FALSE_POSITIVE | All callers derive src/dst from the same packet/connection, so the mismatched-family and `toShort()` truncation scenarios are unreachable. |
| 149 | bug | RemoteDomainResolver.kt:12 | FALSE_POSITIVE | `JschSshClient.kt:1315` already builds the list with `out.toList()` (defensive copy); 8 is a per-A/AAAA-reply cap and no consumer assumes `ips.size <= 8`. |
| 156 | bug | StageCounters.kt:51 | FALSE_POSITIVE | Six atomic `get()` calls are non-atomic, but counters reset only once at connect (`VpnController:570`) with health monitor stopped; `dnsQueries` is never reset so delta bases stay consistent — no mixed/negative window shown. |
| 157 | maintainability | SshIoDispatcher.kt:33 | FALSE_POSITIVE | `@Singleton` process-level pool uses daemon threads + `allowCoreThreadTimeOut`, so threads are reclaimed; no shutdown hook needed and no thread leak. |
| 161 | security | StatsRuleText.kt:15 | FALSE_POSITIVE | Sole caller `StatsListOps:28-29` skips empty domains and domains come from dnsjava-escaped DNS names (no literal newlines), so `//^` and rule injection are unreachable. |
| 165 | maintainability | StatsSuggestionStore.kt:79 | FALSE_POSITIVE | `@Synchronized` makes both `_state.value` reads see the same list, and `List.minus` matches current `Suggestion` equality — only a speculative future field change. |
| 166 | bug | TunSink.kt:16 | FALSE_POSITIVE | No caller passes pooled/reused buffers (each packet is freshly built); ownership contract is a doc suggestion with no current defect. |
| 167 | bug | TunSink.kt:32 | FALSE_POSITIVE | Production `TunWriter:116-126` overrides with a single all-or-nothing `Pending`; the partial-success default is used only by `tunSinkOf` test doubles, not production callers. |
| 168 | bug | TunWriter.kt:235 | FALSE_POSITIVE | `failRemaining` runs only after `join` timeout/interruption; normal close drains the queue first (`:187-189`), so control packets are not spuriously counted as failures. |
| 169 | performance | TunWriter.kt:100 | FALSE_POSITIVE | `Log.w` goes only to logcat; exported logs come from `VpnController.addLog` via the throttled `onControlDropped` callback, so no exported-log flooding. |
| 170 | bug | TunWriter.kt:75 | FALSE_POSITIVE | No production path calls `attach()` after `close()`; lifecycle-misuse hardening only. |
| 171 | maintainability | TuningAdvisor.kt:174 | FALSE_POSITIVE | `currentCaps[uid]!!` is guarded by the preceding `(currentCaps[uid] ?: 0) > 0` check, so no NPE or behavior error — pure style. |
| 173 | bug | TunnelChannel.kt:14 | FALSE_POSITIVE | `JschTunnelChannel:25-26` always returns non-null cached streams, so `Socks5ProxyServer:1029` `?: return` is unreachable in production. |
| 174 | bug | TunnelChannel.kt:41 | FALSE_POSITIVE | `JschTunnelChannel.disconnect()` is reached via the idempotent `@Synchronized close()`; no double/concurrent invocation is demonstrated — typing/doc suggestion only. |
| 175 | maintainability | TunnelChannel.kt:48 | FALSE_POSITIVE | Caller runs it inside `scope.launch` on `Dispatchers.IO` (`Socks5ProxyServer:922-924`) and `JschSshClient:1612` has an internal multi-candidate budget; no main-thread or unbounded call shown. |
| 176 | bug | VpnNetwork.kt:51 | FALSE_POSITIVE | `DnsInterceptor` allocates only `fd00::N` (fd00::/8 per `DnsInterceptorTest:568`), so `fd01:`/uppercase cases are never produced here; latent inconsistency, no reachable impact. |
| 178 | bug | UdpRelay.kt:79 | FALSE_POSITIVE | `buffer.limit(payloadStart + payloadLength)` caps the DNS slice so no over-read is possible, and dnsjava ignores trailing bytes; malformed-packet misparse not shown. |
| 179 | maintainability | ProxyExit.kt:10 | FALSE_POSITIVE | `ProxyExitRepository:56/83` normalizes names via `ExitId.normalize` before persisting, so `toDomain:131` receives lowercase names — no mapper builds a non-normalized one. |
| 180 | maintainability | ExitId.kt:35 | FALSE_POSITIVE | Callers' duplicated canonicalization is correct today; refactor suggestion with no current defect. |
| 182 | maintainability | DomainExitPromotion.kt:33 | FALSE_POSITIVE | The session gate exists to block mid-session ENABLE (`ExitPromotionSessionGateTest:21`); mid-session disable taking effect via `snapshot.enabled=false` is consistent with that intent, no invariant violated. |
| 183 | bug | ExitRuleParser.kt:262 | FALSE_POSITIVE | Rejecting any-local CIDR bases is intentional (`RoutingProbe:20` uses 0.0.0.0 as a placeholder; AGENTS hotfix rejects 0.0.0.0/:: as a target), and `0.0.0.0/8` is not a useful route. |
| 185 | bug | ExitRuleText.kt:20 | FALSE_POSITIVE | Caller `MultiExitViewModel:220` validates `name` via `proxyExitRepository.rename`, which calls `ExitId.normalize` (`ProxyExitRepository:83`); an empty `to` never reaches the rewrite. |
| 190 | bug | RoutingSuggestions.kt:71 | FALSE_POSITIVE | The apply path `DomainStatsViewModel:283` validates via `normalizeDomain` and shows failure for invalid names, matching AGENTS ("无效 → 失败提示, 不能弹已保存"); UX filter suggestion only. |
| 191 | bug | RoutingTable.kt:17 | FALSE_POSITIVE | Production never mutates `parsed.rules/issues` or the fresh `HashSet` from `RoutingTableStore:50`; defensive copy is hardening, no current violation. |
| 193 | bug | SimpleRoutingPolicy.kt:169 | FALSE_POSITIVE | Production policies come from `parse` (validated) or `upsert*` (validated via `normalizeDomain`/`isValidPackage`); arbitrary raw construction is not used. |
| 195 | bug | TunnelPlugin.kt:19 | FALSE_POSITIVE | The adjacent KDoc at `:17` explicitly documents the blank default for plugins that don't distinguish exits — no contract mismatch. |
| 196 | security | TunnelPlugin.kt:61 | FALSE_POSITIVE | `socksAuth` is consumed only as `auth.first/second` bytes (`ConnectivityProber:97-98`, `TcpStateMachine:1344`), never logged — no credential exposure. |
| 197 | bug | TunnelPlugin.kt:69 | FALSE_POSITIVE | Production `Socks5TunnelPlugin` overrides both callbacks (per AGENTS), and default no-ops serve only test doubles — no direct-relay dead-wait shown. |
| 199 | other | TunnelManager.kt:187 | FALSE_POSITIVE | `startExit` callers are inside the connect flow serialized by `connectMutex` (`VpnController:619/840`; AGENTS "会话变更全部串行于 connectMutex") — no concurrent same-id start shown. |

### 第二批 medium/low — CONFIRMED（含非功能性问题，全部保留）

| ID | OCR 类别 | 位置 | 结论 | 依据 |
|---|---|---|---|---|
| 0 | bug | AesGcmCipher.kt:19 | CONFIRMED | `encrypt` returns a prefix-matching plaintext verbatim, then `decrypt` base64-decodes the remainder (line 31) and returns null on failure, so such a password is silently destroyed. |
| 1 | bug | SshInjectorApplication.kt:35 | CONFIRMED | `migrateLegacyPlaintextPasswords()` returns `legacy.size` (candidate count, ServerRepository:138) and ignores CAS update results, so the log at line 37 can claim rows were migrated while they remain plaintext. |
| 20 | bug | SshKeyManager.kt:700 | CONFIRMED | The comment is `android-generated@System.currentTimeMillis()` (line 841) while provisioning matches whole lines with `grep -qFf` (ssh_setup_script.sh:140), so regeneration/cache invalidation appends duplicate authorized_keys lines instead of recognizing the key. |
| 21 | performance | SshKeyManager.kt:519 | CONFIRMED | The file-backed algorithm path returns `firstLine` without populating `algorithmCache`, so every call re-reads and AES-GCM-decrypts the meta file (contrast cache writes at 491/502). |
| 22 | bug | SshKeyManager.kt:385 | CONFIRMED | `require(payload.size <= MAX_IMPORTED_KEY_SIZE)` runs after `cipher.doFinal()` (384), so it cannot bound decryption allocation, and `runCatching{}.getOrNull()` silently rejects large legitimate PEMs as "无法访问私钥". |
| 27 | bug | StrictModeReporter.kt:81 | CONFIRMED | `drain()` swaps the three counters and `firstFrame` in separate atomics (81-85), so a concurrent violation can split its count and frame across lines, and the frame carries no Kind. |
| 30 | bug | AppMetrics.kt:66 | CONFIRMED | `containsKey` + `size` + `merge` is a non-atomic check-then-act on ConcurrentHashMap, so concurrent new keys can exceed MAX_KEYS=64 (a soft diagnostic bound). |
| 33 | bug | DomainIpResolver.kt:60 | CONFIRMED | `resolveLocally` trims the host (DnsInterceptor:951) but remote `RemoteLookup.isValidHost` rejects trailing dots (RemoteLookup:65-68), so `"example.com."` yields LOCAL_FALLBACK with a bogus "域名不合法" cause. |
| 34 | performance | StatsListApplier.kt:49 | CONFIRMED | `restore` hardcodes `touchedAdBlock = true`, so undoing a DOMAIN_LIST-only batch needlessly re-parses and recompiles the ad matcher via `reloadAdBlockRules()` (line 71). |
| 41 | bug | SshVpnService.kt:275 | CONFIRMED | Plain `var exitIpFetchAttempts` is read/incremented from two `Dispatchers.IO` coroutines (`healthJob` and `eventProbeJob`, lines 214-237), so concurrent probes can both pass the cap and double-fetch; `lastReportedStep` reset at 211 is outside `@Synchronized reportMergedHealth`. |
| 48 | bug | AndroidKeyStoreIdentity.kt:178 | CONFIRMED | Only one leading zero is stripped, so an X/Y with two leaves `trimmed.size == targetSize + 1`, making `offset = -1` and `System.arraycopy` throw (185-187), surfacing as an opaque sign/auth failure. |
| 64 | bug | JschSshClient.kt:246 | CONFIRMED | findHostLine reads known_hosts via readText() without the 'lock' used by saveHostKey/removeHostKey truncate-and-rewrite (184,204), while 3 sessions connect in parallel (792) and each can TOFU-save, so readers can observe a half-written file or IOException escaping KEX. |
| 66 | bug | JschSshClient.kt:1321 | CONFIRMED | catch(Exception) catches CancellationException thrown by delay inside readFramed when awaitOrCancel cancels the probe (1166-1168), logging a bogus WARNING and returning a value while cancelled instead of rethrowing as reconnectSessionUnlocked:1485 does. |
| 68 | bug | ConnectFailureState.kt:16 | CONFIRMED | Early-failure callers (VpnController:2318-2320) bypass connect()'s state reset that clears exitIp/error (582-591), so this copy leaves stale exitIp/error visible in the terminal Failed frame. |
| 72 | bug | SshKeyManager.kt:173 | CONFIRMED | importPrivateKey checks only the private-key file while importPublicKey:206-209 checks file, .pub and Keystore, and generateKeyPair:63 checks only Keystore, so the same alias silently shadows a generated/public-only key resolved first by getKeyKind:235-239. |
| 84 | bug | AppMetrics.kt:88 | CONFIRMED | summaryOnce sets summaryEmitted=true even when summary() returns "", so an early empty call (e.g. VpnController:908/2320) permanently suppresses the session's later genuine summary, unlike the callers' isNotEmpty guard. |
| 86 | bug | ProxyExitRepository.kt:59 | CONFIRMED | runCatching catches Throwable including CancellationException from suspending Room insert (Daos.kt:135), converting cancellation into Result.failure instead of propagating (same at rename:86). |
| 91 | performance | ServerRepository.kt:195 | CONFIRMED | Each chunked insertAll/deleteAll is its own Room transaction (contradicting the single-emission comment), and SshVpnService:729-744 uses collectLatest on distinct whitelist sets, so >500 apps cause repeated TUN rebuilds. |
| 94 | bug | SshVpnService.kt:583 | CONFIRMED | pendingSwitch is assigned after an isReconnecting check while the only drain in autoReconnect's finally (1483-1488) sets reconnecting=false first and is not under reconnectLock, so an interleaving finish drops the queued switch. |
| 98 | bug | VpnController.kt:1061 | CONFIRMED | updateDnsMode resets excludedRoutes to baseExcludedRoutes, dropping the SYSTEM-mode DNS host routes added at 723-739, so isSystemDnsQuery:1417-1419 still true but bypassVpn at 1350 is false and SYSTEM DNS breaks until reconnect. |

### 第二批 medium/low — NEEDS_VERIFY

| ID | OCR 类别 | 位置 | 结论 | 依据 |
|---|---|---|---|---|
| 2 | maintainability | SshInjectorApplication.kt:25 | NEEDS_VERIFY | `"app_prefs"`/`"language"` are indeed duplicated in SettingsDataStore:496-498 and MainActivity:48-49, but a key rename is a hypothetical future edit with no current runtime failure. |
| 3 | maintainability | ChannelCandidateOrdering.kt:28 | NEEDS_VERIFY | `comparator()` is public but only called by `filterAndOrder` (line 26); misuse by a future caller is hypothetical, not current behavior. |
| 4 | bug | AndroidKeyStoreIdentity.kt:339 | NEEDS_VERIFY | `trimmed[0]` does throw on an empty DER INTEGER and parsers at 273-292 lack bounds checks, but ECDSA r/s are never empty in practice, so this needs malformed provider output. |
| 5 | bug | AndroidKeyStoreIdentity.kt:156 | NEEDS_VERIFY | `publicKey.encoded` is nullable (platform type) and `takeLast(32)` assumes a 44-byte SPKI; Android Keystore normally returns that layout, so wrong-key extraction needs provider deviation. |
| 6 | maintainability | ChannelOpenPlanner.kt:87 | NEEDS_VERIFY | `classifyFailure` matches the literal lowercase `"session is down"`, so an unnecessary pool rebuild requires an unrelated error message containing that exact phrase. |
| 7 | style | ChannelOpenPlanner.kt:75 | NEEDS_VERIFY | The local `fastReject` plus explicit `return` at 75-76 is style-only and produces identical behavior. |
| 8 | documentation | RemoteCommandExecutor.kt:20 | NEEDS_VERIFY | The KDoc is indeed silent on timeout/cancellation guarantees and 60000 is unhoisted, but this is a documentation nit with no runtime effect. |
| 9 | maintainability | RemoteCommandExecutor.kt:16 | NEEDS_VERIFY | The interface is SAM but not `fun interface`; that only affects test-double ergonomics, not behavior. |
| 10 | documentation | RemoteLookup.kt:38 | NEEDS_VERIFY | KDoc claims two slots while `MAX_IPS = 8` and `parseAnswers` takes 8 (line 147); doc-only mismatch. |
| 11 | style | RemoteLookup.kt:149 | NEEDS_VERIFY | The named unused catch parameter `e` is harmless Kotlin with no runtime effect and no concrete static-analysis failure shown. |
| 12 | maintainability | RoundTripProbe.kt:21 | NEEDS_VERIFY | `slowFailMs = 0` would classify every failure as a black hole, but production passes the constant 2500L (JschSshClient:612,1141) and RoundTripProbeTest pins the threshold. |
| 14 | maintainability | AppModule.kt:50 | NEEDS_VERIFY | Aliases hold today because `JschSshClient` is `@Singleton` (JschSshClient.kt:560) and SshChannelFactory is injected concretely (SshVpnService:77); losing the annotation is hypothetical. |
| 16 | maintainability | JschSshClient.kt:180 | NEEDS_VERIFY | The key is base64-encoded twice (line 181) and decoded twice (line 239), a documented historic format; the OpenSSH-compat KDoc is misleading but in-app fingerprint checks still work. |
| 17 | bug | ConnectFailureState.kt:12 | NEEDS_VERIFY | The `Failed` overwrite only matters if a concurrent disconnect sets Disconnected/Disconnecting; in the early-failure path `isRunning=false` makes `disconnectInternal` skip that state change (VpnController:910). |
| 18 | maintainability | DomainModels.kt:23 | NEEDS_VERIFY | The constructor does retain the caller's `List` without copying, but production callers pass freshly parsed/UI lists, so mutability-based hash change needs a hypothetical caller. |
| 23 | maintainability | SshKeyManager.kt:792 | NEEDS_VERIFY | `ignoredFullAlias` is indeed never read; there is no runtime impact. |
| 24 | documentation | ResourceProfile.kt:12 | NEEDS_VERIFY | KDoc says LITE targets 250MB while `LITE_LIMITS.targetPssMb = 300` (line 193); doc-only and AGENTS/ResourceProfileTest lock 300. |
| 25 | maintainability | ResourceProfile.kt:252 | NEEDS_VERIFY | `BULK_QUOTAS` is a literal copy of `DAY_QUOTAS` (242-250); drift risk only, current values are correct. |
| 26 | documentation | ServerProvisioning.kt:9 | NEEDS_VERIFY | The doc calls the same-APK SHA-256 a tamper check while it is really a build-drift guard (SetupScriptConsistencyTest); no runtime effect. |
| 28 | maintainability | StrictModeReporter.kt:97 | NEEDS_VERIFY | `supported()` has no callers anywhere (grep confirms), so this is dead code only. |
| 29 | performance | ServerDeleter.kt:30 | NEEDS_VERIFY | `getAllServers()` decrypts every stored password via Keystore just to collect ids and `getServerById` adds a second query; performance only, no functional impact. |
| 31 | maintainability | AppMetrics.kt:3 | NEEDS_VERIFY | Importing UI `LogLevel` into a domain object is a layering smell but has no runtime effect. |
| 35 | maintainability | ServerRepository.kt:112 | NEEDS_VERIFY | The Elvis chain is redundant because `encrypt` is idempotent on `enc:v1:` (AesGcmCipher:19), but current code preserves ciphertext byte-stably as AGENTS requires; style-only. |
| 36 | bug | ServerRepository.kt:77 | NEEDS_VERIFY | The create branch keeps `incoming.id` and DAO `insert` uses REPLACE (Daos.kt:17-18), but both production callers pass fresh configs with id=0 (ServerEditViewModel:138, ServerWizardViewModel:270), so overwriting needs a hypothetical caller. |
| 37 | bug | SessionLock.kt:23 | NEEDS_VERIFY | Overflow at `Long.MAX_VALUE` and non-overflow-safe deadline comparison are theoretical (only caller passes 3000ms, SshVpnService:1037); the 20ms poll overshoot is real but bounded. |
| 38 | maintainability | SessionLock.kt:25 | NEEDS_VERIFY | `tryLock` polling can barge ahead of queued `withLock` waiters, but this is acceptable for the last-resort force-disconnect path and has no demonstrated impact. |
| 39 | bug | BootReceiver.kt:51 | NEEDS_VERIFY | `catch (Exception)` would swallow cancellation, but the standalone `CoroutineScope(Dispatchers.IO)` launched in `onReceive` is never cancelled in production. |
| 40 | bug | BootReceiver.kt:40 | NEEDS_VERIFY | Only `ForegroundServiceStartNotAllowedException` gets a dedicated message; SecurityException/IllegalStateException fall into the generic outer log, i.e. log-only misattribution. |
| 42 | maintainability | VpnController.kt:527 | NEEDS_VERIFY | Per-session flags do live in the companion (527-532) and are reset in multiple paths (932/1102), but `VpnController` is `@Singleton` so production lifetime matches and only test isolation is at risk. |
| 43 | bug | AesGcmCipher.kt:20 | NEEDS_VERIFY | Write path lets the provider choose the IV while read hardcodes 12 (line 33); both paths use the same in-process provider today (12-byte default), so divergence needs a provider change. |
| 44 | maintainability | AesGcmCipher.kt:38 | NEEDS_VERIFY | Blanket `catch (e: Exception) { null }` hides AEAD/base64/provider failures without logging, but the KDoc (line 12) explicitly specifies null-on-decrypt-failure, so the impact is diagnostic only. |
| 45 | bug | SshInjectorApplication.kt:39 | NEEDS_VERIFY | `catch (Exception)` could swallow cancellation at the suspend call, but `appScope` is never cancelled in production; dropped stack trace is diagnostic-only. |
| 46 | bug | ChannelCandidateOrdering.kt:29 | NEEDS_VERIFY | `compareBy` re-reads live `activeChannels.get()`/`lastOpenStallAtMs` per comparison while IO threads mutate them (JschSshClient:1275,1331), so ordering can be inconsistent; a TimSort contract failure needs a larger pool with concurrent churn. |
| 49 | maintainability | AndroidKeyStoreIdentity.kt:299 | NEEDS_VERIFY | The documented tags `0x80/0x81` contradict `require(tag == 0x02)` at 309, but Android Keystore returns raw 64 bytes (size==64 branch at 268), so this fallback is effectively unreachable. |
| 50 | maintainability | AndroidKeyStoreIdentity.kt:106 | NEEDS_VERIFY | The companion flag is non-volatile and read on signing threads, but no production code ever sets it (grep shows only SshKeyManager's unused property), so no stale read today. |
| 51 | bug | AndroidKeyStoreIdentity.kt:222 | NEEDS_VERIFY | `ssh-rsa` maps to `SHA1withRSA` and hardware keys may reject it, but AGENTS notes `ssh-rsa` is removed from the algorithm whitelist, so this only bites if JSch negotiates the legacy name. |
| 52 | performance | CredentialCrypto.kt:21 | NEEDS_VERIFY | Code does call @Synchronized getOrCreateKey (containsAlias+getEntry IPC) on every encrypt/decrypt and AesGcmCipher is stateless, but the "dominates AES work" perf impact is unmeasured, not a correctness defect. |
| 54 | maintainability | RemoteCommandExecutor.kt:8 | NEEDS_VERIFY | ServerProvisioner:263 indeed passes keyAlias=null making JschSshClient.execSingleShot:1851 key branch unreachable, but this is dead-code/design only with no runtime impact. |
| 57 | bug | RoundTripProbe.kt:22 | NEEDS_VERIFY | Predicate literally misses "timed out", but the only caller uses HEARTBEAT_EXEC_TIMEOUT_MS=5000 > ROUND_TRIP_SLOW_FAIL_MS=2500, so elapsed-threshold usually catches real timeouts; impact depends on actual exception text. |
| 58 | bug | RemoteResolvePlanner.kt:30 | NEEDS_VERIFY | Budget really uses System.currentTimeMillis(), but corruption requires an NTP/manual clock jump inside the 5s window, a runtime condition not provable from code. |
| 60 | bug | RemoteResolvePlanner.kt:43 | NEEDS_VERIFY | null is indeed mapped to Failed even when attemptMs was truncated by the 5s total budget (3 sessions x 3 DNS candidates), but DomainIpResolver:101-108 handles Failed and Unavailable identically as INFO fallback, so only the detail text is misleading. |
| 61 | bug | RemoteResolvePlanner.kt:38 | NEEDS_VERIFY | left<=0 can return Failed with initial detail "无可用候选" after only Unavailable results, but caller DomainIpResolver:105-108 still just logs INFO and falls back, so impact is misleading diagnostics only. |
| 62 | maintainability | AppModule.kt:41 | NEEDS_VERIFY | provideAppUsageDao is indeed the only unscoped DAO provider, but Room caches the DAO internally so there is no current functional impact. |
| 63 | bug | JschSshClient.kt:754 | NEEDS_VERIFY | currentConfig is a plain var written by connect/disconnect (778,1529) and read on pooled Dispatchers.IO scopes (940,1442), but it is set before sessions launch so stale-null visibility depends on scheduling, not statically provable. |
| 65 | performance | JschSshClient.kt:1382 | NEEDS_VERIFY | isSessionWritable does a blocking sendKeepAliveMsg on the caller thread at 1722; a stall requires a full TCP send buffer (SO_TIMEOUT only bounds reads), so runtime-dependent. |
| 67 | maintainability | TunnelModule.kt:20 | NEEDS_VERIFY | "socks5" is duplicated here and in Socks5TunnelPluginFactory:51; both currently equal, so only future drift can cause the runtime "Unknown tunnel" failure. |
| 69 | maintainability | DomainModels.kt:15 | NEEDS_VERIFY | isActive/updatedAt are var, but grep shows no direct assignment anywhere (all updates via copy in ServerRepository), so mutation risk is theoretical only. |
| 70 | maintainability | DomainModels.kt:16 | NEEDS_VERIFY | java.util.Date is mutable, but no code mutates these fields; breaking equals/hashCode requires external reference mutation that does not occur in production. |
| 71 | bug | DomainModels.kt:13 | NEEDS_VERIFY | keyAlias "" sentinel and nullable password coexist, but ServerFormValidator:104-105 blocks empty keyAlias and SshVpnService:391 placeholder is only for the foreground notification, not a connect. |
| 73 | bug | SshKeyManager.kt:595 | NEEDS_VERIFY | substring(aliasPrefix.length) would throw on a <8-char file name and generatedKeysDir is not scanned, but all normal writes use the "ssh_key_" prefix, so a stray/legacy file is required. |
| 74 | security | SshKeyManager.kt:335 | NEEDS_VERIFY | GCM auth failure returns raw bytes as text, which getPublicKey:481 can return as a key, but this needs a corrupted/tampered .meta file (normal decrypt succeeds). |
| 75 | bug | SshKeyManager.kt:426 | NEEDS_VERIFY | getPrivateKeyForAuth returns null for imported PEM so canAccessKey:555 would be false, but grep shows no production callers of canAccessKey/sign, so no visible impact. |
| 76 | bug | ResourceProfile.kt:149 | NEEDS_VERIFY | validateQuotas checks only sums and would accept 105/-5 or negative minConns, but percents come from categoryPercents CSV fed by bounded UI sliders, so corruption requires invalid persisted input. |
| 77 | bug | ResourceProfile.kt:123 | NEEDS_VERIFY | uplinkBound uses advertised return window (65535 shl windowScale) and relayBufferBytes rather than an MSS-sized slot, so the worst-case budget estimate may undercount, but only estimation is affected. |
| 78 | bug | ResourceProfile.kt:147 | NEEDS_VERIFY | No init/require enforces pendingReturnBytes>=65535 shl windowScale, but ProfileLimits is constructed only in three fixed presets (176/197/215) and ResourceProfileTest checks it; no arbitrary override reaches production. |
| 79 | maintainability | ServerProvisioning.kt:32 | NEEDS_VERIFY | StepResult is referenced only in its own file (grep), duplicating ProvisionEvent, but dead code has no runtime impact. |
| 80 | performance | StrictModeReporter.kt:71 | NEEDS_VERIFY | Frame string is built on every violation before compareAndSet, but only minor per-violation garbage is at stake and no measured performance impact is shown. |
| 82 | bug | ServerDeleter.kt:29 | NEEDS_VERIFY | The read-modify-write sequence is unsynchronized so concurrent deletes can interleave, but it requires two delete calls racing (UI does not serialize them). |
| 83 | bug | ServerDeleter.kt:38 | NEEDS_VERIFY | clearLastServerId is indeed last, so an exception/kill after deleteServer leaves lastServerId dangling, but this needs a mid-sequence failure. |
| 85 | bug | AppMetrics.kt:94 | NEEDS_VERIFY | resetSession mutates counts/summaryEmitted without the synchronized(this) used by summaryOnce, but a race requires connect() concurrent with a teardown summary. |
| 87 | maintainability | ProxyExitRepository.kt:102 | NEEDS_VERIFY | setEnabled/delete discard the DAO affected-row count and return Unit, so a stale id silently succeeds, but this depends on a caller passing an invalid id. |
| 88 | bug | ServerDeletionPlan.kt:18 | NEEDS_VERIFY | deletedId is unused, but the only production caller (ServerDeleter:30) already filters it from remainingIds; promotion of a deleted row needs a different caller with a stale list. |
| 89 | bug | SystemDnsNetwork.kt:43 | NEEDS_VERIFY | Filter indeed misses 169.254/0.0.0.0/::/::ffff:127 and drops "::1234" via startsWith("::1"), but impact depends on which DNS hosts Android actually reports. |
| 90 | bug | StatsListApplier.kt:69 | NEEDS_VERIFY | reload() runs after writeState without NonCancellable, so cancellation after the DataStore commit leaves the overlay/matcher stale, but requires cancellation in that narrow window. |
| 92 | bug | BootReceiver.kt:25 | NEEDS_VERIFY | goAsync work has no timeout and a bare CoroutineScope(Dispatchers.IO) with no Job, but a broadcast ANR requires a slow DataStore cold read beyond the ~10s window. |
| 93 | bug | SshVpnService.kt:85 | NEEDS_VERIFY | scope is SupervisorJob-only with no CoroutineExceptionHandler and disconnectInternal:989-991 has unguarded Room/DataStore calls, but process crash requires one of those calls to throw. |
| 96 | performance | VpnController.kt:1479 | NEEDS_VERIFY | shouldBypassVpnRaw's Log.d is ungated by IS_DEBUG and allocates the string on each excluded-route match, but only bypassed packets pay and the perf impact is unmeasured. |
| 97 | bug | VpnController.kt:2243 | NEEDS_VERIFY | catch(Exception) does swallow CancellationException, but the loop also exits via isRunning=false set by teardown, so no actual leak today; this is structured-concurrency hygiene only. |
| 99 | performance | VpnController.kt:352 | NEEDS_VERIFY | executor is an unbounded cached pool and each bypass task (2070) can hold a socket for the 5s timeout, but thread growth needs a DNS burst or silent upstream drop. |
| 101 | maintainability | VpnController.kt:1119 | NEEDS_VERIFY | setVpnInterface overwrites streams without closing them, but both callers (524,1461) follow a teardown that nulls/closes streams; a leak needs a second call without teardown. |

### 第二批 medium/low — FALSE_POSITIVE

| ID | OCR 类别 | 位置 | 结论 | 依据 |
|---|---|---|---|---|
| 13 | maintainability | RemoteResolvePlanner.kt:42 | FALSE_POSITIVE | The production `probe` awaits `runDnsLookup`, which catches all non-cancellation exceptions into `Unavailable`/`Failed` (JschSshClient:1321-1327); only cancellation propagates by design. |
| 15 | maintainability | JschSshClient.kt:1938 | FALSE_POSITIVE | The `withContext(Dispatchers.IO)` try block has no suspension points (only blocking JSch calls and `Thread.sleep`), so cancellation cannot surface as `CancellationException` inside it; `withContext` handles it outside. |
| 19 | maintainability | DomainModels.kt:4 | FALSE_POSITIVE | Intentional per AGENTS i18n invariant: HealthStep/ConnectStage carry `@StringRes labelRes` and MainViewModelFormatTest resolves them via R.string without Robolectric. |
| 32 | bug | ServerDeletionPlan.kt:19 | FALSE_POSITIVE | Promoting a successor while clearing `lastServerId` is the intended test-locked policy (ServerDeletionPlanTest:12-16, AGENTS "提升默认 + 清 lastServerId"). |
| 47 | bug | AndroidKeyStoreIdentity.kt:113 | FALSE_POSITIVE | Misclassifying P-384 as P-256 needs `affineX.bitLength() <= 320` (>=64 leading zero bits of a 384-bit coordinate, ~2^-64); ordinary leading zero bytes leave it >320, so blob and `getAlgName` stay consistent. |
| 53 | bug | ChannelOpenPlanner.kt:67 | FALSE_POSITIVE | With CHANNEL_BUDGET_MS=9000 and SESSION_POOL_SIZE=3 every candidate gets share 3000ms >= OPEN_STALL_MIN_MS=1000, so timeout truncation below the stall threshold cannot occur in production. |
| 55 | bug | JschTunnelChannel.kt:17 | FALSE_POSITIVE | Production factory already calls channel.connect at JschSshClient:1683 then wraps at 1695, so wrapper.connect short-circuits on channel.isConnected (line 16); no re-open/exception swallowing path is reached. |
| 56 | bug | RemoteLookup.kt:124 | FALSE_POSITIVE | readFramed (JschSshClient:1359-1367) reads exactly expected=2+declared length, so trailing bytes never reach unframe and strict equality is correct there. |
| 59 | bug | RemoteResolvePlanner.kt:41 | FALSE_POSITIVE | Production attemptTimeoutMs is the positive constant 1500 (JschSshClient:627) and left>0 is checked first, so minOf(left,1500) is always >0; zero/negative budget is unreachable. |
| 81 | bug | StrictModeReporter.kt:46 | FALSE_POSITIVE | StrictMode ThreadPolicy is per-thread by design and AGENTS.md explicitly documents install at attachBaseContext for cold-start main-thread IO; data-plane threads doing IO/network are intentional, not missed targets. |
| 95 | bug | VpnController.kt:1129 | FALSE_POSITIVE | rebuildTunInterface and disconnect both run under connectMutex (SshVpnService:685/705 and 958), the documented session-serialization invariant, so teardown cannot interleave after the isRunning check. |
| 100 | bug | VpnController.kt:562 | FALSE_POSITIVE | Both production callers of vpnController.connect run inside connectMutex (SshVpnService:491,1422), the AGENTS.md session serialization invariant, so concurrent connect() calls cannot both pass the guard. |
| 102 | bug | VpnController.kt:1171 | FALSE_POSITIVE | inputStream/outputStream are declared @Volatile at lines 136/138, and teardown sets isRunning=false before nulling so the catch's isRunning guard prevents the claimed miscount. |


## 优先修复清单：功能性 bug（57 条，全部来自 CONFIRMED 且 OCR 类别 bug/security）

按子系统分组，**不删减**。第一批 high/critical 的 15 条确认项见前文 A 表。


### SSH / 密钥 / 加密（10 条）

| ID | 位置 | 问题摘要 |
|---|---|---|
| B2-0 | AesGcmCipher.kt:19 | `encrypt` returns a prefix-matching plaintext verbatim, then `decrypt` base64-decodes the remainder (line 31) and returns null on failure, so such a password is silently destroyed. |
| B2-48 | AndroidKeyStoreIdentity.kt:178 | Only one leading zero is stripped, so an X/Y with two leaves `trimmed.size == targetSize + 1`, making `offset = -1` and `System.arraycopy` throw (185-187), surfacing as an opaque sign/auth failure. |
| B2-64 | JschSshClient.kt:246 | findHostLine reads known_hosts via readText() without the 'lock' used by saveHostKey/removeHostKey truncate-and-rewrite (184,204), while 3 sessions connect in parallel (792) and each can TOFU-save, so |
| B2-66 | JschSshClient.kt:1321 | catch(Exception) catches CancellationException thrown by delay inside readFramed when awaitOrCancel cancels the probe (1166-1168), logging a bogus WARNING and returning a value while cancelled instead |
| B2-106 | JschSshClient.kt:1466 | `createSession` is a blocking, non-cancellable call, so if `disconnect()`/`handleError()` sets `isConnectedFlag=false` and `drainPool()` cancels `pooled.scope` (1541/1565) during it, the resumed code  |
| B2-107 | JschSshClient.kt:1684 | On `channel.connect` failure the catch only decrements `activeChannels` and rethrows, never calling `channel.disconnect()`, unlike `runDnsLookup`'s `finally` at 1328-1331 whose comment explicitly stat |
| B2-72 | SshKeyManager.kt:173 | importPrivateKey checks only the private-key file while importPublicKey:206-209 checks file, .pub and Keystore, and generateKeyPair:63 checks only Keystore, so the same alias silently shadows a genera |
| B2-110 | SshKeyManager.kt:347 | `getOrCreateImportWrapperKey()` does an unsynchronized `containsAlias` → `generateKey` check-then-act, and Android Keystore replaces an existing alias (the exact hazard already guarded with `@Synchron |
| B2-22 | SshKeyManager.kt:385 | `require(payload.size <= MAX_IMPORTED_KEY_SIZE)` runs after `cipher.doFinal()` (384), so it cannot bound decryption allocation, and `runCatching{}.getOrNull()` silently rejects large legitimate PEMs a |
| B2-20 | SshKeyManager.kt:700 | The comment is `android-generated@System.currentTimeMillis()` (line 841) while provisioning matches whole lines with `grep -qFf` (ssh_setup_script.sh:140), so regeneration/cache invalidation appends d |

### VPN Service / 会话编排（3 条）

| ID | 位置 | 问题摘要 |
|---|---|---|
| B2-41 | SshVpnService.kt:275 | Plain `var exitIpFetchAttempts` is read/incremented from two `Dispatchers.IO` coroutines (`healthJob` and `eventProbeJob`, lines 214-237), so concurrent probes can both pass the cap and double-fetch;  |
| B2-94 | SshVpnService.kt:583 | pendingSwitch is assigned after an isReconnecting check while the only drain in autoReconnect's finally (1483-1488) sets reconnecting=false first and is not under reconnectLock, so an interleaving fin |
| B2-115 | SshVpnService.kt:706 | `rebuildVpnInterfaceInternal` runs directly inside `collectLatest` (744) and `updateDnsMode()` (suspends on `dnsMode.first()` at 1030) lies between `establishVpnInterface()` — which already closed the |

### 仓储 / 用例 / 数据层（8 条）

| ID | 位置 | 问题摘要 |
|---|---|---|
| B2-33 | DomainIpResolver.kt:60 | `resolveLocally` trims the host (DnsInterceptor:951) but remote `RemoteLookup.isValidHost` rejects trailing dots (RemoteLookup:65-68), so `"example.com."` yields LOCAL_FALLBACK with a bogus "域名不合法" ca |
| B2-86 | ProxyExitRepository.kt:59 | runCatching catches Throwable including CancellationException from suspending Room insert (Daos.kt:135), converting cancellation into Result.failure instead of propagating (same at rename:86). |
| B2-112 | ProxyExitRepository.kt:89 | `rename` loads the whole entity with `getAllBlocking().firstOrNull` then `dao.update(current.copy(...))` (full-row `@Update`, Daos.kt:137-138), so a concurrent targeted `setEnabled`/`setPriority` UPDA |
| B2-114 | ServerRepository.kt:85 | `mergeForEdit` (98-117) copies `hostKeyFingerprint` from the stale entity read at 81 and `insertOrUpdateAndActivate` performs a whole-row `@Update` (Daos.kt:56-67) with no re-read or conditional finge |
| B2-113 | ServerRepository.kt:133 | The loop has no per-row try/catch despite the comment at 131 promising per-row resilience, so one `credentialCrypto.encrypt` failure aborts migration of all later legacy plaintext rows and the startup |
| B2-116 | VpnController.kt:577 | The per-session reset at 569-580 clears other counters but never resets `consecutiveReadFailures` (only written at 1176/1193) or `watchdogTightened` (1985/1998), while `applyResourceProfile()` re-arms |
| B2-117 | VpnController.kt:774 | `++tunGeneration` is evaluated inside the `launch` lambda, so a synchronous `rebuildTunInterface` (1138) can capture an earlier generation and cancel that job before it starts while its own loop runs, |
| B2-98 | VpnController.kt:1061 | updateDnsMode resets excludedRoutes to baseExcludedRoutes, dropping the SYSTEM-mode DNS host routes added at 723-739, so isSystemDnsQuery:1417-1419 still true but bypassVpn at 1350 is false and SYSTEM |

### 多出口 / 路由（9 条）

| ID | 位置 | 问题摘要 |
|---|---|---|
| B1-65 | ExitRuleParser.kt:125 | overflow issue is reported at hardcoded `MAX_RULES+1=513` instead of the actual `lineNo`, so with comments/blanks the UI marks the wrong line. |
| B1-69 | ExitRuleText.kt:66 | for `"a\n\n"` lineSequence+join yields `"a\n"`, which already ends with `\n`, so one trailing newline is lost despite the "逐字节保留" contract. |
| B1-184 | ExitRuleText.kt:85 | `prependAppRule` skips only an identical whole line; appending `app:com.foo -> jp` when `hk` exists creates a duplicate, and the parser keeps the first (`:116-117`) so the user's exit is silently igno |
| B1-74 | RoutingProbe.kt:20 | placeholder `0.0.0.0` can be matched by accepted low-prefix CIDRs such as `0.1.2.3/1` (parser rejects only prefix 0 and literal 0.0.0.0), producing a false hit for domain/app queries. |
| B1-73 | RoutingProbe.kt:47 | URL stripping stops at `/` and `?` but not `#`, so `https://example.com#anchor` becomes `example.com#anchor` and fails `isValidDomain` with "域名非法". |
| B1-186 | RoutingProbe.kt:85 | `parseBracketed` accepts any `parseIpLiteral` result, while `ExitRuleParser:200` requires `Inet6Address` — the test box reports a hit for `[1.2.3.4]` that the real parser rejects. |
| B1-89 | RoutingRuleText.kt:63 | neither upsert checks `ExitRuleParser.MAX_RULES`; inserting the 513th rule makes parse return an empty rule list (ExitRuleParser.kt:91-93,125-127), silently disabling all routing. |
| B1-188 | RoutingTableStore.kt:89 | `refresh()` has no error handling and the exit-reconcile collector (`VpnController:217-237`) has no try/catch, so a DataStore/Room exception kills it and stale exits are never reclaimed. |
| B1-192 | SimpleRoutingPolicy.kt:164 | `toText` puts all app lines before domain lines while `RoutingTable:39` is first-match-wins and `TcpStateMachine:1140-1146` sets both `pkg` and `domain` — a round trip flips example.com routing from j |

### 数据面 / 其他（24 条）

| ID | 位置 | 问题摘要 |
|---|---|---|
| B2-1 | SshInjectorApplication.kt:35 | `migrateLegacyPlaintextPasswords()` returns `legacy.size` (candidate count, ServerRepository:138) and ignores CAS update results, so the log at line 37 can claim rows were migrated while they remain p |
| B2-68 | ConnectFailureState.kt:16 | Early-failure callers (VpnController:2318-2320) bypass connect()'s state reset that clears exitIp/error (582-591), so this copy leaves stale exitIp/error visible in the terminal Failed frame. |
| B1-95 | AppCategoryRules.kt:56 | the `FLAG_SYSTEM` check returns SYSTEM before the built-in table is consulted, while `app_categories.txt:8,15,20,45` declares `BROWSER com.chrome.beta`, `com.android.browser`, `com.sec.android.app.sbr |
| B1-99 | AppUidProbe.kt:171 | `Socket(host, port)` uses the OS-default (effectively unbounded) connect timeout, and DomainStatsViewModel.kt:489 runs `probe()` under `Dispatchers.Default`, so a stalled loopback connect pins a share |
| B1-12 | CidrRoute.kt:21 | `val networkBytes: ByteArray = network.address` is a public mutable array read by both `matches` (line 48) and `matchesRaw` (line 88), with no copy/accessor guarding against caller mutation. |
| B1-17 | ConnectivityAppUidResolver.kt:56 | `DisableWindow(DISABLE_WINDOW_MS) { System.currentTimeMillis() }` uses non-monotonic wall time for the 30s pause, so clock/NTP jumps can expire or extend it. |
| B1-18 | ConnectivityProber.kt:308 | `readLine` returns a truncated line at `MAX_STATUS_LINE` without draining to `\n`, leaving the tail to be parsed as a header at line 222 or desyncing `httpExchange` (line 146). |
| B1-120 | DataPlaneSnapshot.kt:61 | `$ipv6Diagnostics · $tunnelDiagnostics` is unconditional, so empty `tunnelStats` (VpnController.kt:1701 when no active plugin) leaves a trailing ` · ` in the sole diagnostic log. |
| B1-126 | DnsInterceptor.kt:1047 | `onDnsResponse` trusts the caller-supplied `queryId` and never checks `response.header.id`, so any UDP packet arriving on the unconnected socket can be cached and mapped as the pending answer. |
| B1-125 | DomainStatsCsv.kt:99 | `escape` only RFC4180-quotes commas/quotes/newlines, so attacker-influenced `domain`/`app` values starting with `=`/`+`/`-`/`@` are exported as live spreadsheet formulas. |
| B1-148 | ResourceArbiter.kt:90 | `diagnostics()` prints `limits.limits.maxConnections` instead of the enforced `min(forcedMaxConnections, maxConnections)`, misleading the "分类配额已满" rejection log at TcpStateMachine.kt:2633. |
| B1-153 | ResourceLimits.kt:97 | `apply()` (:93) and `applyQuotas()` (:98) both do unsynchronized volatile `state` read-modify-write; UI `ResourceProfileViewModel:172` and `VpnController.autoOptimize:1895` can interleave and lose tie |
| B1-38 | ResourceLimits.kt:105 | `summary()` reads volatile `state` three times, so a concurrent `apply()` can mix tier/limits/targetPss from different snapshots (same in `snapshotText()` line 102). |
| B1-154 | SessionTeardown.kt:29 | `disconnect` (:930) and `forceReset` (:1100) both call `runSessionTeardown` with no guard, and `SshVpnService.forceDisconnect:1037-1045` explicitly tears down WITHOUT the mutex when it is busy — chain |
| B1-46 | Socks5ProxyServer.kt:838 | `String(bytes)` decodes SOCKS5 domain bytes with the platform default charset rather than an explicit US_ASCII/UTF-8. |
| B1-159 | Socks5ProxyServer.kt:1453 | Handshake/AuthMethods timeout uses `elapsed = now - lastActivity` (:1450) refreshed on every read (:585) with no absolute `openedAt` cap — a local app dripping 1B/<3s holds a `MAX_CONNECTIONS` slot in |
| B1-42 | SshIoDispatcher.kt:70 | `callerRunsCount.incrementAndGet()` runs before `if (!pool.isShutdown)`, so tasks discarded after shutdown are counted as "饱和回执" while the comment at line 69 claims no tasks are dropped. |
| B1-163 | StageHealthEvaluator.kt:71 | `null` verdict is a no-op leaving `consecutiveFailures`; two isolated failures separated by idle windows reach the threshold, contradicting KDoc "连续 failThreshold 个失败窗口才降级". |
| B1-164 | StageHealthEvaluator.kt:98 | FAIL needs `delivered == errors`, but `DnsInterceptor:1368` increments errors before enqueue while `onDnsDelivered` fires only on successful TUN write (`VpnController:1508`) — a failed error response  |
| B1-162 | StatsListOps.kt:53 | A second identical `REMOVE` finds no `//d^` and appends `@@//d^` (:57), contradicting `StatsListApplier:34` "同一批应用两次结果相同" and the class KDoc idempotency claim. |
| B1-48 | StatsSuggestionStore.kt:77 | `toggle` returns false both for an empty normalized domain and for "cancelled", while `DomainStatsViewModel` pre-normalizes; the boolean conflates three outcomes. |
| B1-53 | TunWriter.kt:137 | enqueue deadline uses `System.currentTimeMillis()`, so wall-clock jumps stretch/skip the 10s bound; a monotonic `nanoTime()` is required. |
| B1-172 | TuningAdvisor.kt:69 | `peak = maxOf` over per-uid `AppUsageStore.peakConns` is compared against the global `maxConnections`; 4 apps×30 under cap 96 gives peak 30 ≤ 38.4 → false "建议调小" and possible BULK→DAY downgrade. |
| B1-60 | UdpRelay.kt:164 | exception path calls `stats.addError()` then returns false; PacketProcessor.kt:143/181-183 turns that into `dropUnhandled()` → a second `stats.addError()` for the same packet. |

### 观测 / 统计（3 条）

| ID | 位置 | 问题摘要 |
|---|---|---|
| B2-30 | AppMetrics.kt:66 | `containsKey` + `size` + `merge` is a non-atomic check-then-act on ConcurrentHashMap, so concurrent new keys can exceed MAX_KEYS=64 (a soft diagnostic bound). |
| B2-84 | AppMetrics.kt:88 | summaryOnce sets summaryEmitted=true even when summary() returns "", so an early empty call (e.g. VpnController:908/2320) permanently suppresses the session's later genuine summary, unlike the callers |
| B2-27 | StrictModeReporter.kt:81 | `drain()` swaps the three counters and `firstFrame` in separate atomics (81-85), so a concurrent violation can split its count and frame across lines, and the frame carries no Kind. |


## 第二批 CONFIRMED 的独立复核（2026-12-05）

对第二批 29 条 CONFIRMED 逐条重新读码复核（不依赖上一轮子代理结论），**29 条全部成立**，未发现需要改判为误报的项。逐条证据见下表；其中 3 条影响面收窄：

- `JschSshClient.kt:1321`（ID66）：`catch (Exception)` 确实吞掉 `awaitOrCancel` 超时时对 `readFramed.delay` 的 `CancellationException`；但超时值已被 `awaitOrCancel` 判为 null，返回值会被丢弃，实际影响是**误导性的 WARNING 日志与错误归因**，不是把错误结果返回给调用方。
- `AesGcmCipher.kt:19`（ID0）：只有当用户密码**字面量以 `enc:v1:` 开头**才触发，属真实但极窄的边界；建议转义，优先级低。
- `ServerRepository.kt:133`（ID113）：`SshInjectorApplication` 外层有 try/catch，所以不是进程崩溃，而是**本次启动剩余明文行永久不迁移**（下次启动重试）；`legacy.size` 仍虚报已迁移数量。

| ID | 位置 | 独立复核要点 |
|---|---|---|
| 0 | `AesGcmCipher.kt:19` | `encrypt` 的 `isEncrypted` 短路无法区分真密文与以 `enc:v1:` 开头的明文；后续 `decrypt` base64 失败返回 null，凭证被静默吞掉。 |
| 1 | `SshInjectorApplication.kt:35` | 返回 `legacy.size`（候选数），忽略 CAS 更新结果，日志可虚报迁移成功。 |
| 20 / 21 / 22 | `SshKeyManager.kt:700/519/385` | 时间戳注释导致同 key 每次缓存失效都变；file 算法路径不写 `algorithmCache` 每次重解密；size guard 在 `doFinal` 之后无法限制解密分配。 |
| 27 / 30 | `StrictModeReporter.kt:81`、`AppMetrics.kt:66` | `drain()` 分步 swap 导致计数与首帧错配；`MAX_KEYS` 是 check-then-act，软上限可被并发突破。 |
| 33 / 34 | `DomainIpResolver.kt:60`、`StatsListApplier.kt:49` | 本地腿 trim 尾部点、远端腿拒绝，导致 `example.com.` 误报"域名不合法"；`restore` 无条件声明 ad 规则被触动，触发无谓 matcher 重编译。 |
| 41 | `SshVpnService.kt:275` | `exitIpFetchAttempts` 普通 var，healthJob 与 eventProbeJob 并发 RMW，会话上限可被突破。 |
| 48 | `AndroidKeyStoreIdentity.kt:178` | 只剥一个前导零，`trimmed.size > targetSize` 时 `offset` 为负，`arraycopy` 抛异常。 |
| 64 | `JschSshClient.kt:246` | `findHostLine` 用 `readText()` 不持 `lock`，而 `saveHostKey`/`removeHostKey` 持锁 truncate+rewrite；3 会话并行 KEX 可读到半写文件或抛 IOException 进入 KEX。 |
| 66 | `JschSshClient.kt:1321` | `catch (Exception)` 吞掉取消（见上方影响面收窄）。 |
| 68 | `ConnectFailureState.kt:16` | 早失败路径绕过 `connect()` 的会话字段清零，`exitIp`/`error` 可残留到终态 Failed 帧。 |
| 72 | `SshKeyManager.kt:173` | 导入私钥只查磁盘文件，不查 Keystore/.pub，同 alias 会遮蔽已生成密钥。 |
| 84 | `AppMetrics.kt:88` | `summaryOnce()` 在空摘要时也置 `summaryEmitted=true`，早调用会永久吞掉本会话后续真实故障汇总。 |
| 86 / 112 | `ProxyExitRepository.kt:59/89` | `runCatching` 吞 `CancellationException`；`rename` 全行 `@Update` 覆盖并发 `setEnabled`/优先级（lost update）。 |
| 91 | `ServerRepository.kt:195` | 分块 insert/delete 各自成事务，>500 应用产生多次白名单 invalidation 与 TUN 重建。 |
| 94 / 115 | `SshVpnService.kt:583/706` | `pendingSwitch` 生产/消费未同锁（晚到的切换请求丢失）；`rebuildVpnInterfaceInternal` 的 `catch (Exception)` 吞取消，且 `updateDnsMode()` 挂起点夹在关旧 fd 与装新 fd 之间。 |
| 98 | `VpnController.kt:1061` | `updateDnsMode()` 把 excludedRoutes 重置为 base；SYSTEM 模式 connect 时加的 DNS 主机路由丢失，而 `isSystemDnsQuery` 仍为 true、`bypassVpn` 变 false，DNS 不再走 protected socket。 |
| 106 | `JschSshClient.kt:1466` | `createSession` 为非挂起阻塞调用，期间若 `disconnect()` 已排空池，恢复后仍 `pool.add(newPooled)` 且无 `isConnectedFlag` 复查 → 已断开状态残留活会话/读线程。 |
| 107 | `JschSshClient.kt:1684` | `channel.connect` 失败只 decrement 后 rethrow，无 `channel.disconnect()`；同文件 `runDnsLookup` 的 finally 明确注释这种残留是泄漏。 |
| 110 | `SshKeyManager.kt:347` | `getOrCreateImportWrapperKey()` 无同步 containsAlias→generate，UI 导入与 SSH 线程加载并发会覆盖 Keystore wrapper key，已导入密钥永久不可解。 |
| 113 / 114 | `ServerRepository.kt:133/85` | 迁移循环无逐行 try/catch，一行失败中断剩余行；`mergeForEdit` 从陈旧实体拷贝指纹 + 全行 UPDATE，可回退并发 TOFU 写入的指纹。 |
| 116 / 117 | `VpnController.kt:577/774` | 会话开始未重置 `consecutiveReadFailures`/`watchdogTightened`；`++tunGeneration` 在 launch lambda 内求值，rebuild 与旧 packetLoop 可并发共享 `readBuffer`。 |

第三批（UI + 剩余 data，72 文件）扫描已启动，结果待回填。


## 第三批全量核实（UI + 剩余 data，72 文件 / 287 条）

`ocr scan` 耗时 31分26秒 / 6.72M tokens；期间有 6 次工具读文件失败（部分路径是模型臆造，如 `AppUsageEntity.kt`、`AppNavGraph.kt`、`SimpleRoutingPolicyCodec.kt`）。核实阶段**首先检查文件是否存在**，臆造路径一律判为 FALSE_POSITIVE。

| 批次 | CONFIRMED | NEEDS_VERIFY | FALSE_POSITIVE | 合计 |
|---|---|---|---|---|
| 第三批（287 条） | 198 | 21 | 68 | 287 |

### 第三批 CONFIRMED（全部保留，含非功能性问题）

| ID | OCR 类别 | 位置 | 结论 | 依据 |
|---|---|---|---|---|
| B3-5 | bug | DomainListManager.kt:165 | CONFIRMED | shouldRefresh() only reads settings.getDomainListLastUpdate() and ignores the current state; loadFromDisk() deletes a checksum-mismatched cache and sets BUILTIN with updatedAt=null (line 131) but leaves the old timestamp |
| B3-24 | bug | MainActivity.kt:92 | CONFIRMED | `var iconOffset by remember { mutableStateOf(Offset(0f,0f)) }` uses plain remember with no Saver, so the user-dragged nav-icon position resets on rotation/process death (user-visible state loss). |
| B3-32 | bug | KeyAddScreen.kt:52 | CONFIRMED | showGenerateDialog/showImportDialog/generateAlgorithm/importedKey/importIsPublic are plain remember, so rotation recreates the composition and drops an open dialog and typed key material (user-visible data loss). |
| B3-37 | bug | DashboardScreen.kt:770 | CONFIRMED | copyPublicKey() failure has no else branch, so a failed clipboard copy yields zero feedback; concrete UX bug. |
| B3-38 | maintainability | DashboardScreen.kt:182 | CONFIRMED | columnMode/showServerMenu/showAddChoice/showDnsDialog/pendingDelete use plain remember, so rotation resets the tab, collapses panels and drops pending dialogs (user-visible state loss). |
| B3-39 | style | DashboardScreen.kt:999 | CONFIRMED | the MoreVert IconButton opens ServerContextMenu (onMenuClick -> onServerLongClick -> showServerMenu, lines 320/688/336) but its contentDescription says dashboard_edit_server, misleading screen-reader users. |
| B3-41 | bug | MultiExitRulesScreen.kt:474 | CONFIRMED | result.error from RoutingProbe.parse (RoutingProbe.kt:44 "请输入域名、IP 或 app:包名") is rendered directly, bypassing the stringResource resolution used everywhere else in the screen; non-Chinese users see untranslated text. |
| B3-42 | maintainability | MultiExitScreen.kt:73 | CONFIRMED | state.loading (defined/default-true in MultiExitViewModel.kt:54, cleared at :144) is never read in the screen, so the first frame renders default enabled=false/empty-exits and lets users toggle wrong values before config |
| B3-45 | bug | MultiExitRulesViewModel.kt:290 | CONFIRMED | on !result.changed the state keeps its old savedText, so dirty (text != savedText, line 76) stays true and Save remains enabled after a no-op save; routingRuleEditor.replaceText returns changed=false exactly when DataSto |
| B3-46 | bug | MultiExitRulesViewModel.kt:329 | CONFIRMED | mutableState.value is read twice to build the RoutingTable, so a concurrent state update between reads can pair text from one snapshot with knownExits from another. |
| B3-48 | documentation | MultiExitRulesViewModel.kt:55 | CONFIRMED | KDoc about unknown exits is attached above `tooManyRules` (56) while `unresolvedExits` (54) is left undocumented; the comment clearly belongs to the latter. |
| B3-49 | bug | ServerListScreen.kt:236 | CONFIRMED | `viewModel.toggleDefault(server.id)` fires a coroutine with no result/error callback (ServerListViewModel.kt:66-75) yet the Toast is shown unconditionally from the pre-click `server.isActive`. |
| B3-50 | maintainability | ServerFormValidator.kt:40 | CONFIRMED | `nameError` only checks `isBlank()`/length (40-42), no trim or ILLEGAL_CHARS (37); edit screen passes raw name (ServerEditScreen.kt:195) and repo stores it as-is (ServerRepository.kt:103), unlike wizard's `.trim()` (Serv |
| B3-52 | performance | ServerEditScreen.kt:320 | CONFIRMED | `onToggleDropdown` calls `viewModel.refreshKeys()` → `keyManager.listKeyAliases()` doing synchronous `KeyStore.aliases()` + `listFiles()` (SshKeyManager.kt:581-599) on the main thread, redundant with the call at line 141 |
| B3-53 | style | ServerEditScreen.kt:469 | CONFIRMED | Placeholders `"1500"` (470) and `"30"` (486) are hardcoded while sibling placeholders use `stringResource`. |
| B3-54 | maintainability | ServerWizardScreen.kt:204 | CONFIRMED | `isDone` and `isCurrent` both select `colorScheme.primary`, making the first branch redundant (steps remain distinguishable via the Check icon at 220 and title color at 239-244). |
| B3-55 | performance | ServerWizardScreen.kt:194 | CONFIRMED | `steps = listOf(...)` is allocated on every recomposition, and `stepTitleRes`/`stepLabelRes` (524-542) are `@Composable` despite calling no composables. |
| B3-56 | maintainability | ServerWizardScreen.kt:403 | CONFIRMED | `?: Int.MAX_VALUE` silently maps a null step to "not started"; benign today only because the VM nulls it exactly when switching to RESULT (ServerWizardViewModel.kt:231-233). |
| B3-57 | bug | AdBlockSettingsScreen.kt:74 | CONFIRMED | `visibleCount` counts only `_rulesText` (VM:40-43) while the denominator adds `countVisibleRules(remoteText)` (75), so the "filtered/total" text at line 109 can show impossible numbers under an active query. |
| B3-58 | maintainability | AdBlockSettingsScreen.kt:312 | CONFIRMED | `countVisibleRules` reimplements the ViewModel's `isComment`/`countRules` skip rules (AdBlockSettingsViewModel.kt:137-163), so the two counts can diverge when one changes. |
| B3-59 | maintainability | ServerWizardViewModel.kt:113 | CONFIRMED | `toLoginCredentials()` has no callers (grep finds only its declaration) and bypasses `submitServerInfo` validation (143-170). |
| B3-60 | maintainability | ServerWizardViewModel.kt:87 | CONFIRMED | Public `saved` StateFlow has no consumer; only `_saved` is read internally (138/258/286). |
| B3-61 | maintainability | ServerWizardViewModel.kt:211 | CONFIRMED | Raw Chinese strings embedding `e.message` at 211 and 242 bypass the `onInvalid(resId)` convention used at 153-184 and are not localizable. |
| B3-62 | maintainability | AdBlockSettingsViewModel.kt:69 | CONFIRMED | A second `adBlockManager.state.collect` duplicates the existing shared subscription created via `stateIn(..., Eagerly, ...)` at 62-63. |
| B3-63 | maintainability | AppUidLabels.kt:39 | CONFIRMED | `pm.getApplicationInfo(pkg, 0)` uses the overload deprecated in API 33, and minSdk=33 (app/build.gradle.kts:41) means the deprecated path always runs. |
| B3-64 | bug | AppUidLabels.kt:42 | CONFIRMED | Positive labels are cached forever in the @Singleton `cache` (line 28) with no package-change broadcast or TTL, so reinstalls/uid reuse keep showing stale names. |
| B3-65 | performance | DomainListSettingsViewModel.kt:27 | CONFIRMED | `SharingStarted.Eagerly` keeps the DataStore flow collected for the whole ViewModel lifetime, including while the destination sits in the back stack. |
| B3-66 | bug | DomainListSettingsScreen.kt:214 | CONFIRMED | In the Error branch both StatusRows use label `R.string.domain_list_status` (209, 215), so raw `s.message` is rendered under a misleading "列表状态" label. |
| B3-67 | bug | DomainListSettingsScreen.kt:139 | CONFIRMED | Reset TextButton lacks `guard { }` (save uses it at 125, update at 222) and sets `urlInput` to the default before the write is confirmed. |
| B3-68 | maintainability | DomainStatsView.kt:39 | CONFIRMED | DOMAIN sort uses case-sensitive `sortedBy { it.domain }` while search at line 26 uses `ignoreCase = true`. |
| B3-69 | bug | DomainStatsScreen.kt:784 | CONFIRMED | `clipboard?.setPrimaryClip(...)` uses a safe call but `Toast(...copiedLabel...).show()` at 787 runs regardless of a null clipboard or failed copy. |
| B3-70 | bug | DomainStatsScreen.kt:803 | CONFIRMED | Rows are keyed by raw `it.domain` (377) while the suggestion card uses literal `"routing-suggestions"` (369, 803); single-label hostnames are supported (DomainStatsViewModel.kt:282), so that domain would collide in LazyC |
| B3-71 | maintainability | DomainStatsScreen.kt:707 | CONFIRMED | Detail labels `"IP"`/`"IP2"` (707-708) and fallback `"uid $it"` (688) are hardcoded unlike other labels in the file. |
| B3-72 | bug | DomainStatsScreen.kt:721 | CONFIRMED | `resolving` is `state.resolving == row.domain` (385), so other rows stay enabled, while `resolveRealIp` returns silently when any lookup is in flight (DomainStatsViewModel.kt:428). |
| B3-73 | performance | HelpScreen.kt:91 | CONFIRMED | `items` (75-90) and `resolved` are rebuilt on every recomposition (including each search keystroke) instead of being hoisted/mapped once. |
| B3-74 | other | HelpScreen.kt:171 | CONFIRMED | The clickable Column has no `onClickLabel`/semantics and the arrow has `contentDescription = null` (193) with no expanded-state description, leaving TalkBack an unlabeled stateless control. |
| B3-75 | performance | LogViewModel.kt:126 | CONFIRMED | Each log line does `list + LogEntry` then `takeLast(cap)` (cap up to 2000), causing an O(n) copy and full StateFlow list re-emission per line. |
| B3-76 | bug | LogViewModel.kt:241 | CONFIRMED | `Result.success(fileName)` returns the requested name even when MediaStore auto-renames the Downloads file (e.g. `name (1).txt`). |
| B3-78 | bug | DomainStatsViewModel.kt:542 | CONFIRMED | `publishRows` runs on Dispatchers.Default from independent coroutines (227, 347, 353, 358, 447), each snapshotting `_state` then writing a full copy, so an older job can overwrite newer rows/totals. |
| B3-79 | maintainability | LogScreen.kt:100 | CONFIRMED | `showDebug` is only set true together with `filter = DEBUG` (240) and reset false when filter is cleared (231), so its clause never changes filtering. |
| B3-80 | maintainability | LogScreen.kt:185 | CONFIRMED | `msgExportTemplate.replace("%1\$s", it)` (112, 186) substitutes the placeholder manually instead of `getString(resId, arg)`, defeating locale reordering and lint format checks. |
| B3-81 | bug | LogScreen.kt:141 | CONFIRMED | `consumeRoutingMessage()` runs only after `showSnackbar` returns, and the effect is keyed on `routingMessage` (132), so recreation during the Long snackbar replays the stale result/undo. |
| B3-83 | performance | ResourceProfileScreen.kt:172 | CONFIRMED | `state.recommendations.firstOrNull { it.uid == summary.uid }` scans the full list per usage row on every recomposition. |
| B3-84 | performance | ResourceProfileScreen.kt:446 | CONFIRMED | `apps.filter` is recomputed every recomposition and `packageName.contains(query)` is case-sensitive while the label check uses `ignoreCase = true`. |
| B3-85 | documentation | ResourceProfileScreen.kt:170 | CONFIRMED | `"uid ${summary.uid}"` at 170 and `"uid ${app.uid}"` at 478 are hardcoded instead of a string resource like other labels on the screen. |
| B3-86 | maintainability | ResourceProfileScreen.kt:326 | CONFIRMED | UI compares `limit.source == "AUTO"` inline although the producer uses `AppLimitEntity.SOURCE_AUTO` (VpnController.kt:1913), so a value/casing change silently drops the badge. |
| B3-87 | performance | ResourceProfileScreen.kt:558 | CONFIRMED | `ResourceTier.entries.map { it.name }` is rebuilt for every argument of every signal on every recomposition instead of being hoisted. |
| B3-88 | maintainability | ResourceProfileScreen.kt:195 | CONFIRMED | Literal range `32..176` duplicates `ResourceProfileViewModel.CUSTOM_MIN` (32, line 464) and `SshIoDispatcher.MAX_THREADS` (176, line 84), which the VM clamps to (line 136). |
| B3-89 | maintainability | InstalledApp.kt:14 | CONFIRMED | `uid` defaults to a bare `-1` repeated in KDoc (12) instead of a named constant (`Process.INVALID_UID`), leaving the sentinel implicit. |
| B3-90 | maintainability | SuggestionReviewScreen.kt:67 | CONFIRMED | `collectAsState()` is not lifecycle-aware, so a transient `appliedCount` can be observed and Snackbar-consumed while the destination is stopped in the back stack. |
| B3-91 | style | SuggestionReviewScreen.kt:211 | CONFIRMED | Separator/order are hardcoded via `directionLabel(...) + " · " + targetLabel(...)` (211) and `base + stringResource(...)` (255) instead of one format resource. |
| B3-92 | maintainability | SuggestionReviewScreen.kt:252 | CONFIRMED | Byte formatting is borrowed from `MainViewModel.formatBytes`, coupling this screen to an unrelated ViewModel instead of a shared util. |
| B3-93 | maintainability | SuggestionReviewScreen.kt:170 | CONFIRMED | LazyColumn key is manually `it.domain + "/" + it.target.name` while `Suggestion.key` (StatsSuggestionStore.kt:47) is the canonical dedup/selection key. |
| B3-94 | bug | SuggestionReviewViewModel.kt:103 | CONFIRMED | `undoToken` is assigned only on normal return from `applier.apply`, but apply writes state at StatsListApplier.kt:40 before `reload()` at 41, so a reload exception leaves changed lists with no undo token. |
| B3-95 | maintainability | ExtendedColors.kt:23 | CONFIRMED | `dnsDomainSplit` (28, 39) is exactly `statusWarning` (23, 34) in both palettes with no comment marking the duplication intentional. |
| B3-106 | bug | RemoteListFetcher.kt:20 | CONFIRMED | settings save the adblock/domain URL with no scheme validation (AdBlockSettingsViewModel.kt:110-113), so a file:/ftp: URL throws ClassCastException which bypasses AdBlockManager's IOException→cache fallback and leaves Er |
| B3-107 | bug | DomainListManager.kt:96 | CONFIRMED | applyOverlay writes overlayAdded then overlayRemoved as separate @Volatile fields while matches() reads them separately (:86-87), so a concurrent lookup can combine new added with stale removed and route a domain wrongly |
| B3-108 | bug | DomainListManager.kt:150 | CONFIRMED | listFile().writeText and writeChecksum are non-atomic and update() is unguarded (VpnController.kt:711, DomainListSettingsViewModel.kt:30), so a crash/interleave leaves a checksum mismatch and loadFromDisk() deletes the c |
| B3-109 | bug | AdBlockManager.kt:136 | CONFIRMED | CancellationException is an Exception, so refreshNow()'s viewModelScope cancellation is caught here and turned into Error instead of propagating, breaking structured concurrency. |
| B3-110 | bug | AdBlockManager.kt:138 | CONFIRMED | the generic content-error branch sets Error without calling fallbackToCached() (unlike the IOException branch at :131), so currentRules() returns null, VpnController drops to the builtin list, and refreshOnce() skips ref |
| B3-111 | bug | AdBlockManager.kt:127 | CONFIRMED | content and checksum are written in two steps with no Mutex while update() is called concurrently by the periodic loop (:62-73) and UI refreshNow/saveRemoteUrlAndRefresh (:110,:135), so an interleaved second call can als |
| B3-112 | performance | AdBlockManager.kt:103 | CONFIRMED | verifyChecksum(file.readText()) and the returned file.readText() are two separate disk reads (also duplicated in fallbackToCached :145), doubling I/O and allowing a concurrent write between reads to return unverified con |
| B3-120 | documentation | AppUsageEntities.kt:28 | CONFIRMED | AppUsageStore.flush always passes pkg=null (AppUsageStore.kt:160), so the column is always NULL and aggregate's firstNotNullOfOrNull { it.pkg } (:313) can never resolve a package name. |
| B3-121 | bug | SettingsDataStore.kt:162 | CONFIRMED | setDomainListUrl stores a blank trimmed string (DomainListSettingsScreen.kt:126-128) and the flow only falls back when the key is absent, so fetch("") fails every refresh until the user resets it. |
| B3-126 | bug | ServerProvisioningUtils.kt:24 | CONFIRMED | isLetterOrDigit() accepts Unicode letters/digits and '=' in any position, so malformed base64 passes validation and is written to authorized_keys (ServerProvisioner.kt:141), causing later auth failure. |
| B3-127 | bug | ServerProvisioner.kt:159 | CONFIRMED | exec() prepends sudoPrefix to the whole command but sudo binds only to `id sshproxy`, so the grep on /etc/ssh/sshd_config and test -f run unprivileged and a correctly provisioned server can fail Step.VERIFY. |
| B3-129 | bug | ServerProvisioner.kt:61 | CONFIRMED | the broad catch swallows the CancellationException thrown by awaitClose's job.cancel() (:75-76), logging a bogus "provision failed" and emitting Finished(Failed) instead of cancelling cooperatively. |
| B3-130 | bug | ServerProvisioner.kt:141 | CONFIRMED | the `cat > $pubKeyPath` exec result is discarded, so an upload failure proceeds to run the script and surfaces a misleading EXECUTE_SCRIPT error instead of UPLOAD_PUBKEY. |
| B3-134 | bug | GateAction.kt:35 | CONFIRMED | BIOMETRIC_STRONG(15)/BIOMETRIC_WEAK(255)==BIOMETRIC_WEAK by Android definition, so canAuthenticate SUCCESS on weak-only devices yields PROMPT while BiometricAuth.kt:78 and SshKeyManager require STRONG, blocking the user. |
| B3-137 | bug | MainActivity.kt:115 | CONFIRMED | screenBounds starts IntSize.Zero, so the first layout computes coerceIn(+buttonSizePx, 0) with min>max and throws IllegalArgumentException before onSizeChanged can set real bounds. |
| B3-138 | bug | MainActivity.kt:112 | CONFIRMED | the clamp ignores the 16dp/24dp padding (so the icon can be dragged off-screen) and never re-clamps stored iconOffset when screenBounds shrinks on rotation/resize. |
| B3-139 | bug | MainActivity.kt:164 | CONFIRMED | the outer tap pointerInput can still deliver onClick after a short drag consumed by the inner node, and raw pointer input exposes no Role.Button semantics so TalkBack cannot activate the only nav control. |
| B3-140 | bug | MainActivity.kt:144 | CONFIRMED | navigate("settings") lacks launchSingleTop while the dashboard branch (:141) has it, so tapping the icon from a deep settings stack pushes a duplicate settings destination with double-back behavior. |
| B3-142 | bug | DnsModeDialog.kt:62 | CONFIRMED | plain clickable plus a Check icon with contentDescription=null exposes no selected state or Role.RadioButton, so TalkBack cannot tell which DNS mode is active. |
| B3-144 | performance | FieldHints.kt:16 | CONFIRMED | `hiltViewModel()` resolves to each NavBackStackEntry, so the ~9 screens calling `rememberFieldHintsEnabled()` each get their own Eagerly `stateIn` DataStore collector (HintSettingsViewModel.kt:20-21). |
| B3-146 | bug | FloatingNavIcon.kt:52 | CONFIRMED | Debounce uses `System.currentTimeMillis()` wall clock, which jumps with NTP/manual clock changes; monotonic `elapsedRealtime()` with a -1 sentinel is required. |
| B3-147 | bug | SettingsStatusRow.kt:35 | CONFIRMED | Two Texts with `SpaceBetween`+fixed Spacer and no `maxLines`/`overflow`; raw `s.message` is passed as value in DomainListSettingsScreen.kt:214-217, so long errors clip/overflow. |
| B3-148 | performance | SettingsStatusRow.kt:46 | CONFIRMED | A new `SimpleDateFormat` is allocated on every call, including per row per recomposition in DomainStatsScreen.kt:670,717,718. |
| B3-149 | bug | LocaleManager.kt:34 | CONFIRMED | For LANGUAGE_SYSTEM it calls `config.setLocale(Locale.getDefault())`, which collapses the system LocaleList to one locale and uses the JVM default; applied at SshInjectorApplication.kt:27, losing secondary-locale fallbac |
| B3-152 | bug | KeyManagerScreen.kt:441 | CONFIRMED | `viewModel.deleteKey()` returns Unit with no result (KeyManagerViewModel.kt:124-127) yet `key_deleted` snackbar is unconditional; `SshKeyManager.deleteKey` ignores File.delete() results and can throw KeyStoreException on |
| B3-154 | bug | KeyManagerViewModel.kt:46 | CONFIRMED | replay=0 + `tryEmit` on a suspended snackbar collector (KeyAddScreen.kt:60-62) drops the second back-to-back error; a single early event is buffered but further ones are lost. |
| B3-155 | bug | KeyAddScreen.kt:64 | CONFIRMED | `_success` is a replay-less SharedFlow emitted from viewModelScope (VM:50,86,102,117) while the collector lives only in composition, so a teardown/rebuild in the gap loses the navigation signal after the key is created. |
| B3-156 | security | KeyAddScreen.kt:55 | CONFIRMED | Raw pasted PEM is held in a plain `remember` state, only written at lines 196-197 and never cleared, so private-key plaintext lingers after import or dialog dismissal. |
| B3-157 | performance | DashboardScreen.kt:881 | CONFIRMED | `rememberInfiniteTransition`+`infiniteRepeatable` is composed for every `ServerListItem` even when `isTransitioning=false` (target 1f→1f), so idle rows keep requesting animation frames forever. |
| B3-158 | bug | DashboardScreen.kt:1144 | CONFIRMED | `Color.White` foreground sits on `dnsLocalDirect` (#9E9E9E/#BDBDBD) and `dnsWhitelist` (#00BCD4/#4DD0E1) from ExtendedColors.kt:26-38, ~1.7-2.8:1 contrast, far below 4.5:1. |
| B3-160 | bug | MultiExitViewModel.kt:123 | CONFIRMED | The combined Room/DataStore flow is collected with no `.catch`; any upstream error terminates the collector while `loading` starts true (line 54) and is cleared only in `buildState`, leaving permanent loading. |
| B3-161 | bug | MultiExitViewModel.kt:194 | CONFIRMED | The cap is checked against published state before `viewModelScope.launch`, and `ProxyExitRepository.create` (lines 50-72) enforces no limit, so two quick taps can insert a 5th/6th exit. |
| B3-162 | bug | MultiExitViewModel.kt:288 | CONFIRMED | `text.contains("constraint", ignoreCase=true)` also matches FOREIGN KEY/NOT NULL failures, contradicting its own KDoc (lines 282-284) and reporting "name taken" for unrelated errors. |
| B3-163 | bug | MultiExitViewModel.kt:173 | CONFIRMED | `setEnabled`/`setFailoverEnabled` launch DataStore writes plus `routingTableStore.refresh()` with no try/catch (unlike `rewriteRules` at 269-277), so an IO failure escapes viewModelScope and crashes. |
| B3-164 | bug | MultiExitRulesScreen.kt:257 | CONFIRMED | `onTextChange = viewModel::updateText` and `applyImportedText` (line 153) never clear screen-local `testResult` (line 86), so a stale test evaluation persists after edits/mode switches. |
| B3-165 | bug | MultiExitRulesScreen.kt:130 | CONFIRMED | `runCatching{...}.isSuccess` in the composition-scoped launch swallows CancellationException and still shows an "export failed" Toast; the import launcher (line 148) uses the same pattern. |
| B3-166 | bug | MultiExitScreen.kt:415 | CONFIRMED | `nameOk = ExitId.isValid(name) && name != current` also drives `isError`, so opening rename with an unchanged valid name immediately shows the red "invalid" state. |
| B3-167 | bug | MultiExitScreen.kt:97 | CONFIRMED | `clearMessage()` runs only after suspending `showSnackbar`; cancellation leaves `state.message` set, so the stale snackbar re-shows on re-entry. |
| B3-168 | bug | MultiExitScreen.kt:469 | CONFIRMED | `serverId` is initialized once from `servers.firstOrNull()` with no revalidation when servers arrive later; confirm stays disabled (`serverId != 0L`) with a "—" label. |
| B3-169 | bug | MultiExitScreen.kt:386 | CONFIRMED | Rename/delete buttons are always enabled even with `row.runtime.activeConnections>0`; `renameExit` (VM:208-230) never calls `onExitDisabled` while runtime is keyed by exit name (VM:157), orphaning the running pool. |
| B3-170 | bug | ServerEditViewModel.kt:38 | CONFIRMED | replay=0 `tryEmit` flows drop back-to-back `_error`/`_message` events when the snackbar collector is suspended in `LaunchedEffect` (ServerEditScreen.kt:128-138). |
| B3-171 | bug | ServerEditViewModel.kt:58 | CONFIRMED | DataStore `mtu/keepAlive/enableIPv6` combine is collected with no `.catch`; a read/corruption IOException escapes viewModelScope and permanently kills the global-override collector. |
| B3-174 | bug | ServerEditViewModel.kt:156 | CONFIRMED | `delete()` launches `serverDeleter.delete()` with no try/catch (unlike `save()` at 136-145); a Room/keystore failure crashes and `onDone()` never fires. |
| B3-175 | bug | ServerEditViewModel.kt:108 | CONFIRMED | Blocking Keystore `generateKeyPair` (biometric possible) runs on viewModelScope's Main dispatcher and the alias from `System.currentTimeMillis()` collides for same-millisecond generations. |
| B3-176 | bug | MultiExitRulesViewModel.kt:125 | CONFIRMED | Whole-state `mutableState.value = recompute(...)` can overwrite fresher `exits/knownExits` already written by the `allExitsFlow` collector (lines 131-147, which correctly uses `update`). |
| B3-177 | bug | ServerListScreen.kt:147 | CONFIRMED | `servers` starts as `emptyList()` with no loading flag in ServerListViewModel (line 36), so the first frame renders the "no servers" empty state before Room emits. |
| B3-178 | bug | ServerListScreen.kt:86 | CONFIRMED | Effect clears `connectingServerId` whenever `server.isActive==true`, but `isActive` is the default-server flag (ServerListViewModel.kt:102-107), so connecting to the default server loses its spinner immediately; duplicat |
| B3-179 | bug | ServerFormValidator.kt:51 | CONFIRMED | `isValidIpv6` strips `%zone` before `getByName`, so `fe80::1%wlan0` passes, and `getByName("[::1]")` is also accepted (JDK17 test returns Inet6Address), so both non-canonical forms are persisted verbatim. |
| B3-181 | performance | ServerEditScreen.kt:124 | CONFIRMED | LaunchedEffect keyed on host/port calls `refreshStoredFingerprint` synchronously on Compose Main, reaching `knownHostsFile.readText()` via `KnownHostsManager.getStoredFingerprint` (JschSshClient.kt:219-225); every keystr |
| B3-182 | bug | ServerEditScreen.kt:84 | CONFIRMED | Form fields use plain `remember` (not `rememberSaveable`) and `LaunchedEffect(serverId)` (lines 107-121) rewrites them from the DB after recreation, silently discarding unsaved edits. |
| B3-183 | bug | ServerEditScreen.kt:206 | CONFIRMED | Save never clears the fingerprint on host/port change; `mergeForEdit` explicitly carries `hostKeyFingerprint` over (ServerRepository.kt:95-96,102-117), so the new host is validated with the old key (CHANGED). |
| B3-184 | bug | ServerWizardScreen.kt:116 | CONFIRMED | Outer step Column has only `fillMaxSize`/padding, and `ServerInfoStep` (268-271)/`LoginCredentialsStep` (342-345) have no `verticalScroll` (only ProvisioningStep at 393), so Next/Start can be pushed off-screen with keybo |
| B3-185 | bug | ServerWizardScreen.kt:511 | CONFIRMED | `Tampered` branch renders only an error text with no retry button although `ServerWizardViewModel.retry()` handles Tampered (lines 121-123), leaving no escape except discarding the wizard. |
| B3-186 | bug | AdBlockSettingsScreen.kt:197 | CONFIRMED | Loading branch passes `settings_ad_block_refresh_now` ("立即刷新") as the status value; no `settings_ad_block_status_loading` string exists in values/strings.xml (only `_loaded`/`_failed`). |
| B3-187 | bug | AdBlockSettingsScreen.kt:53 | CONFIRMED | Draft uses plain `remember` (lost on rotation) and `LaunchedEffect(rules)` overwrites it when init `loadInitialRules()` emits (VM:67,84) and when `setRules` normalizes trailing newlines (VM:93-96). |
| B3-189 | bug | ServerListViewModel.kt:51 | CONFIRMED | `delete`/`setActive`/`toggleDefault` launch Room/Keystore work with no try/catch (unlike `connect` at 77-99), so exceptions crash the app without a retryable message. |
| B3-190 | bug | ServerListViewModel.kt:47 | CONFIRMED | `allServersFlow.collect` has no `.catch`; the flow maps `toDomain(credentialCrypto)` with Keystore decryption (ServerRepository.kt:38-43), so one bad row permanently kills the collector. |
| B3-191 | bug | ServerListViewModel.kt:68 | CONFIRMED | `toggleDefault` performs a non-atomic read of `getServerById` (which also decrypts the password) then writes; rapid taps see stale `isActive` so the toggle appears stuck. |
| B3-192 | performance | ServerWizardViewModel.kt:201 | CONFIRMED | viewModelScope.launch uses Dispatchers.Main.immediate yet line 208 calls blocking AndroidKeyStore generateKeyPair (plus biometricUnlock.first() at 207 and getPublicKey file I/O at 215) on the UI thread; the currentTimeMi |
| B3-193 | security | ServerWizardViewModel.kt:76 | CONFIRMED | _loginPassword is never cleared on success/save/onCleared, so the plaintext credential stays in a public StateFlow (collected by ServerWizardScreen:73) for the whole ViewModel lifetime. |
| B3-194 | maintainability | ServerWizardViewModel.kt:132 | CONFIRMED | discardProvisionAlias calls keyManager.deleteKey synchronously, which does keyStore.deleteEntry plus seven File.delete() calls (SshKeyManager.kt:538-553), from retry()/onCleared() on the main thread. |
| B3-196 | bug | AdBlockSettingsViewModel.kt:79 | CONFIRMED | catch (e: Exception) in loadInitialRules also swallows CancellationException, and any real read failure yields null → _rulesText empty, so a later setRules(empty) persists null and wipes saved rules. |
| B3-197 | documentation | AdBlockSettingsViewModel.kt:84 | CONFIRMED | KDoc promises assets/adblock.txt as editable starting point but loadInitialRules sets saved.orEmpty() (line 84) and resetToDefault only clears text (line 105); built-in rules are applied elsewhere as a silent base (line  |
| B3-199 | bug | AppUidLabels.kt:35 | CONFIRMED | getPackagesForUid(uid)?.firstOrNull() picks an arbitrary package for shared uids such as 1000 and permanently caches its label, contradicting the KDoc that shared uids degrade to `uid N` (singleOrNull would). |
| B3-200 | bug | DomainListSettingsViewModel.kt:32 | CONFIRMED | setDomainListUrl writes the raw value while SettingsDataStore.domainListUrl (line 164) falls back only when the key is null, so blank persists "" and DomainListManager.update() calls fetch("") (lines 142-143) and every r |
| B3-201 | bug | DomainListSettingsViewModel.kt:30 | CONFIRMED | updateList launches an unguarded coroutine per tap (button disable is recompose-based) so two taps run DomainListManager.update() concurrently with two network fetches, file writes and _state races; runCatching is redund |
| B3-202 | bug | DomainListSettingsScreen.kt:54 | CONFIRMED | `remember { mutableStateOf(domainListUrl) }` loses an unsaved draft on rotation/process death and LaunchedEffect(domainListUrl) restores the persisted value; rememberSaveable would preserve it. |
| B3-203 | bug | DomainListSettingsScreen.kt:125 | CONFIRMED | Save passes urlInput.trim() unconditionally (blank allowed) and only calls setDomainListUrl, with no http(s) validation and no refresh, so the status card keeps the previous source/rule count after a URL change. |
| B3-204 | bug | DomainStatsView.kt:35 | CONFIRMED | sortRows uses a single key with no tie-break while DomainStatsStore.snapshot() iterates ConcurrentHashMap values (line 217, unordered), so equal-key rows reshuffle on each periodic refresh. |
| B3-205 | performance | DomainStatsView.kt:24 | CONFIRMED | query.trim() is recomputed inside matchesFilter for every row (publishRows:543 filters up to 20000 rows), producing ~20k needless String allocations per refresh. |
| B3-206 | bug | DomainStatsScreen.kt:217 | CONFIRMED | export runs in composable-bound scope.launch and exportCsv's `catch (e: Exception)` (DomainStatsViewModel:525) swallows CancellationException on navigation away, showing MSG_EXPORT_FAILED even when the file was written,  |
| B3-207 | bug | HelpScreen.kt:101 | CONFIRMED | query and expanded use plain remember, so search text and the expanded card reset on rotation/theme change or process death, unlike the project's rememberSaveable pattern. |
| B3-208 | bug | HelpScreen.kt:107 | CONFIRMED | filtering checks only query.isBlank() and never trims before contains(), so a leading/trailing space from the soft keyboard makes every entry fail to match. |
| B3-209 | bug | LogViewModel.kt:242 | CONFIRMED | catch (e: Exception) converts CancellationException into Result.failure; the same pattern exists in DomainStatsViewModel.resolveRealIp/exportCsv and SuggestionReviewViewModel.applySelected/undo while sibling entry points |
| B3-210 | bug | LogViewModel.kt:238 | CONFIRMED | the MediaStore Downloads row is inserted before openOutputStream/write, without IS_PENDING or a failure-path delete, so a write failure or cancellation leaves a 0-byte/truncated file (same in DomainStatsViewModel:517-522 |
| B3-212 | bug | DomainStatsViewModel.kt:406 | CONFIRMED | clear() resets only rows/total/trimmed while routingSuggestions, domainExits, appLabels, marks and membership remain derived from cleared rows, so suggestion cards and app headers keep showing stale data. |
| B3-213 | performance | DomainStatsViewModel.kt:394 | CONFIRMED | noteFor() (line 650) does allRows.firstOrNull with a normalize per row (up to 20000) and runs after the Default dispatch resumes on Main in toggleSuggestion, so chip taps allocate thousands of strings on the UI thread. |
| B3-214 | bug | DomainStatsViewModel.kt:483 | CONFIRMED | guard checks only _state.value.appUidProbe, which is set at the coroutine's end, so a second tap during the probe launches a second probe; vpnController.appUidDiagnostics() (line 488) is also outside any try/catch. |
| B3-215 | performance | LogScreen.kt:263 | CONFIRMED | items(display) has no stable key and each row calls lineFormat.format(Date(entry.timestamp)) on every recomposition, so prepending one log entry recomposes all visible rows and reallocates/reformats dates on a hot path. |
| B3-216 | documentation | SettingsScreen.kt:734 | CONFIRMED | the `探测地址校验` KDoc is attached to ExactValueDialog (a numeric range dialog at 736) while isValidProbeUrl at 786 is undocumented; the comment sits on the wrong declaration. |
| B3-217 | maintainability | SettingsScreen.kt:726 | CONFIRMED | the private TextButton wrapper shadows the imported material3.TextButton (line 38), dropping RowScope receiver and parameters such as enabled, so every TextButton call silently uses the wrapper. |
| B3-218 | bug | ResourceProfileScreen.kt:658 | CONFIRMED | valueRange 5f..maxPercent.toFloat() with maxPercentFor returning MIN_PERCENT=5 (CategoryQuotaMath.kt:32/40) gives an empty range that Slider rejects; the generic helper at line 638 also computes steps as `coerceAtLeast(0 |
| B3-219 | bug | ResourceProfileScreen.kt:299 | CONFIRMED | the picker always builds a blank AppLimitUi (category=null, maxConns=-1) even for apps already limited, and AppLimitDialog.save passes clearCap=conns.isBlank()=true (line 418), so saving wipes the existing cap/category o |
| B3-220 | bug | SettingsViewModel.kt:98 | CONFIRMED | setMtu/KeepAlive/EnableIPv6 only write DataStore whereas setDnsMode issues ACTION_REBUILD (lines 112-120), and no UI hint says MTU/IPv6 changes take effect only after reconnect, so the UI can show 576 while the link stil |
| B3-222 | bug | SuggestionReviewScreen.kt:82 | CONFIRMED | consumeTransient() clears appliedCount/undone/failed together, so one Snackbar's effect resets another pending transient key and cancels its LaunchedEffect (e.g. applied-count dismissal wipes a concurrently set failed fl |
| B3-223 | bug | SuggestionReviewViewModel.kt:118 | CONFIRMED | undo() only calls applier.restore(token) and never re-inserts suggestions removed in applySelected (line 105), so after apply→undo the review list is empty and those entries cannot be re-applied. |
| B3-224 | bug | InstalledAppsSource.kt:35 | CONFIRMED | cached.isNotEmpty() is the loaded sentinel, so a legitimate empty PackageManager result is never cached and every load() within the 5-minute window rescans the device. |
| B3-225 | bug | InstalledAppsSource.kt:39 | CONFIRMED | getInstalledApplications has no try/catch, so SecurityException/DeadSystemException escapes WhitelistViewModel.loadApps (lines 87-90) as an uncaught coroutine exception with no error state, leaving the screen stuck loadi |
| B3-226 | performance | ExtendedColors.kt:44 | CONFIRMED | MaterialTheme.extendedColors is @Composable without @ReadOnlyComposable (unlike MaterialTheme.colorScheme), so every read creates an unnecessary restart scope. |
| B3-227 | bug | WhitelistViewModel.kt:87 | CONFIRMED | loadApps has no try/catch and no in-flight job dedup: a PackageManager throw escapes viewModelScope as an uncaught exception and _appsLoaded stays false forever, and overlapping loads can write out of order. |
| B3-228 | bug | WhitelistViewModel.kt:73 | CONFIRMED | togglePackage, setPackagesEnabled and the init collector each launch independent coroutines with no shared lock, so a single remove can commit before a batch insert and be silently re-added. |
| B3-229 | maintainability | Typography.kt:9 | CONFIRMED | all 15 styles duplicate Material 3 baseline values with repeated `fontFamily = FontFamily.Default`, adding no visual value but 15 edit points for a future brand font. |
| B3-230 | performance | WhitelistScreen.kt:581 | CONFIRMED | each icon is rasterized into a full intrinsic-size ARGB_8888 bitmap (adaptive icons up to 512x512 ~1MB) though displayed at 48.dp, allocating tens of MB while scrolling hundreds of apps. |
| B3-231 | bug | WhitelistScreen.kt:226 | CONFIRMED | the refresh IconButton calls viewModel.refreshApps() directly, bypassing loadApps()'s checkPermission() and rememberClickGuard, so permission loss is never surfaced and a double tap triggers two full package scans. |
| B3-232 | bug | WhitelistScreen.kt:362 | CONFIRMED | "All" shows filteredApps.size and "System" filteredApps.count (both shrink in SELECTED mode) while "Selected" shows enabledPackages.size (ignores search/hideSystemApps), so counters depend on the active chip. |
| B3-233 | bug | WhitelistScreen.kt:137 | CONFIRMED | permission is checked once in LaunchedEffect(Unit) with no lifecycle observer, so returning from Settings after granting QUERY_ALL_PACKAGES keeps showing PermissionRequestScreen until the user taps refresh. |
| B3-234 | maintainability | HintSettingsViewModel.kt:21 | CONFIRMED | initial `true` duplicates SettingsDataStore.showFieldHints's `?: true` default (SettingsDataStore:220), and Eagerly keeps a DataStore collector alive with no observers. |
| B3-235 | bug | ResourceProfileViewModel.kt:315 | CONFIRMED | `current` is captured at line 282 before many suspend writes, then `_state.value = current.copy(analysisUndo = undo)` clobbers any concurrent state update such as a parallel analyze() report. |
| B3-236 | bug | ResourceProfileViewModel.kt:270 | CONFIRMED | analyze() passes am?.memoryClass ?: 256 while recommendedTierForDevice (line 456) uses am?.largeMemoryClass ?: 512, so the advisor and the applied default tier can disagree on the same device. |
| B3-237 | bug | MainViewModel.kt:260 | CONFIRMED | getDeviceIpv4 skips only loopback/down interfaces and can return the TUN's 10.x address, while getDeviceIpv6 (lines 280-284) explicitly excludes tun/vpn interfaces. |
| B3-238 | bug | MainViewModel.kt:440 | CONFIRMED | no guard for wallDeltaMs <= 0, so two samples in the same millisecond make 0f/0f = NaN and String.format renders "NaN%". |
| B3-239 | bug | MainViewModel.kt:734 | CONFIRMED | readProcessCpuUsage()'s return value is discarded while still advancing lastCpuTime/lastCpuTimeRead, so the next 5s timer sample covers a tiny interval and reports inflated CPU. |
| B3-240 | maintainability | MainViewModel.kt:726 | CONFIRMED | refreshNetworkInfo copies only deviceIpv4/ipv6/dnsMode and omits networkDetail (set only by loadNetworkInfo at :205), and duplicates the VPN→UiState mapping again at :757-767, so refresh never updates network type/SSID a |
| B3-241 | bug | MainViewModel.kt:363 | CONFIRMED | peak-rate sampling and connectedDuration use wall-clock System.currentTimeMillis (:363, :394), so a backward clock jump makes span negative/stalls sampling; the same file already uses SystemClock.elapsedRealtime() for CP |
| B3-242 | bug | DomainListManager.kt:157 | CONFIRMED | `catch (e: Exception)` in suspend update() catches CancellationException from withContext and converts it to DomainListState.Error (:158), which nulls matcher (:75-76); VpnController launches this update fire-and-forget  |
| B3-243 | bug | DomainListManager.kt:69 | CONFIRMED | the init launch has no try/catch around loadFromDisk()'s file.readText() (:126) or settings flow, so a disk failure leaves _state=Idle forever, matcher null, and matches() false for every base rule with no user feedback. |
| B3-244 | bug | AdBlockManager.kt:94 | CONFIRMED | refreshOnce fetches only when cache age ≥ CACHE_INTERVAL_MILLIS = 3 days (:201) while the UI promises "自动拉取间隔（5–1440 分钟）" and the loop waits that setting (:66-71), so any interval under 3 days never causes a fetch. |
| B3-245 | bug | AdBlockManager.kt:62 | CONFIRMED | the SupervisorJob launch has no try/catch around loadFromDisk() or settings.adBlockRemoteUrl.first() (both can throw), so an exception kills the while(true) refresh loop silently for the rest of the process. |
| B3-247 | bug | Daos.kt:65 | CONFIRMED | insertOrUpdateAndActivate ignores @Update's affected-row count, so a row deleted after ServerRepository's pre-transaction getByIdBlocking (:80-82) makes update() a no-op while setActive(id) deactivates every server and t |
| B3-250 | bug | ServerProvisioner.kt:189 | CONFIRMED | uploadAndVerifyScript never checks upload.exitCode; execSingleShot returns exitCode=-1 with empty stdout on transport/auth failure (JschSshClient.kt:1938-1940), so remoteHash==null is reported as Outcome.TamperDetected — |
| B3-251 | bug | ServerProvisioner.kt:207 | CONFIRMED | all three privilege probes collapse any exec failure (exitCode=-1 on connection/auth error) into "no root/sudo", so an unreachable host or wrong password yields LocalOnly("账户无 root/sudo 权限") instead of a retryable Failed |
| B3-254 | bug | BiometricAuth.kt:84 | CONFIRMED | getOrCreateBiometricSecretKey returns the existing key even after enrollment invalidation (:101-102), cipher.init throws KeyPermanentlyInvalidatedException, and this catch only calls onCancelled without deleting/recreati |
| B3-255 | bug | NavGraph.kt:96 | CONFIRMED | popUpTo("dashboard") { inclusive = true } destroys the existing Dashboard entry while DashboardScreen obtains MainViewModel via hiltViewModel() (:108), so the VM is recreated and pendingConnectServerId/vpnPermissionInten |
| B3-256 | bug | KeyManagerScreen.kt:409 | CONFIRMED | importedKey/importIsPublic are screen-level remember state (:87-88) fed to ImportKeyDialog and never cleared on confirm or dismiss, so raw PEM stays in memory and is pre-filled when the dialog reopens. |
| B3-257 | performance | KeyManagerViewModel.kt:83 | CONFIRMED | blocking keyManager.generateKeyPair runs directly on viewModelScope's Main dispatcher, and refresh() starts its own coroutine so _success is emitted before the key list is reloaded. |
| B3-258 | performance | KeyManagerViewModel.kt:100 | CONFIRMED | blocking importPrivateKey (PEM parse + Keystore write) runs on Main and _success is emitted before the un-awaited refresh reloads the list. |
| B3-259 | performance | KeyManagerViewModel.kt:115 | CONFIRMED | blocking importPublicKey Keystore write runs on Main and _success is emitted before the fire-and-forget refresh updates keys. |
| B3-260 | bug | KeyManagerViewModel.kt:124 | CONFIRMED | deleteKey calls blocking keyManager.deleteKey and refresh() synchronously on the caller thread (Main) with no try/catch, so a Keystore error crashes the app. |
| B3-261 | bug | KeyManagerViewModel.kt:129 | CONFIRMED | deleteAllKeys likewise performs unguarded synchronous blocking Keystore work on Main with no _error surface and no awaited refresh. |
| B3-262 | bug | KeyManagerViewModel.kt:56 | CONFIRMED | refresh() has no outer try/catch, so a failing listKeyAliases() escapes viewModelScope, and the inner per-key catch (:66-68) silently drops corrupt/locked keys with no log. |
| B3-263 | bug | MultiExitViewModel.kt:167 | CONFIRMED | buildState runs on Dispatchers.Default (:122) yet reads mutableState.value.message and collect (:123) writes the whole state, so a message set by setEnabled/addExit/clearMessage on Main between compute and collect is los |
| B3-264 | performance | ServerEditViewModel.kt:72 | CONFIRMED | refreshKeys calls blocking SshKeyManager.listKeyAliases() on the caller thread from init (:56) and generateAndAssociate (:111), violating the F12-k off-Main rule applied to other Keystore reads. |
| B3-265 | bug | ServerEditViewModel.kt:97 | CONFIRMED | resetHostKey performs blocking known_hosts file removal and DB fingerprint reset on Main with no try/catch, and if the DB step throws the known_hosts key is already deleted, leaving the inconsistency this method is meant |
| B3-266 | bug | MultiExitRulesViewModel.kt:116 | CONFIRMED | the init load has no try/catch, so a DataStore/Room failure or installedAppsSource.load() throw leaves loading=true (or appsLoading=true) forever with no error state. |
| B3-268 | bug | ServerListScreen.kt:192 | CONFIRMED | isActive is the default-server flag (ServerListViewModel.kt:104) and stays set after disconnect, so the card still renders Current/Disconnect and tapping it calls disconnect, leaving no way to reconnect that server from  |
| B3-269 | bug | ServerFormValidator.kt:46 | CONFIRMED | hostError trims internally (ServerFormValidator.kt:46) but the edit screen persists the raw `host` state, unlike the wizard which trims at submit (ServerWizardViewModel.kt:147), so " example.com " is saved with whitespac |
| B3-270 | bug | AdBlockSettingsScreen.kt:160 | CONFIRMED | the digits-only branch updates intervalInput without setRefreshInterval so LaunchedEffect(refreshInterval) (:70-71) never re-syncs the unpersisted digits, while each intermediate digit writes/clamps DataStore and rewrite |
| B3-271 | bug | ServerListViewModel.kt:113 | CONFIRMED | vpnState is a StateFlow checked immediately, so a stale Connected/Failed from another attempt clears the new server's spinner, and finally only compares _connectingServerId (:121) so an A→B→A sequence lets an old watchdo |
| B3-272 | bug | ServerWizardViewModel.kt:138 | CONFIRMED | onCleared deletes provisionAlias while _saved is still false, but save() flips _saved only after the suspend repository write (:266-286), so leaving mid-save can delete the key referenced by a committed server row. |
| B3-273 | bug | AdBlockSettingsViewModel.kt:87 | CONFIRMED | setQuery lowercases the value the screen binds directly to the search field (AdBlockSettingsScreen.kt:220), so uppercase input is rewritten on every keystroke. |
| B3-274 | bug | DomainStatsViewModel.kt:213 | CONFIRMED | refresh() has no try/catch around store.snapshot()/computeMembership and clears loading only on success (:230), so a throw escapes viewModelScope and leaves the screen stuck loading. |
| B3-275 | performance | SettingsScreen.kt:246 | CONFIRMED | Slider onValueChange launches a full DataStore.edit on every drag frame (setMtu, SettingsViewModel.kt:98), producing dozens of writes/recompositions per drag; the same pattern exists for keepAlive and category sliders. |
| B3-276 | bug | SettingsScreen.kt:104 | CONFIRMED | the probe draft sync effect is keyed only on probeUrl and guarded by !probeFocused, so blur never validates/persists/reverts the draft despite the comment claiming blur sync; only the explicit save icon commits (:309-323 |
| B3-277 | bug | SettingsViewModel.kt:112 | CONFIRMED | unlike MainViewModel.applyDnsMode's isConnected guard (:554-573), setDnsMode always sends ACTION_REBUILD; SshVpnService returns START_STICKY (:413) while rebuildVpnInterfaceInternal early-returns with currentServer==null |
| B3-278 | bug | SuggestionReviewViewModel.kt:115 | CONFIRMED | undo() neither checks applying nor clears undoToken, so a double/re-entrant call restores the same stale snapshot and can race an in-flight applySelected, overwriting newer rule edits. |
| B3-279 | bug | InstalledAppsSource.kt:34 | CONFIRMED | there is no mutex and cached/loadedAt are two independent @Volatile fields, so concurrent Whitelist/MultiExit loads duplicate the full PackageManager scan and a reader can combine the older cached list with a newer times |
| B3-280 | bug | WhitelistScreen.kt:103 | CONFIRMED | manifest declares QUERY_ALL_PACKAGES (AndroidManifest.xml:21) so getInstalledApplications won't throw SecurityException and catch(_:Exception){true} fails open, making the permission UI unreachable; the full scan also ru |
| B3-281 | bug | WhitelistScreen.kt:639 | CONFIRMED | app.name.first() throws NoSuchElementException when getApplicationLabel returns an empty label (name built at InstalledAppsSource.kt:47), crashing the whitelist list. |
| B3-282 | bug | ResourceProfileViewModel.kt:410 | CONFIRMED | refresh() builds a fresh ResourceUiState without analysis/analysisUndo, so applyAnalysis's snapshot at :315 is immediately erased and undoAnalysis's `?: return` (:322) makes the Undo button unreachable. |
| B3-283 | bug | MainViewModel.kt:670 | CONFIRMED | the 3s force-disconnect fallback keys off the mutable display string connectionStatus, which refreshNetworkInfo overwrites with state.status.name (:763) and observeVpnState also writes (:339), so a stale emission suppres |
| B3-284 | bug | DomainListManager.kt:139 | CONFIRMED | update() sets Loading before try and matcher reads only Ready (:75-76), so during every refresh (and permanently after a failed refresh sets Error) matches() falls back to overlay only and all gfwlist base rules stop mat |
| B3-285 | bug | MigrationSql.kt:22 | CONFIRMED | M3_4 uses ALTER TABLE ... DROP COLUMN (SQLite 3.35+) while the file/test baseline is Android 13 = SQLite 3.32 (MigrationSqlTest.kt:16-18) and the syntax guard covers only M5_6/M6_7 (:153), so upgrading an old v3/v4 datab |
| B3-286 | bug | ServerWizardViewModel.kt:215 | CONFIRMED | getPublicKey(alias) sits outside the try/catch (:203-214) and SshKeyManager.getPublicKey calls error() when the key/certificate is missing (:497-500), so the exception escapes viewModelScope and strands the wizard on PRO |

### 第三批 NEEDS_VERIFY

| ID | OCR 类别 | 位置 | 结论 | 依据 |
|---|---|---|---|---|
| B3-1 | performance | RemoteListFetcher.kt:38 | NEEDS_VERIFY | `finally { connection.disconnect() }` runs on the success path too, contradicting the KDoc's keep-alive-reuse claim; needs on-device confirmation that Android HttpURLConnection.disconnect() actually tears down the pooled |
| B3-10 | performance | AppUsageDao.kt:44 | NEEDS_VERIFY | since(fromDay) has no LIMIT and summaries() (AppUsageStore.kt:173) materializes all rows; needs runtime evidence that retention pruning (AppUsageStore.kt:128-143) can persistently fail while inserts still succeed, otherw |
| B3-16 | security | ServerProvisioner.kt:243 | NEEDS_VERIFY | `pass` byte array is not zeroed while JschSshClient.kt:905/1862 wipe their copies; plausible defense-in-depth gap but needs threat-model/runtime evidence of real exposure since the immutable login.password String already |
| B3-25 | bug | DnsModeDialog.kt:55 | NEEDS_VERIFY | the AlertDialog text Column has no verticalScroll; needs device evidence (landscape or large font-scale) that the 4 option rows are actually clipped/unreachable before calling it a bug. |
| B3-34 | bug | KeyAddScreen.kt:170 | NEEDS_VERIFY | alias "key_${System.currentTimeMillis()}" could collide for two operations in the same millisecond and overwrite a keystore entry; needs runtime evidence of two completions within one ms before calling it real. |
| B3-51 | bug | ServerEditScreen.kt:81 | NEEDS_VERIFY | `isNew = serverId == -1L` mismatches the repo's `existingId <= 0` contract, but the only caller (NavGraph.kt:56) always passes `-1L`; need a route/caller actually passing 0 for concrete harm. |
| B3-77 | bug | LogViewModel.kt:215 | NEEDS_VERIFY | `setPrimaryClip` receives the entire untruncated log (`exportableText` → `formatEntries`, up to 2000 lines) with no size guard; need a device session whose formatted text exceeds the Binder limit to confirm the claimed c |
| B3-82 | bug | SettingsScreen.kt:247 | NEEDS_VERIFY | Slider value `(mtu ?: 1500).toFloat()` is unclamped, but all in-app writers enforce 576..1500 (slider 247, ExactValueDialog 549/746); need evidence of an out-of-range DataStore value for the described jump/overwrite. |
| B3-100 | bug | HintSettingsViewModel.kt:24 | NEEDS_VERIFY | setShowFieldHints (SettingsDataStore.kt:283) has no internal catch and viewModelScope rethrows unhandled exceptions, so a DataStore write failure would crash; needs evidence of an actual write failure/disk error. |
| B3-105 | bug | RemoteListFetcher.kt:25 | NEEDS_VERIFY | defaults are https (SettingsDataStore.kt:85) and HttpURLConnection follows same-protocol 3xx, so only a user-supplied http URL redirecting to https could yield an unchecked body; needs that config scenario. |
| B3-122 | maintainability | SettingsDataStore.kt:493 | NEEDS_VERIFY | language is written to DataStore then SharedPreferences non-atomically with no error handling, so a DataStore failure or kill between writes would drift the startup locale from the settings flow; needs such a failure eve |
| B3-123 | bug | SettingsDataStore.kt:111 | NEEDS_VERIFY | all 30+ context.dataStore.data flows lack a .catch for IOException/CorruptionException, so a corrupted preferences file would throw into collectors; needs an actual corrupted/unreadable prefs file to confirm. |
| B3-133 | bug | AddServerChoiceDialog.kt:36 | NEEDS_VERIFY | the non-scrollable Column could clip the second button on small screens or large font scale, but needs a device/translation repro to confirm. |
| B3-135 | bug | BiometricAuth.kt:59 | NEEDS_VERIFY | errorCode/errString are ignored and onAuthenticationError maps to onCancelled with no message; since GateAction pre-checks availability, impact needs a runtime error case (e.g. sensor lockout) to confirm. |
| B3-145 | performance | FloatingNavIcon.kt:50 | NEEDS_VERIFY | Lambda is indeed re-created on every call (unstable identity), but `lastTrigger.value` is read only inside the click lambda and never during composition, so the claimed recomposition-on-click needs runtime proof. |
| B3-150 | maintainability | NavGraph.kt:34 | NEEDS_VERIFY | Raw route strings are repeated as described, but every `navigate()` target has a matching `composable` (lines 37-145), so no typo exists today; purely a refactor suggestion needing a runtime "destination not found" to be |
| B3-188 | performance | AdBlockSettingsScreen.kt:294 | NEEDS_VERIFY | `filteredLines.forEach` composes every match eagerly with no cap (VM `filterRules` at 150-161 has no limit), but it filters only locally saved rules, so jank requires a large local rule set; remote lists are not included |
| B3-198 | performance | AdBlockSettingsViewModel.kt:46 | NEEDS_VERIFY | Eagerly + Main collection makes filterRules/countRules scan _rulesText twice per keystroke on the UI thread, but the 100k+ line set is the separately held _remoteText, so user-visible jank needs device profiling of actua |
| B3-221 | bug | SettingsViewModel.kt:41 | NEEDS_VERIFY | Eagerly + null initial conflates "not yet emitted" with "unset" while the UI falls back to 1500/true (SettingsScreen:240,338), so a first-frame flash/write-back is possible; a device trace is needed to confirm the window |
| B3-248 | bug | Daos.kt:20 | NEEDS_VERIFY | the whole-row @Update can revert a hostKeyFingerprint written concurrently by JschSshClient.updateHostKeyFingerprint (JschSshClient.kt:979) between ServerRepository's read and this write; needs device evidence of editing |
| B3-267 | security | ServerListScreen.kt:215 | NEEDS_VERIFY | auth==null makes needs=false and biometricGateDecision(false,false)=CONNECT (GateAction.kt:22-25); needs device evidence that LocalContext at :74 can be a non-FragmentActivity wrapper here (MainActivity is FragmentActivi |

### 第三批 FALSE_POSITIVE（含 OCR 臆造路径）

| ID | OCR 类别 | 位置 | 结论 | 依据 |
|---|---|---|---|---|
| B3-0 | NA | ServerFormValidator.kt:0 | FALSE_POSITIVE | hostError only calls InetAddress.getByName when the string contains ':' and only after ILLEGAL_CHARS/length checks; malformed colon literals fail fast with UnknownHostException (local JDK17 test: "2400:cb00:" -> UnknownH |
| B3-2 | maintainability | RemoteListFetcher.kt:31 | FALSE_POSITIVE | sb.length counts chars but the stream is decoded with Charsets.ISO_8859_1 (line 25), so 1 char == 1 byte and the 20MB guard is correct today; the finding only describes a hypothetical future charset change. |
| B3-3 | performance | DomainListManager.kt:126 | FALSE_POSITIVE | file.readText() is called twice on a small app-owned local cache; no concrete defect (refactor/TOCTOU nit only). |
| B3-4 | maintainability | DomainListManager.kt:171 | FALSE_POSITIVE | `private fun fetch(url) = fetchListText(url)` is a trivial pass-through used at line 143; no defect. |
| B3-6 | performance | AdBlockManager.kt:183 | FALSE_POSITIVE | "%02x".format allocation-per-byte is a micro-inefficiency but checksum runs only on load/fallback/infrequent update inside a Dispatchers.IO coroutine (line 118); no concrete negative impact. |
| B3-7 | maintainability | AdBlockManager.kt:106 | FALSE_POSITIVE | updatedAt IS consumed: AdBlockSettingsScreen.kt:207 renders `s.updatedAt?.let(::formatTime) ?: "?"`; the "never read by any consumer" premise is false and null-on-cache is an intentional unknown marker. |
| B3-8 | maintainability | AdBlockManager.kt:154 | FALSE_POSITIVE | `fetch` is a one-line pass-through to the shared fetchListText helper; no defect. |
| B3-9 | maintainability | AppDatabase.kt:77 | FALSE_POSITIVE | Five addMigrations(vararg) calls are semantically identical to one combined call; no defect, all migrations are registered and in order. |
| B3-11 | maintainability | Entities.kt:28 | FALSE_POSITIVE | excludedRoutes IS consumed by VpnController.baseExcludedRoutes() (VpnController.kt:1009); allowedPackages is inert legacy data while the effective whitelist comes from WhitelistAppEntity as designed, so no behavior bug. |
| B3-12 | maintainability | AppUsageEntities.kt:45 | FALSE_POSITIVE | source is written only via the SOURCE_MANUAL/SOURCE_AUTO constants (companion lines 49-50) and read at the setAppLimit guard; a future typo/corruption is hypothetical, no current bug. |
| B3-13 | performance | ServerProvisioningUtils.kt:7 | FALSE_POSITIVE | Regex("\\s+") is recompiled per call but the provisioning validation path is one-shot/user-triggered; no concrete impact. |
| B3-14 | performance | ServerProvisioningUtils.kt:21 | FALSE_POSITIVE | setOf(...) per call is a constant-time allocation on a one-shot validation path; no concrete impact. |
| B3-15 | performance | ServerProvisioningUtils.kt:31 | FALSE_POSITIVE | "%02x".format runs over only 32 digest bytes on the provisioning path; negligible cost, no concrete negative impact. |
| B3-17 | style | ServerProvisioner.kt:94 | FALSE_POSITIVE | rawRunId is a readability intermediate before replace/take; no defect. |
| B3-18 | style | Socks5TunnelPlugin.kt:122 | FALSE_POSITIVE | Result.isFailure guarantees a non-null exception, so exceptionOrNull()!! cannot NPE; style-only nit. |
| B3-19 | performance | Socks5TunnelPlugin.kt:164 | FALSE_POSITIVE | generateSocksAuth() is called once per connect (line 118) and creates one SecureRandom reused by both token() calls; the "twice per connect" premise is wrong and the cost is trivial. |
| B3-20 | maintainability | StatusDisplay.kt:37 | FALSE_POSITIVE | the repeated status_failed_step.format(stepText) expression is a duplication/refactor nit, not a functional bug. |
| B3-21 | maintainability | AddServerChoiceDialog.kt:44 | FALSE_POSITIVE | hardcoded 12.sp bypasses theme typography but is a style/accessibility consistency nit, no functional defect. |
| B3-22 | maintainability | BackNavIcon.kt:17 | FALSE_POSITIVE | missing modifier/enabled parameters are an API-convenience nit; no caller is currently broken. |
| B3-23 | documentation | BackNavIcon.kt:14 | FALSE_POSITIVE | stale "9 pages" KDoc count is documentation only, no functional impact. |
| B3-26 | maintainability | FieldHints.kt:15 | FALSE_POSITIVE | rememberFieldHintsEnabled internally uses collectAsState (line 17) so the value is remembered; the name/preview concern is style only. |
| B3-27 | maintainability | LocaleManager.kt:33 | FALSE_POSITIVE | Locale("ru") is not deprecated on Android minSdk33 and all supported locales are LTR, so no defect or stale layout direction today. |
| B3-28 | maintainability | LocaleManager.kt:25 | FALSE_POSITIVE | MainActivity.applySavedLanguage (MainActivity.kt:50-56) duplicates the same when mapping, but both are currently identical; maintainability-only, no behavior bug. |
| B3-29 | bug | NavGraph.kt:56 | FALSE_POSITIVE | all navigations to server/edit/{serverId} pass numeric Long ids or the -1 "new server" sentinel (NavGraph.kt:41,49,51); no path produces a malformed id, so the ?: -1L is intentional. |
| B3-30 | performance | KeyManagerScreen.kt:379 | FALSE_POSITIVE | keys.last()/equality per item is O(n²) but the key list is tiny and user-owned; no concrete impact. |
| B3-31 | documentation | KeyManagerScreen.kt:592 | FALSE_POSITIVE | generated-without-biometric uses Icons.Default.Lock with a different tint vs primary; icon/doc mismatch is polish, no functional bug. |
| B3-33 | maintainability | KeyAddScreen.kt:137 | FALSE_POSITIVE | duplicated action-card markup is a refactor suggestion, not a defect. |
| B3-35 | performance | DashboardScreen.kt:874 | FALSE_POSITIVE | listOf(...) allocated per recomposition is negligible GC churn; no concrete negative impact. |
| B3-36 | maintainability | DashboardScreen.kt:198 | FALSE_POSITIVE | setOf(...) allocated per recomposition (~1/s) is negligible; no functional bug. |
| B3-40 | maintainability | MultiExitViewModel.kt:93 | FALSE_POSITIVE | private var rulesText is written at line 131 and never read; dead state is a maintainability nit with no functional impact. |
| B3-43 | style | MultiExitScreen.kt:370 | FALSE_POSITIVE | the " · " middle-dot separator is language-neutral; placing it in the string resource is a polish nit, no functional bug. |
| B3-44 | maintainability | MultiExitScreen.kt:152 | FALSE_POSITIVE | forEach without key is harmless today because ExitRow is stateless (the finding admits this); no concrete impact. |
| B3-47 | documentation | MultiExitRulesViewModel.kt:420 | FALSE_POSITIVE | the KDoc "保存成功" above MSG_SAVE_FAILED is a documentation mismatch only; no functional impact. |
| B3-96 | maintainability | ExtendedColors.kt:42 | FALSE_POSITIVE | MainActivity is the only composition root and wraps everything in SSHInjectorTheme, which provides LocalExtendedColors (Theme.kt:160-162), so the light fallback is unreachable in production; fail-fast is a style preferen |
| B3-97 | maintainability | WhitelistViewModel.kt:34 | FALSE_POSITIVE | DNS_MODE_REMOTE is literally 0 (DnsTransportPolicy.kt:4) and init immediately overwrites _dnsMode from DataStore (:37-40); only the unimported KDoc link is a harmless doc nit. |
| B3-98 | maintainability | Typography.kt:3 | FALSE_POSITIVE | Kotlin keeps classifier and callable namespaces separate, so the property compiles and is deliberately referenced at Theme.kt:165; no functional defect. |
| B3-99 | performance | WhitelistScreen.kt:144 | FALSE_POSITIVE | derivedStateOf captures plain List/value snapshots (not snapshot state objects), so the remember(keys) recreation is what actually refreshes the result — redundant but correct, no wrong data. |
| B3-101 | style | LogLevel.kt:20 | FALSE_POSITIVE | chip order follows declaration order but no code uses ordinal (only .name for machine output), so ERROR-before-WARNING is cosmetic, not a bug. |
| B3-102 | maintainability | LogLevel.kt:13 | FALSE_POSITIVE | the enum is intentionally shared by data/domain per the project-wide log-level spec (AGENTS.md) and relocating it is a layering preference with no runtime defect. |
| B3-103 | maintainability | ResourceProfileViewModel.kt:312 | FALSE_POSITIVE | R.string.tuning_signal_auto_off is a compile-time R reference, so renaming/removing the string breaks the build rather than silently disabling the force-enable. |
| B3-104 | bug | Converters.kt:18 | FALSE_POSITIVE | ConvertersTest explicitly asserts fail-fast for unknown DnsMode names and DnsMode's four constants are unchanged across migrations v1-v7, so no stale rows can exist. |
| B3-113 | bug | AppUsageDao.kt:63 | FALSE_POSITIVE | SQLite explicitly permits an empty IN () list (evaluates false) per sqlite.org/lang_expr.html, and Room expands empty collection parameters safely, so no syntax error occurs. |
| B3-114 | maintainability | MigrationSql.kt:30 | FALSE_POSITIVE | ProxyExitSchemaTest already pins ProxyExitSchema's CREATE_TABLE/INDEX strings against 5.json, so any future edit that would silently change M4_5 is caught by the existing test. |
| B3-115 | bug | Daos.kt:17 | FALSE_POSITIVE | insert() is only reached from insertOrUpdateAndActivate's existingId<=0 branch (ServerRepository.kt:89) which inserts a fresh id, so REPLACE never cascades-delete proxy_exits in practice. |
| B3-116 | bug | Daos.kt:40 | FALSE_POSITIVE | the single-active invariant is enforced transactionally by deactivateAll/setActive (:75-81) and insertOrUpdateAndActivate (:56), so multiple active rows cannot arise from production writes. |
| B3-117 | maintainability | Entities.kt:19 | FALSE_POSITIVE | keyPassphrase is referenced only by the entity and a test round-trip (ServerRepositoryTest.kt:115), never read or written in production, so the legacy null column causes no current defect. |
| B3-118 | bug | Entities.kt:21 | FALSE_POSITIVE | active-flag writes go through the @Transaction deactivateAll/setActive DAO methods, so the missing partial unique index is defense-in-depth, not a present bug. |
| B3-119 | bug | Entities.kt:70 | FALSE_POSITIVE | ProxyExitRepository.create/rename both call ExitId.normalize before writing (:56,:83), so mixed-case names cannot be inserted through production paths. |
| B3-124 | bug | TunnelPluginFactory.kt:76 | FALSE_POSITIVE | both DEFAULT_EXIT_ID and ExitId.DEFAULT are currently the literal "default" (ExitId.kt:14), so no drift exists today; referencing the constant is a DRY preference. |
| B3-125 | maintainability | TunnelPluginFactory.kt:51 | FALSE_POSITIVE | "socks5" is identical in all three locations (this factory, TunnelModule's @StringKey, Socks5TunnelPlugin.id), so there is no current id mismatch. |
| B3-128 | maintainability | ServerProvisioner.kt:195 | FALSE_POSITIVE | runProvision guards with `uploaded.scriptPath ?: return uploaded.outcome` (:107), so the placeholder Failed outcome is never read on the success path. |
| B3-131 | bug | Socks5TunnelPlugin.kt:147 | FALSE_POSITIVE | Socks5ProxyServer.stop() (:209) and JschSshClient.disconnect() (:1523) are suspend declarations with no real suspension points (cancel/close/drainPool are non-suspend), so calling them from a cancelled coroutine does not |
| B3-132 | bug | StatusDisplay.kt:20 | FALSE_POSITIVE | all four locales keep the %1$s placeholder (values/strings.xml:402 and values-{en,ru,zh-rCN}) and only a String is formatted, so there is no crash or locale-dependent output. |
| B3-136 | maintainability | MainActivity.kt:48 | FALSE_POSITIVE | Application and Activity both read the same "app_prefs"/"language" values via LocaleManager, so the extra updateConfiguration path is redundant but does not currently produce a locale mismatch. |
| B3-141 | maintainability | DnsModeDialog.kt:40 | FALSE_POSITIVE | the 4-element nested-pair option list is rebuilt per recomposition but is a readability/allocation nit with no functional defect. |
| B3-143 | performance | FieldHints.kt:17 | FALSE_POSITIVE | NavHost disposes inactive destinations and the only flow is a rarely-changing Boolean, so collectAsState has no concrete cost; collectAsStateWithLifecycle is an optimization, not a bug fix. |
| B3-151 | bug | KeyManagerScreen.kt:133 | FALSE_POSITIVE | `activeKey` is `by collectAsState()` (line 83) and Compose snapshots keep both reads in one composition pass consistent, so `!!` cannot NPE mid-composition; it is merely redundant. |
| B3-153 | bug | KeyManagerViewModel.kt:71 | FALSE_POSITIVE | `_activeKey` has no setter at all (only assigned here at line 72), so there is no user selection to reset or persist; first-key fallback is by design. |
| B3-159 | bug | DashboardScreen.kt:153 | FALSE_POSITIVE | `LocalContext` here is MainActivity, which `extends FragmentActivity` and calls `setContent` directly (MainActivity.kt:46,71); no ContextThemeWrapper exists in this path, so the cast succeeds. |
| B3-172 | bug | ServerEditViewModel.kt:125 | FALSE_POSITIVE | `-1L` is the new-server sentinel handled by `isNew` (ServerEditScreen.kt:81), and a deleted server's stale id still reaches `save()` which surfaces "服务器已被删除" via `_error`; there is no loading state to get stuck in. |
| B3-173 | bug | ServerEditViewModel.kt:146 | FALSE_POSITIVE | `_saved` has no consumer anywhere in `app/src/main` (grep `viewModel.saved` = 0 matches), so its sticky `true` value has no UI effect. |
| B3-180 | performance | ServerFormValidator.kt:67 | FALSE_POSITIVE | `InetAddress.getByName` on colon-containing input parses as an IPv6 literal and fails fast (JDK17: `2400:cb00:` → "invalid IPv6 address literal" in ~14us); no blocking DNS/getaddrinfo lookup per keystroke. |
| B3-195 | bug | ServerWizardViewModel.kt:90 | FALSE_POSITIVE | MutableSharedFlow(extraBufferCapacity=1) buffers one event while the sole collector is suspended in showSnackbar, so a second tryEmit succeeds (onBufferOverflow=SUSPEND does not change tryEmit's buffer check); only a thi |
| B3-211 | bug | LogViewModel.kt:204 | FALSE_POSITIVE | LogScreen keys LaunchedEffect on routingMessage (LogScreen:132), so a new message cancels the first effect before it can call consumeRoutingMessage; the unconditional clear cannot wipe a not-yet-shown newer message. |
| B3-246 | bug | AppDatabase.kt:69 | FALSE_POSITIVE | although the accessor lacks an inner null recheck, its only caller is AppModule.provideAppDatabase (@Singleton @Provides, :23-27), which Dagger/Hilt wraps in a thread-safe DoubleCheck provider so the two-thread overwrite |
| B3-249 | security | Entities.kt:20 | FALSE_POSITIVE | no production code logs/dumps ServerEntity (grep finds no such call) and passwords are AES-GCM ciphertext at the ServerRepository boundary, so the generated toString has no concrete exposure path here. |
| B3-252 | bug | Socks5TunnelPlugin.kt:133 | FALSE_POSITIVE | socksServer = proxy is assigned before connect() returns, and TunnelManager.startExit's generation/identity recheck (:193-208) always calls plugin.disconnect() afterwards, which then sees the non-null socksServer and sto |
| B3-253 | security | BiometricAuth.kt:94 | FALSE_POSITIVE | the SSH signing keys themselves are generated with setUserAuthenticationRequired(true)/AUTH_BIOMETRIC_STRONG (SshKeyManager.kt:88-92, 120-124), so signing stays Keystore-gated even if this separate AES gate cipher is byp |

### 第三批功能性 bug（138 条，OCR 类别 bug/security）

| ID | OCR 类别 | 位置 | 结论 | 依据 |
|---|---|---|---|---|
| B3-5 | bug | DomainListManager.kt:165 | CONFIRMED | shouldRefresh() only reads settings.getDomainListLastUpdate() and ignores the current state; loadFromDisk() deletes a checksum-mismatched cache and sets BUILTIN with updatedAt=null (line 131) but leaves the old timestamp |
| B3-24 | bug | MainActivity.kt:92 | CONFIRMED | `var iconOffset by remember { mutableStateOf(Offset(0f,0f)) }` uses plain remember with no Saver, so the user-dragged nav-icon position resets on rotation/process death (user-visible state loss). |
| B3-32 | bug | KeyAddScreen.kt:52 | CONFIRMED | showGenerateDialog/showImportDialog/generateAlgorithm/importedKey/importIsPublic are plain remember, so rotation recreates the composition and drops an open dialog and typed key material (user-visible data loss). |
| B3-37 | bug | DashboardScreen.kt:770 | CONFIRMED | copyPublicKey() failure has no else branch, so a failed clipboard copy yields zero feedback; concrete UX bug. |
| B3-41 | bug | MultiExitRulesScreen.kt:474 | CONFIRMED | result.error from RoutingProbe.parse (RoutingProbe.kt:44 "请输入域名、IP 或 app:包名") is rendered directly, bypassing the stringResource resolution used everywhere else in the screen; non-Chinese users see untranslated text. |
| B3-45 | bug | MultiExitRulesViewModel.kt:290 | CONFIRMED | on !result.changed the state keeps its old savedText, so dirty (text != savedText, line 76) stays true and Save remains enabled after a no-op save; routingRuleEditor.replaceText returns changed=false exactly when DataSto |
| B3-46 | bug | MultiExitRulesViewModel.kt:329 | CONFIRMED | mutableState.value is read twice to build the RoutingTable, so a concurrent state update between reads can pair text from one snapshot with knownExits from another. |
| B3-49 | bug | ServerListScreen.kt:236 | CONFIRMED | `viewModel.toggleDefault(server.id)` fires a coroutine with no result/error callback (ServerListViewModel.kt:66-75) yet the Toast is shown unconditionally from the pre-click `server.isActive`. |
| B3-57 | bug | AdBlockSettingsScreen.kt:74 | CONFIRMED | `visibleCount` counts only `_rulesText` (VM:40-43) while the denominator adds `countVisibleRules(remoteText)` (75), so the "filtered/total" text at line 109 can show impossible numbers under an active query. |
| B3-64 | bug | AppUidLabels.kt:42 | CONFIRMED | Positive labels are cached forever in the @Singleton `cache` (line 28) with no package-change broadcast or TTL, so reinstalls/uid reuse keep showing stale names. |
| B3-66 | bug | DomainListSettingsScreen.kt:214 | CONFIRMED | In the Error branch both StatusRows use label `R.string.domain_list_status` (209, 215), so raw `s.message` is rendered under a misleading "列表状态" label. |
| B3-67 | bug | DomainListSettingsScreen.kt:139 | CONFIRMED | Reset TextButton lacks `guard { }` (save uses it at 125, update at 222) and sets `urlInput` to the default before the write is confirmed. |
| B3-69 | bug | DomainStatsScreen.kt:784 | CONFIRMED | `clipboard?.setPrimaryClip(...)` uses a safe call but `Toast(...copiedLabel...).show()` at 787 runs regardless of a null clipboard or failed copy. |
| B3-70 | bug | DomainStatsScreen.kt:803 | CONFIRMED | Rows are keyed by raw `it.domain` (377) while the suggestion card uses literal `"routing-suggestions"` (369, 803); single-label hostnames are supported (DomainStatsViewModel.kt:282), so that domain would collide in LazyC |
| B3-72 | bug | DomainStatsScreen.kt:721 | CONFIRMED | `resolving` is `state.resolving == row.domain` (385), so other rows stay enabled, while `resolveRealIp` returns silently when any lookup is in flight (DomainStatsViewModel.kt:428). |
| B3-76 | bug | LogViewModel.kt:241 | CONFIRMED | `Result.success(fileName)` returns the requested name even when MediaStore auto-renames the Downloads file (e.g. `name (1).txt`). |
| B3-78 | bug | DomainStatsViewModel.kt:542 | CONFIRMED | `publishRows` runs on Dispatchers.Default from independent coroutines (227, 347, 353, 358, 447), each snapshotting `_state` then writing a full copy, so an older job can overwrite newer rows/totals. |
| B3-81 | bug | LogScreen.kt:141 | CONFIRMED | `consumeRoutingMessage()` runs only after `showSnackbar` returns, and the effect is keyed on `routingMessage` (132), so recreation during the Long snackbar replays the stale result/undo. |
| B3-94 | bug | SuggestionReviewViewModel.kt:103 | CONFIRMED | `undoToken` is assigned only on normal return from `applier.apply`, but apply writes state at StatsListApplier.kt:40 before `reload()` at 41, so a reload exception leaves changed lists with no undo token. |
| B3-106 | bug | RemoteListFetcher.kt:20 | CONFIRMED | settings save the adblock/domain URL with no scheme validation (AdBlockSettingsViewModel.kt:110-113), so a file:/ftp: URL throws ClassCastException which bypasses AdBlockManager's IOException→cache fallback and leaves Er |
| B3-107 | bug | DomainListManager.kt:96 | CONFIRMED | applyOverlay writes overlayAdded then overlayRemoved as separate @Volatile fields while matches() reads them separately (:86-87), so a concurrent lookup can combine new added with stale removed and route a domain wrongly |
| B3-108 | bug | DomainListManager.kt:150 | CONFIRMED | listFile().writeText and writeChecksum are non-atomic and update() is unguarded (VpnController.kt:711, DomainListSettingsViewModel.kt:30), so a crash/interleave leaves a checksum mismatch and loadFromDisk() deletes the c |
| B3-109 | bug | AdBlockManager.kt:136 | CONFIRMED | CancellationException is an Exception, so refreshNow()'s viewModelScope cancellation is caught here and turned into Error instead of propagating, breaking structured concurrency. |
| B3-110 | bug | AdBlockManager.kt:138 | CONFIRMED | the generic content-error branch sets Error without calling fallbackToCached() (unlike the IOException branch at :131), so currentRules() returns null, VpnController drops to the builtin list, and refreshOnce() skips ref |
| B3-111 | bug | AdBlockManager.kt:127 | CONFIRMED | content and checksum are written in two steps with no Mutex while update() is called concurrently by the periodic loop (:62-73) and UI refreshNow/saveRemoteUrlAndRefresh (:110,:135), so an interleaved second call can als |
| B3-121 | bug | SettingsDataStore.kt:162 | CONFIRMED | setDomainListUrl stores a blank trimmed string (DomainListSettingsScreen.kt:126-128) and the flow only falls back when the key is absent, so fetch("") fails every refresh until the user resets it. |
| B3-126 | bug | ServerProvisioningUtils.kt:24 | CONFIRMED | isLetterOrDigit() accepts Unicode letters/digits and '=' in any position, so malformed base64 passes validation and is written to authorized_keys (ServerProvisioner.kt:141), causing later auth failure. |
| B3-127 | bug | ServerProvisioner.kt:159 | CONFIRMED | exec() prepends sudoPrefix to the whole command but sudo binds only to `id sshproxy`, so the grep on /etc/ssh/sshd_config and test -f run unprivileged and a correctly provisioned server can fail Step.VERIFY. |
| B3-129 | bug | ServerProvisioner.kt:61 | CONFIRMED | the broad catch swallows the CancellationException thrown by awaitClose's job.cancel() (:75-76), logging a bogus "provision failed" and emitting Finished(Failed) instead of cancelling cooperatively. |
| B3-130 | bug | ServerProvisioner.kt:141 | CONFIRMED | the `cat > $pubKeyPath` exec result is discarded, so an upload failure proceeds to run the script and surfaces a misleading EXECUTE_SCRIPT error instead of UPLOAD_PUBKEY. |
| B3-134 | bug | GateAction.kt:35 | CONFIRMED | BIOMETRIC_STRONG(15)/BIOMETRIC_WEAK(255)==BIOMETRIC_WEAK by Android definition, so canAuthenticate SUCCESS on weak-only devices yields PROMPT while BiometricAuth.kt:78 and SshKeyManager require STRONG, blocking the user. |
| B3-137 | bug | MainActivity.kt:115 | CONFIRMED | screenBounds starts IntSize.Zero, so the first layout computes coerceIn(+buttonSizePx, 0) with min>max and throws IllegalArgumentException before onSizeChanged can set real bounds. |
| B3-138 | bug | MainActivity.kt:112 | CONFIRMED | the clamp ignores the 16dp/24dp padding (so the icon can be dragged off-screen) and never re-clamps stored iconOffset when screenBounds shrinks on rotation/resize. |
| B3-139 | bug | MainActivity.kt:164 | CONFIRMED | the outer tap pointerInput can still deliver onClick after a short drag consumed by the inner node, and raw pointer input exposes no Role.Button semantics so TalkBack cannot activate the only nav control. |
| B3-140 | bug | MainActivity.kt:144 | CONFIRMED | navigate("settings") lacks launchSingleTop while the dashboard branch (:141) has it, so tapping the icon from a deep settings stack pushes a duplicate settings destination with double-back behavior. |
| B3-142 | bug | DnsModeDialog.kt:62 | CONFIRMED | plain clickable plus a Check icon with contentDescription=null exposes no selected state or Role.RadioButton, so TalkBack cannot tell which DNS mode is active. |
| B3-146 | bug | FloatingNavIcon.kt:52 | CONFIRMED | Debounce uses `System.currentTimeMillis()` wall clock, which jumps with NTP/manual clock changes; monotonic `elapsedRealtime()` with a -1 sentinel is required. |
| B3-147 | bug | SettingsStatusRow.kt:35 | CONFIRMED | Two Texts with `SpaceBetween`+fixed Spacer and no `maxLines`/`overflow`; raw `s.message` is passed as value in DomainListSettingsScreen.kt:214-217, so long errors clip/overflow. |
| B3-149 | bug | LocaleManager.kt:34 | CONFIRMED | For LANGUAGE_SYSTEM it calls `config.setLocale(Locale.getDefault())`, which collapses the system LocaleList to one locale and uses the JVM default; applied at SshInjectorApplication.kt:27, losing secondary-locale fallbac |
| B3-152 | bug | KeyManagerScreen.kt:441 | CONFIRMED | `viewModel.deleteKey()` returns Unit with no result (KeyManagerViewModel.kt:124-127) yet `key_deleted` snackbar is unconditional; `SshKeyManager.deleteKey` ignores File.delete() results and can throw KeyStoreException on |
| B3-154 | bug | KeyManagerViewModel.kt:46 | CONFIRMED | replay=0 + `tryEmit` on a suspended snackbar collector (KeyAddScreen.kt:60-62) drops the second back-to-back error; a single early event is buffered but further ones are lost. |
| B3-155 | bug | KeyAddScreen.kt:64 | CONFIRMED | `_success` is a replay-less SharedFlow emitted from viewModelScope (VM:50,86,102,117) while the collector lives only in composition, so a teardown/rebuild in the gap loses the navigation signal after the key is created. |
| B3-156 | security | KeyAddScreen.kt:55 | CONFIRMED | Raw pasted PEM is held in a plain `remember` state, only written at lines 196-197 and never cleared, so private-key plaintext lingers after import or dialog dismissal. |
| B3-158 | bug | DashboardScreen.kt:1144 | CONFIRMED | `Color.White` foreground sits on `dnsLocalDirect` (#9E9E9E/#BDBDBD) and `dnsWhitelist` (#00BCD4/#4DD0E1) from ExtendedColors.kt:26-38, ~1.7-2.8:1 contrast, far below 4.5:1. |
| B3-160 | bug | MultiExitViewModel.kt:123 | CONFIRMED | The combined Room/DataStore flow is collected with no `.catch`; any upstream error terminates the collector while `loading` starts true (line 54) and is cleared only in `buildState`, leaving permanent loading. |
| B3-161 | bug | MultiExitViewModel.kt:194 | CONFIRMED | The cap is checked against published state before `viewModelScope.launch`, and `ProxyExitRepository.create` (lines 50-72) enforces no limit, so two quick taps can insert a 5th/6th exit. |
| B3-162 | bug | MultiExitViewModel.kt:288 | CONFIRMED | `text.contains("constraint", ignoreCase=true)` also matches FOREIGN KEY/NOT NULL failures, contradicting its own KDoc (lines 282-284) and reporting "name taken" for unrelated errors. |
| B3-163 | bug | MultiExitViewModel.kt:173 | CONFIRMED | `setEnabled`/`setFailoverEnabled` launch DataStore writes plus `routingTableStore.refresh()` with no try/catch (unlike `rewriteRules` at 269-277), so an IO failure escapes viewModelScope and crashes. |
| B3-164 | bug | MultiExitRulesScreen.kt:257 | CONFIRMED | `onTextChange = viewModel::updateText` and `applyImportedText` (line 153) never clear screen-local `testResult` (line 86), so a stale test evaluation persists after edits/mode switches. |
| B3-165 | bug | MultiExitRulesScreen.kt:130 | CONFIRMED | `runCatching{...}.isSuccess` in the composition-scoped launch swallows CancellationException and still shows an "export failed" Toast; the import launcher (line 148) uses the same pattern. |
| B3-166 | bug | MultiExitScreen.kt:415 | CONFIRMED | `nameOk = ExitId.isValid(name) && name != current` also drives `isError`, so opening rename with an unchanged valid name immediately shows the red "invalid" state. |
| B3-167 | bug | MultiExitScreen.kt:97 | CONFIRMED | `clearMessage()` runs only after suspending `showSnackbar`; cancellation leaves `state.message` set, so the stale snackbar re-shows on re-entry. |
| B3-168 | bug | MultiExitScreen.kt:469 | CONFIRMED | `serverId` is initialized once from `servers.firstOrNull()` with no revalidation when servers arrive later; confirm stays disabled (`serverId != 0L`) with a "—" label. |
| B3-169 | bug | MultiExitScreen.kt:386 | CONFIRMED | Rename/delete buttons are always enabled even with `row.runtime.activeConnections>0`; `renameExit` (VM:208-230) never calls `onExitDisabled` while runtime is keyed by exit name (VM:157), orphaning the running pool. |
| B3-170 | bug | ServerEditViewModel.kt:38 | CONFIRMED | replay=0 `tryEmit` flows drop back-to-back `_error`/`_message` events when the snackbar collector is suspended in `LaunchedEffect` (ServerEditScreen.kt:128-138). |
| B3-171 | bug | ServerEditViewModel.kt:58 | CONFIRMED | DataStore `mtu/keepAlive/enableIPv6` combine is collected with no `.catch`; a read/corruption IOException escapes viewModelScope and permanently kills the global-override collector. |
| B3-174 | bug | ServerEditViewModel.kt:156 | CONFIRMED | `delete()` launches `serverDeleter.delete()` with no try/catch (unlike `save()` at 136-145); a Room/keystore failure crashes and `onDone()` never fires. |
| B3-175 | bug | ServerEditViewModel.kt:108 | CONFIRMED | Blocking Keystore `generateKeyPair` (biometric possible) runs on viewModelScope's Main dispatcher and the alias from `System.currentTimeMillis()` collides for same-millisecond generations. |
| B3-176 | bug | MultiExitRulesViewModel.kt:125 | CONFIRMED | Whole-state `mutableState.value = recompute(...)` can overwrite fresher `exits/knownExits` already written by the `allExitsFlow` collector (lines 131-147, which correctly uses `update`). |
| B3-177 | bug | ServerListScreen.kt:147 | CONFIRMED | `servers` starts as `emptyList()` with no loading flag in ServerListViewModel (line 36), so the first frame renders the "no servers" empty state before Room emits. |
| B3-178 | bug | ServerListScreen.kt:86 | CONFIRMED | Effect clears `connectingServerId` whenever `server.isActive==true`, but `isActive` is the default-server flag (ServerListViewModel.kt:102-107), so connecting to the default server loses its spinner immediately; duplicat |
| B3-179 | bug | ServerFormValidator.kt:51 | CONFIRMED | `isValidIpv6` strips `%zone` before `getByName`, so `fe80::1%wlan0` passes, and `getByName("[::1]")` is also accepted (JDK17 test returns Inet6Address), so both non-canonical forms are persisted verbatim. |
| B3-182 | bug | ServerEditScreen.kt:84 | CONFIRMED | Form fields use plain `remember` (not `rememberSaveable`) and `LaunchedEffect(serverId)` (lines 107-121) rewrites them from the DB after recreation, silently discarding unsaved edits. |
| B3-183 | bug | ServerEditScreen.kt:206 | CONFIRMED | Save never clears the fingerprint on host/port change; `mergeForEdit` explicitly carries `hostKeyFingerprint` over (ServerRepository.kt:95-96,102-117), so the new host is validated with the old key (CHANGED). |
| B3-184 | bug | ServerWizardScreen.kt:116 | CONFIRMED | Outer step Column has only `fillMaxSize`/padding, and `ServerInfoStep` (268-271)/`LoginCredentialsStep` (342-345) have no `verticalScroll` (only ProvisioningStep at 393), so Next/Start can be pushed off-screen with keybo |
| B3-185 | bug | ServerWizardScreen.kt:511 | CONFIRMED | `Tampered` branch renders only an error text with no retry button although `ServerWizardViewModel.retry()` handles Tampered (lines 121-123), leaving no escape except discarding the wizard. |
| B3-186 | bug | AdBlockSettingsScreen.kt:197 | CONFIRMED | Loading branch passes `settings_ad_block_refresh_now` ("立即刷新") as the status value; no `settings_ad_block_status_loading` string exists in values/strings.xml (only `_loaded`/`_failed`). |
| B3-187 | bug | AdBlockSettingsScreen.kt:53 | CONFIRMED | Draft uses plain `remember` (lost on rotation) and `LaunchedEffect(rules)` overwrites it when init `loadInitialRules()` emits (VM:67,84) and when `setRules` normalizes trailing newlines (VM:93-96). |
| B3-189 | bug | ServerListViewModel.kt:51 | CONFIRMED | `delete`/`setActive`/`toggleDefault` launch Room/Keystore work with no try/catch (unlike `connect` at 77-99), so exceptions crash the app without a retryable message. |
| B3-190 | bug | ServerListViewModel.kt:47 | CONFIRMED | `allServersFlow.collect` has no `.catch`; the flow maps `toDomain(credentialCrypto)` with Keystore decryption (ServerRepository.kt:38-43), so one bad row permanently kills the collector. |
| B3-191 | bug | ServerListViewModel.kt:68 | CONFIRMED | `toggleDefault` performs a non-atomic read of `getServerById` (which also decrypts the password) then writes; rapid taps see stale `isActive` so the toggle appears stuck. |
| B3-193 | security | ServerWizardViewModel.kt:76 | CONFIRMED | _loginPassword is never cleared on success/save/onCleared, so the plaintext credential stays in a public StateFlow (collected by ServerWizardScreen:73) for the whole ViewModel lifetime. |
| B3-196 | bug | AdBlockSettingsViewModel.kt:79 | CONFIRMED | catch (e: Exception) in loadInitialRules also swallows CancellationException, and any real read failure yields null → _rulesText empty, so a later setRules(empty) persists null and wipes saved rules. |
| B3-199 | bug | AppUidLabels.kt:35 | CONFIRMED | getPackagesForUid(uid)?.firstOrNull() picks an arbitrary package for shared uids such as 1000 and permanently caches its label, contradicting the KDoc that shared uids degrade to `uid N` (singleOrNull would). |
| B3-200 | bug | DomainListSettingsViewModel.kt:32 | CONFIRMED | setDomainListUrl writes the raw value while SettingsDataStore.domainListUrl (line 164) falls back only when the key is null, so blank persists "" and DomainListManager.update() calls fetch("") (lines 142-143) and every r |
| B3-201 | bug | DomainListSettingsViewModel.kt:30 | CONFIRMED | updateList launches an unguarded coroutine per tap (button disable is recompose-based) so two taps run DomainListManager.update() concurrently with two network fetches, file writes and _state races; runCatching is redund |
| B3-202 | bug | DomainListSettingsScreen.kt:54 | CONFIRMED | `remember { mutableStateOf(domainListUrl) }` loses an unsaved draft on rotation/process death and LaunchedEffect(domainListUrl) restores the persisted value; rememberSaveable would preserve it. |
| B3-203 | bug | DomainListSettingsScreen.kt:125 | CONFIRMED | Save passes urlInput.trim() unconditionally (blank allowed) and only calls setDomainListUrl, with no http(s) validation and no refresh, so the status card keeps the previous source/rule count after a URL change. |
| B3-204 | bug | DomainStatsView.kt:35 | CONFIRMED | sortRows uses a single key with no tie-break while DomainStatsStore.snapshot() iterates ConcurrentHashMap values (line 217, unordered), so equal-key rows reshuffle on each periodic refresh. |
| B3-206 | bug | DomainStatsScreen.kt:217 | CONFIRMED | export runs in composable-bound scope.launch and exportCsv's `catch (e: Exception)` (DomainStatsViewModel:525) swallows CancellationException on navigation away, showing MSG_EXPORT_FAILED even when the file was written,  |
| B3-207 | bug | HelpScreen.kt:101 | CONFIRMED | query and expanded use plain remember, so search text and the expanded card reset on rotation/theme change or process death, unlike the project's rememberSaveable pattern. |
| B3-208 | bug | HelpScreen.kt:107 | CONFIRMED | filtering checks only query.isBlank() and never trims before contains(), so a leading/trailing space from the soft keyboard makes every entry fail to match. |
| B3-209 | bug | LogViewModel.kt:242 | CONFIRMED | catch (e: Exception) converts CancellationException into Result.failure; the same pattern exists in DomainStatsViewModel.resolveRealIp/exportCsv and SuggestionReviewViewModel.applySelected/undo while sibling entry points |
| B3-210 | bug | LogViewModel.kt:238 | CONFIRMED | the MediaStore Downloads row is inserted before openOutputStream/write, without IS_PENDING or a failure-path delete, so a write failure or cancellation leaves a 0-byte/truncated file (same in DomainStatsViewModel:517-522 |
| B3-212 | bug | DomainStatsViewModel.kt:406 | CONFIRMED | clear() resets only rows/total/trimmed while routingSuggestions, domainExits, appLabels, marks and membership remain derived from cleared rows, so suggestion cards and app headers keep showing stale data. |
| B3-214 | bug | DomainStatsViewModel.kt:483 | CONFIRMED | guard checks only _state.value.appUidProbe, which is set at the coroutine's end, so a second tap during the probe launches a second probe; vpnController.appUidDiagnostics() (line 488) is also outside any try/catch. |
| B3-218 | bug | ResourceProfileScreen.kt:658 | CONFIRMED | valueRange 5f..maxPercent.toFloat() with maxPercentFor returning MIN_PERCENT=5 (CategoryQuotaMath.kt:32/40) gives an empty range that Slider rejects; the generic helper at line 638 also computes steps as `coerceAtLeast(0 |
| B3-219 | bug | ResourceProfileScreen.kt:299 | CONFIRMED | the picker always builds a blank AppLimitUi (category=null, maxConns=-1) even for apps already limited, and AppLimitDialog.save passes clearCap=conns.isBlank()=true (line 418), so saving wipes the existing cap/category o |
| B3-220 | bug | SettingsViewModel.kt:98 | CONFIRMED | setMtu/KeepAlive/EnableIPv6 only write DataStore whereas setDnsMode issues ACTION_REBUILD (lines 112-120), and no UI hint says MTU/IPv6 changes take effect only after reconnect, so the UI can show 576 while the link stil |
| B3-222 | bug | SuggestionReviewScreen.kt:82 | CONFIRMED | consumeTransient() clears appliedCount/undone/failed together, so one Snackbar's effect resets another pending transient key and cancels its LaunchedEffect (e.g. applied-count dismissal wipes a concurrently set failed fl |
| B3-223 | bug | SuggestionReviewViewModel.kt:118 | CONFIRMED | undo() only calls applier.restore(token) and never re-inserts suggestions removed in applySelected (line 105), so after apply→undo the review list is empty and those entries cannot be re-applied. |
| B3-224 | bug | InstalledAppsSource.kt:35 | CONFIRMED | cached.isNotEmpty() is the loaded sentinel, so a legitimate empty PackageManager result is never cached and every load() within the 5-minute window rescans the device. |
| B3-225 | bug | InstalledAppsSource.kt:39 | CONFIRMED | getInstalledApplications has no try/catch, so SecurityException/DeadSystemException escapes WhitelistViewModel.loadApps (lines 87-90) as an uncaught coroutine exception with no error state, leaving the screen stuck loadi |
| B3-227 | bug | WhitelistViewModel.kt:87 | CONFIRMED | loadApps has no try/catch and no in-flight job dedup: a PackageManager throw escapes viewModelScope as an uncaught exception and _appsLoaded stays false forever, and overlapping loads can write out of order. |
| B3-228 | bug | WhitelistViewModel.kt:73 | CONFIRMED | togglePackage, setPackagesEnabled and the init collector each launch independent coroutines with no shared lock, so a single remove can commit before a batch insert and be silently re-added. |
| B3-231 | bug | WhitelistScreen.kt:226 | CONFIRMED | the refresh IconButton calls viewModel.refreshApps() directly, bypassing loadApps()'s checkPermission() and rememberClickGuard, so permission loss is never surfaced and a double tap triggers two full package scans. |
| B3-232 | bug | WhitelistScreen.kt:362 | CONFIRMED | "All" shows filteredApps.size and "System" filteredApps.count (both shrink in SELECTED mode) while "Selected" shows enabledPackages.size (ignores search/hideSystemApps), so counters depend on the active chip. |
| B3-233 | bug | WhitelistScreen.kt:137 | CONFIRMED | permission is checked once in LaunchedEffect(Unit) with no lifecycle observer, so returning from Settings after granting QUERY_ALL_PACKAGES keeps showing PermissionRequestScreen until the user taps refresh. |
| B3-235 | bug | ResourceProfileViewModel.kt:315 | CONFIRMED | `current` is captured at line 282 before many suspend writes, then `_state.value = current.copy(analysisUndo = undo)` clobbers any concurrent state update such as a parallel analyze() report. |
| B3-236 | bug | ResourceProfileViewModel.kt:270 | CONFIRMED | analyze() passes am?.memoryClass ?: 256 while recommendedTierForDevice (line 456) uses am?.largeMemoryClass ?: 512, so the advisor and the applied default tier can disagree on the same device. |
| B3-237 | bug | MainViewModel.kt:260 | CONFIRMED | getDeviceIpv4 skips only loopback/down interfaces and can return the TUN's 10.x address, while getDeviceIpv6 (lines 280-284) explicitly excludes tun/vpn interfaces. |
| B3-238 | bug | MainViewModel.kt:440 | CONFIRMED | no guard for wallDeltaMs <= 0, so two samples in the same millisecond make 0f/0f = NaN and String.format renders "NaN%". |
| B3-239 | bug | MainViewModel.kt:734 | CONFIRMED | readProcessCpuUsage()'s return value is discarded while still advancing lastCpuTime/lastCpuTimeRead, so the next 5s timer sample covers a tiny interval and reports inflated CPU. |
| B3-241 | bug | MainViewModel.kt:363 | CONFIRMED | peak-rate sampling and connectedDuration use wall-clock System.currentTimeMillis (:363, :394), so a backward clock jump makes span negative/stalls sampling; the same file already uses SystemClock.elapsedRealtime() for CP |
| B3-242 | bug | DomainListManager.kt:157 | CONFIRMED | `catch (e: Exception)` in suspend update() catches CancellationException from withContext and converts it to DomainListState.Error (:158), which nulls matcher (:75-76); VpnController launches this update fire-and-forget  |
| B3-243 | bug | DomainListManager.kt:69 | CONFIRMED | the init launch has no try/catch around loadFromDisk()'s file.readText() (:126) or settings flow, so a disk failure leaves _state=Idle forever, matcher null, and matches() false for every base rule with no user feedback. |
| B3-244 | bug | AdBlockManager.kt:94 | CONFIRMED | refreshOnce fetches only when cache age ≥ CACHE_INTERVAL_MILLIS = 3 days (:201) while the UI promises "自动拉取间隔（5–1440 分钟）" and the loop waits that setting (:66-71), so any interval under 3 days never causes a fetch. |
| B3-245 | bug | AdBlockManager.kt:62 | CONFIRMED | the SupervisorJob launch has no try/catch around loadFromDisk() or settings.adBlockRemoteUrl.first() (both can throw), so an exception kills the while(true) refresh loop silently for the rest of the process. |
| B3-247 | bug | Daos.kt:65 | CONFIRMED | insertOrUpdateAndActivate ignores @Update's affected-row count, so a row deleted after ServerRepository's pre-transaction getByIdBlocking (:80-82) makes update() a no-op while setActive(id) deactivates every server and t |
| B3-250 | bug | ServerProvisioner.kt:189 | CONFIRMED | uploadAndVerifyScript never checks upload.exitCode; execSingleShot returns exitCode=-1 with empty stdout on transport/auth failure (JschSshClient.kt:1938-1940), so remoteHash==null is reported as Outcome.TamperDetected — |
| B3-251 | bug | ServerProvisioner.kt:207 | CONFIRMED | all three privilege probes collapse any exec failure (exitCode=-1 on connection/auth error) into "no root/sudo", so an unreachable host or wrong password yields LocalOnly("账户无 root/sudo 权限") instead of a retryable Failed |
| B3-254 | bug | BiometricAuth.kt:84 | CONFIRMED | getOrCreateBiometricSecretKey returns the existing key even after enrollment invalidation (:101-102), cipher.init throws KeyPermanentlyInvalidatedException, and this catch only calls onCancelled without deleting/recreati |
| B3-255 | bug | NavGraph.kt:96 | CONFIRMED | popUpTo("dashboard") { inclusive = true } destroys the existing Dashboard entry while DashboardScreen obtains MainViewModel via hiltViewModel() (:108), so the VM is recreated and pendingConnectServerId/vpnPermissionInten |
| B3-256 | bug | KeyManagerScreen.kt:409 | CONFIRMED | importedKey/importIsPublic are screen-level remember state (:87-88) fed to ImportKeyDialog and never cleared on confirm or dismiss, so raw PEM stays in memory and is pre-filled when the dialog reopens. |
| B3-260 | bug | KeyManagerViewModel.kt:124 | CONFIRMED | deleteKey calls blocking keyManager.deleteKey and refresh() synchronously on the caller thread (Main) with no try/catch, so a Keystore error crashes the app. |
| B3-261 | bug | KeyManagerViewModel.kt:129 | CONFIRMED | deleteAllKeys likewise performs unguarded synchronous blocking Keystore work on Main with no _error surface and no awaited refresh. |
| B3-262 | bug | KeyManagerViewModel.kt:56 | CONFIRMED | refresh() has no outer try/catch, so a failing listKeyAliases() escapes viewModelScope, and the inner per-key catch (:66-68) silently drops corrupt/locked keys with no log. |
| B3-263 | bug | MultiExitViewModel.kt:167 | CONFIRMED | buildState runs on Dispatchers.Default (:122) yet reads mutableState.value.message and collect (:123) writes the whole state, so a message set by setEnabled/addExit/clearMessage on Main between compute and collect is los |
| B3-265 | bug | ServerEditViewModel.kt:97 | CONFIRMED | resetHostKey performs blocking known_hosts file removal and DB fingerprint reset on Main with no try/catch, and if the DB step throws the known_hosts key is already deleted, leaving the inconsistency this method is meant |
| B3-266 | bug | MultiExitRulesViewModel.kt:116 | CONFIRMED | the init load has no try/catch, so a DataStore/Room failure or installedAppsSource.load() throw leaves loading=true (or appsLoading=true) forever with no error state. |
| B3-268 | bug | ServerListScreen.kt:192 | CONFIRMED | isActive is the default-server flag (ServerListViewModel.kt:104) and stays set after disconnect, so the card still renders Current/Disconnect and tapping it calls disconnect, leaving no way to reconnect that server from  |
| B3-269 | bug | ServerFormValidator.kt:46 | CONFIRMED | hostError trims internally (ServerFormValidator.kt:46) but the edit screen persists the raw `host` state, unlike the wizard which trims at submit (ServerWizardViewModel.kt:147), so " example.com " is saved with whitespac |
| B3-270 | bug | AdBlockSettingsScreen.kt:160 | CONFIRMED | the digits-only branch updates intervalInput without setRefreshInterval so LaunchedEffect(refreshInterval) (:70-71) never re-syncs the unpersisted digits, while each intermediate digit writes/clamps DataStore and rewrite |
| B3-271 | bug | ServerListViewModel.kt:113 | CONFIRMED | vpnState is a StateFlow checked immediately, so a stale Connected/Failed from another attempt clears the new server's spinner, and finally only compares _connectingServerId (:121) so an A→B→A sequence lets an old watchdo |
| B3-272 | bug | ServerWizardViewModel.kt:138 | CONFIRMED | onCleared deletes provisionAlias while _saved is still false, but save() flips _saved only after the suspend repository write (:266-286), so leaving mid-save can delete the key referenced by a committed server row. |
| B3-273 | bug | AdBlockSettingsViewModel.kt:87 | CONFIRMED | setQuery lowercases the value the screen binds directly to the search field (AdBlockSettingsScreen.kt:220), so uppercase input is rewritten on every keystroke. |
| B3-274 | bug | DomainStatsViewModel.kt:213 | CONFIRMED | refresh() has no try/catch around store.snapshot()/computeMembership and clears loading only on success (:230), so a throw escapes viewModelScope and leaves the screen stuck loading. |
| B3-276 | bug | SettingsScreen.kt:104 | CONFIRMED | the probe draft sync effect is keyed only on probeUrl and guarded by !probeFocused, so blur never validates/persists/reverts the draft despite the comment claiming blur sync; only the explicit save icon commits (:309-323 |
| B3-277 | bug | SettingsViewModel.kt:112 | CONFIRMED | unlike MainViewModel.applyDnsMode's isConnected guard (:554-573), setDnsMode always sends ACTION_REBUILD; SshVpnService returns START_STICKY (:413) while rebuildVpnInterfaceInternal early-returns with currentServer==null |
| B3-278 | bug | SuggestionReviewViewModel.kt:115 | CONFIRMED | undo() neither checks applying nor clears undoToken, so a double/re-entrant call restores the same stale snapshot and can race an in-flight applySelected, overwriting newer rule edits. |
| B3-279 | bug | InstalledAppsSource.kt:34 | CONFIRMED | there is no mutex and cached/loadedAt are two independent @Volatile fields, so concurrent Whitelist/MultiExit loads duplicate the full PackageManager scan and a reader can combine the older cached list with a newer times |
| B3-280 | bug | WhitelistScreen.kt:103 | CONFIRMED | manifest declares QUERY_ALL_PACKAGES (AndroidManifest.xml:21) so getInstalledApplications won't throw SecurityException and catch(_:Exception){true} fails open, making the permission UI unreachable; the full scan also ru |
| B3-281 | bug | WhitelistScreen.kt:639 | CONFIRMED | app.name.first() throws NoSuchElementException when getApplicationLabel returns an empty label (name built at InstalledAppsSource.kt:47), crashing the whitelist list. |
| B3-282 | bug | ResourceProfileViewModel.kt:410 | CONFIRMED | refresh() builds a fresh ResourceUiState without analysis/analysisUndo, so applyAnalysis's snapshot at :315 is immediately erased and undoAnalysis's `?: return` (:322) makes the Undo button unreachable. |
| B3-283 | bug | MainViewModel.kt:670 | CONFIRMED | the 3s force-disconnect fallback keys off the mutable display string connectionStatus, which refreshNetworkInfo overwrites with state.status.name (:763) and observeVpnState also writes (:339), so a stale emission suppres |
| B3-284 | bug | DomainListManager.kt:139 | CONFIRMED | update() sets Loading before try and matcher reads only Ready (:75-76), so during every refresh (and permanently after a failed refresh sets Error) matches() falls back to overlay only and all gfwlist base rules stop mat |
| B3-285 | bug | MigrationSql.kt:22 | CONFIRMED | M3_4 uses ALTER TABLE ... DROP COLUMN (SQLite 3.35+) while the file/test baseline is Android 13 = SQLite 3.32 (MigrationSqlTest.kt:16-18) and the syntax guard covers only M5_6/M6_7 (:153), so upgrading an old v3/v4 datab |
| B3-286 | bug | ServerWizardViewModel.kt:215 | CONFIRMED | getPublicKey(alias) sits outside the try/catch (:203-214) and SshKeyManager.getPublicKey calls error() when the key/certificate is missing (:497-500), so the exception escapes viewModelScope and strands the wizard on PRO |


## 最终总计（以落盘逐条结果为准，覆盖上文阶段性统计）

三批共 **627 条 findings**（222 + 118 + 287），全部逐条读代码核实，**未按严重度或条数丢弃**：

| 结论 | 数量 | 说明 |
|---|---|---|
| CONFIRMED | **328** | 含真实 bug，也含已确认但非功能性问题（死代码/文档漂移/性能微优化/样式），全部列出 |
| NEEDS_VERIFY | **150** | 需运行时、并发交错或真机/设备证据，已写明缺什么证据 |
| FALSE_POSITIVE | **149** | 附代码、Kotlin/API 语义或 AGENTS 不变量的反证；第三批含 OCR 臆造路径 |
| 合计 | **627** | 328 + 150 + 149 |

其中 **功能性 bug（OCR 类别 bug/security 且 CONFIRMED）共 225 条**：第一批 61（含 high/critical 15）、第二批 26、第三批 138。其余 CONFIRMED 为非功能性问题，保留在清单中，不声称它们是 bug，也不因"条数多"而删除。

本轮 OCR 扫描的工具侧问题（正则失败、臆造文件路径）已通过"核实阶段先检查文件是否存在"处理；这些失败不影响已核实结论，但说明原始报告必须逐条验证，不能直接当 bug 清单使用。
