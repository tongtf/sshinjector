# 2026-12-05 全量缺陷修复后回归审计报告

## 1. 结论摘要

- 扫描范围：`app/src/main` 全量（OCR 默认排除测试源码），共 **627** 条原始发现。
- 人工复核：**328 CONFIRMED / 150 NEEDS_VERIFY / 149 FALSE_POSITIVE**，其中功能性缺陷 **225** 条。
- 修复：22 个提交（20 个并行滚动批次 + 2 个回归修复批次），覆盖数据面、DNS/路由、SSH/密钥、Room/仓库、UI/ViewModel、服务编排与测试门禁。
- 当前质量门禁：
  - `testDebugUnitTest`：**927 个用例，0 失败，0 跳过**
  - `ktlintCheck` / `detekt` / `lintDebug`：通过
  - 覆盖率：**31.35%**（35 个包；`domain.vpn` 等关键包保持绝对下限）
  - 变异冒烟：**11/11 变异被对应用例捕获**（`scripts/mutation_smoke.py`）
- 回归审计：对修复 diff 做了 4 个分区的独立复审，发现并修复 **1 个 HIGH、8 个 MEDIUM、若干 LOW** 回归；复审过程中还发现并修正了修复代码自身引入的 1 个逻辑错误（`SessionTeardown` 的 Elvis 短路导致取消后的清理步骤被跳过）。

## 2. 测试有效性审计方法

不是只看条数，使用四层证据：

1. **真实数据面不变量**：背压/回程窗口/SYN-ACK 选项/关闭语义/假 IP 生命周期/粘包定界/DNS 会话代际等由确定性单测或属性测试钉住。
2. **变异冒烟**：在临时 worktree 定点改坏 11 处关键逻辑，断言对应用例必须变红；锚点找不到也算失败，随重构强制更新。
3. **黄金/属性测试**：`DataPlaneSnapshotTest` 逐字节 golden；`PacketChecksumPropertyTest` 固定种子 500+400 组随机包；查询 ID 10k 次恒在 1..65535。
4. **测试卫生门禁**：`TestHygieneTest` 禁止恒真断言、自比较、裸 `assert`、`@Ignore`、`Assume.`、`runCatching{...}.isSuccess`。

审计结论：数据面不变量测试是真实有效的；编排/UI 层原先大量空白，已在本轮补上关键纯策略测试（重连退避、连接意图、清理顺序、路由决策、资源配额、统计聚合等），但 Compose 屏幕与 `SshVpnService` 全状态机仍主要依赖真机验收清单。

## 3. 回归审计发现与处置

### 3.1 HIGH

| 文件 | 问题 | 处置 |
|---|---|---|
| `data/remote/ssh/JschSshClient.kt` | `findHostLine` 吞掉所有读异常返回 null，`known_hosts` 不可读被当成“未知主机” → 静默 re-TOFU 并重写文件，绕过指纹固定 | 仅“文件不存在”返回 null；读写/权限等 IOException 原样上抛，KEX fail-closed。新增“known_hosts 是目录”用例断言不返回 OK |

### 3.2 MEDIUM

| 文件 | 问题 | 处置 |
|---|---|---|
| `domain/vpn/StageHealthEvaluator.kt` | 新增的“错误应答 ≥ 成功应答”FAIL 分支没有 `queries >= MIN_DNS_QUERIES` 门槛，稀疏单次 DNS 失败会降级 | 补门槛；新增 1/1/1 为“无信号”、≥3 错误仍降级的用例 |
| `domain/vpn/AppUsageStore.kt` | flush 取消时只回填当前 uid，已 drain 的剩余行丢失 | 取消时回填当前及所有未处理 uid；新增两 uid 取消回填用例 |
| `data/local/AdBlockManager.kt` | 刷新被取消时状态永久停在 Loading → `currentRules()` 为 null，远程规则静默失效 | 记录刷新前状态，取消时恢复后原样上抛；启动读盘与刷新同锁 |
| `data/local/DomainListManager.kt` | 同上，设置页永久 Loading | 记录/恢复刷新前状态；init 的取消也原样上抛 |
| `domain/vpn/SessionTeardown.kt` + 调用方 | 清理中途的取消会跳过停隧道/清预算/关流；非用户断开的兜底又因 `isRunning=false` 早退 → 泄漏 | 全部步骤在 `NonCancellable` 内执行，记录第一个 CE，最后上抛；单测断言所有步骤都执行 |
| `ui/screen/server/ServerEditViewModel.kt` | 指纹查询每次新协程且无代际，重叠请求会显示另一台主机的指纹，甚至把“重置指纹”后的值复活 | 请求代际 + 只写最新结果；`resetHostKey` 同步使在途请求失效 |
| `ui/screen/routing/MultiExitViewModel.kt` | `deleteExit` 缺少 `isExitBusy` 守卫（rename 有），对话框打开期间新建的连接会被孤儿化 | 删除前同样守卫；失败/活跃连接分别提示（四语新增 2 个字符串） |
| `vpn/SshVpnService.kt` | 切换请求在 `switchServer` 释放锁后、`autoReconnect` CAS 失败时仍被丢弃；失败重连路径又清空 `pendingSwitch` | `autoReconnect` 返回是否抢到 CAS；`performSwitch` 在锁内重查/排队或重试一次；仅用户主动断开清 `pendingSwitch` |

### 3.3 LOW（本轮已修）

- `TunWriter.writeOne`：部分批写失败时，已成功写出的前缀没有计数 → 已按“成功前缀计数 + 失败回调”修正，新增用例。
- `DnsInterceptor`：protect 失败把空报文喂给解析器，产生虚假的“DNS 响应解析失败/应答错误”归因 → 改走 `abortPendingQuery` + SERVFAIL，不再污染故障归因。
- `RoutingProbe`：`[::]` 绕过 IPv4 占位地址跳过，过宽 IPv6 规则可伪造命中 → 拒绝 any-local。
- `RoutingTableStore.refresh`：读失败静默返回旧状态 → 打一条带静态节流键的 INFO。
- `SshKeyManager`：64KB 导入上限只在读时校验，导入可落盘超大 PEM → 导入/持久化前校验。
- `ServerRepository`/`Dao`：换端点后的指纹清空是事务后第二次写，可能被并发 TOFU 复活 → 清空并入 `insertOrUpdateAndActivate` 事务。
- `ServerRepository`：仅按 `enc:v1:` 前缀判定密文，前缀开头的明文会存成不可解密 → 改为“前缀 + 实际可解密”判定；新增两类用例。
- `AppMetrics.record`：已存在键的无锁快路径可在 `resetSession` 后把旧会话键插回 → 累加/插入都放入同一临界区；新增并发 reset 用例。
- `SuggestionReviewScreen`：`consumeTransient` 早于 Snackbar，旋转会永久丢失 Undo 入口 → Snackbar 结束后再消费。
- `AdBlockSettingsScreen`：返回键丢弃正在输入的刷新间隔 → onPause/onDispose 也提交。
- `SettingsStatusRow`：标签被强制 1 行截断 → 放宽到 2 行。
- `Whitelist`：扫描失败静默显示空状态 → 保留旧列表并显示重试横幅（四语）。
- `AndroidKeyStoreIdentity`：ECDSA 坐标超长时截断低字节生成错误签名 → 改为明确抛错。
- `TestHygieneTest`：跨行正则不匹配嵌套大括号 → 恢复原单行正则；`AppCategoryRulesTest` 更名并补系统 uid 回退用例；`AdBlockManagerTest` 补“内容错误保留缓存”分支；`DomainListManagerTest` 更新失效注释。

## 4. 仍然保留 / 需真机验证

- `MainActivity` 悬浮导航图标位置仍以像素持久化：旋转后可能被夹到边缘，属于纯 UI 低危，未在无设备环境改动。
- `AdBlockManager` 缓存“内容 + 校验和”两次写仍非严格原子（未采用临时文件 rename）；已通过同锁 + 单次读校验降低风险，崩溃窗口仍可能丢弃缓存并回退内置清单。
- `ServerRepositoryTest` 对 DAO 事务合并使用 mock 语义，DAO 合并顺序仍建议补一次 `androidTest` 集成用例。
- Compose 屏幕布局、`SshVpnService` 全状态机、真机网络切换/锁屏重连、bio-metric 流程仍以 `docs/specs/2026-10-18-device-verification-checklist.md` 为准。
- 原 627 条中的 150 条 NEEDS_VERIFY 与 149 条 FALSE_POSITIVE 未被当作缺陷修改；其中需要设备/服务端证据的项保留在 triage 文档，不靠猜测改代码。

## 5. 真机日志复核（2026-12-06）

Release 1.3.6 真机日志（07:39–07:40）复核结果：

- **07:40:02 连上 10s 后无故“物理网络可用 → 2s 后自动重连”**：确认是启动期系统网络校验
  晚于 SSH 建连完成。注册回调时没有把“当前承载 VPN 的物理网络”预置进 `validatedNetworks`，
  校验完成后的 `onCapabilitiesChanged(VALIDATED)` 被当成新网络。已修：注册时预置当前物理
  网络 id（VPN 活动时从 `allNetworks` 里排除 VPN 选取 Wi-Fi/蜂窝），只抑制同一网络的首次
  校验回调；真正的新网络 id 不同，仍会触发重连。
- **07:40:26 `SSH 会话创建失败 · pool-1 — Auth fail for methods 'publickey'`**：3 条池会话
  使用同一把公钥，2 条成功、1 条被服务端拒绝，指向服务端瞬时限制/连接抖动而非应用密钥错误。
  本次“无故重连”会额外制造 3 条新会话，已修；若复现，查服务端 `sshd` 日志中的
  `Failed publickey` / `maximum authentication attempts` / `MaxStartups`。
- **07:40:40 单条 `www.google.com:443` 零回程（上行 534B / 下行 0B / 存活 347ms，
  客户端 RST/FIN）**：同一时间其它 Google 域名与另一条 `www.google.com` 连接均正常，
  更像浏览器连接竞速中取消的备用连接，或远端单个 IPv4 端点无响应。单次不按本栈故障处理；
  若同一域名反复出现，按 AGENTS 的 `gai.conf`/IPv4 黑洞排查流程在 VPS 侧复核。
- **UDP 443 丢弃**：QUIC 未实现，按既有降级策略由客户端回退 TCP，属预期。

## 6. 证据与复现

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew testDebugUnitTest ktlintCheck detekt lintDebug
python3 scripts/check_test_baseline.py
JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew createDebugUnitTestCoverageReport -Pcoverage
python3 scripts/check_coverage.py
python3 scripts/mutation_smoke.py
```

- 原始 627 条逐条判定：`docs/specs/2026-12-05-ocr-full-scan-triage.md`
- 测试有效性审计：`docs/specs/2026-12-05-test-effectiveness-audit.md`
- 本报告：`docs/specs/2026-12-05-post-fix-regression-audit.md`
