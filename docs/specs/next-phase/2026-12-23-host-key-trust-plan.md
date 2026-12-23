# 首次主机密钥信任确认 (TOFU → 显式信任) 设计与实施计划

> 流 1 · 2026-12-23 安全/性能波次。本文件是唯一交付物: 只写方案, 不改源码/测试/脚本/CI。
> 评审基线: `JschKnownHosts.kt`, `SshSessionPool.kt:211-220`, `RemoteCommandRunner.kt:99-108`,
> `ServerEditViewModel.kt`, `SshVpnService.kt:204-301`, `VpnObservers.kt:96-116`, `Daos.kt:102-114`。
> 非目标: 证书型主机密钥、hashed known_hosts、SQLCipher 数据库加密 (另列)。

## 0. 现状 (为什么必须改)

- 首连时 `KnownHostsHostKeyRepository.check()` 在「DB 无指纹 + known_hosts 无记录」时直接
  `saveTofu()` 落盘并返回 OK (`JschKnownHosts.kt:301-307, 348-368`) —— 完全静默信任, 用户没有任何确认点。
- JSch 侧: `StrictHostKeyChecking=yes` 时 `Session.checkHost()` 只接受 `check()==OK`; 非 OK 立即抛
  `JSchException` 中止 KEX (在 userauth 之前), **从不调用 `add()`**。因此"首连放行"与"保存信任"只能
  发生在 `check()` 内部 —— 这是今天 TOFU 必须写在那里、而不是 connect 成功之后的根本原因。
- `Session.setTimeout()` 只约束 socket 超时, **不会**打断阻塞在 `check()` 里的线程。
- 3 条会话并行 KEX (`SshSessionPool.kt:193-199`), 各建一个 repository 实例, 共享同一个
  `KnownHostsManager` 文件锁。
- DB `servers.hostKeyFingerprint` (Room v7, `Daos.kt:102-114`) 非空时是 `check()` 的权威源,
  known_hosts 只用于取密钥类型; 两者不一致时当前**静默取 DB**。
- known_hosts 是私有格式 `host,port type base64(base64(blob)) fp`; 写路径是原子替换
  (`atomicWriteText`, `JschKnownHosts.kt:41-78`; 调用点 `:248`, `:267`, `:345`, `:362`),
  进程中途死亡不会再留下半行 → 不会被当成"陌生主机"重新 TOFU。
- 编辑页只展示 known_hosts 指纹 (`ServerEditViewModel.kt:106-143`), 不展示 DB 指纹, 也无法发现两者冲突。

## 1. 威胁模型

| # | 威胁 | 现状 | 本方案 |
|---|---|---|---|
| T1 | 首次连接 MITM (恶意 Wi-Fi/路由/DNS/BGP): 攻击者用自己的主机密钥终结 SSH | 静默 TOFU → 完全信任, 可窃取密码或做中继 | 显式确认 + 指纹带外核对提示; 未确认不落盘 |
| T2 | known_hosts 损坏/截断/半行 (崩溃、并发写、磁盘满) | 解析失败被当成"陌生主机" → 静默重 TOFU 覆盖 | 行存在即 fail closed; 原子写 + 迁移前备份 |
| T3 | known_hosts 被删 (清理工具、误删) | DB 指纹兜底; DB 也为空时静默 TOFU | DB 权威; 只剩类型旁路时提示"此前信任过"再确认 |
| T4 | DB 指纹与文件不一致 (陈旧行、并发 TOFU、回填失败) | DB 静默胜出, 冲突不可见 | 显式 CHANGED; 编辑页同时展示两者; 只能手动重置 |
| T5 | 主机密钥类型降级/轮换 (算法顺序被改) | 类型旁路表 + pinned order 已缓解 | 类型变化 = CHANGED, 不进入确认; 确认只针对同一类型 |
| T6 | 指纹格式欺骗 (畸形尾字段、旧公式) | 尾字段严格校验; 旧公式兼容 | 判定以 key blob 为准, 尾字段只作展示; 旧公式仍兼容比对 |
| T7 | 后台/无 UI 时把连接挂住 | 不涉及 | 无 UI 立即拒绝; 有 UI 120s 超时; 绝不无限占线程 |
| T8 | 3 会话并发 / 同一 host:port 多个服务器行 | 各自 TOFU, 后写者胜 | 单一 pending; 同指纹合并; 异指纹冲突全拒 |
| T9 | 向导/一次性 exec (`id=0`, 不落 DB) | TOFU 只进文件 | 同一确认 UI; 保存服务器时回填指纹 |
| T10 | 进程死亡/重启 | 已落盘的不受影响 | pending 只在内存, 未确认不落盘 → fail closed |

假设: 设备未被 root/攻破, 应用沙箱是信任边界; 用户能做带外核对 (`ssh-keygen -lf`)。不防御: 已被攻破的设备、
恶意无障碍服务、用户盲点"信任"。

## 2. 状态机

键 `K=(host,port)`, 呈现的密钥指纹 `F`, 类型 `T`。

**持久状态**

| 状态 | 判据 | `check()` |
|---|---|---|
| `NONE` | DB 空、无记录、无类型旁路 | 可发起确认 |
| `NONE_EVIDENCE` | DB 空、无记录、类型旁路有 `T` | 可确认, UI 带"此前信任过"警告 |
| `TRUSTED_DB` | DB 非空、文件无记录 | OK (命中后回填文件+类型) |
| `TRUSTED_FILE` | DB 空、记录合法且匹配 | OK (回填 DB) |
| `TRUSTED_BOTH` | 两者都存在且一致 | OK |
| `CONFLICT` | 两者都存在但不等 | CHANGED (绝不自动选边) |
| `CORRUPT` | 记录行存在但 key/类型不可解析 | CHANGED |
| `CHANGED` | 呈现的 `F` 与已存不等 | CHANGED |

**瞬时状态**: `PENDING(requestId)` → `APPROVED` | `REJECTED(USER | TIMEOUT | CANCELLED | CONFLICT | UI_UNAVAILABLE)`。

**check() 决策树 (伪代码)**

```
check(chost, key):
  hk = HostKey(host, GUESS, key)            // 解析失败 -> CHANGED (畸形密钥不提示)
  F = sha256Fingerprint(hk); T = hk.type
  rec = knownHosts.readRecord(host, port)   // 文件不可读 -> 异常冒泡 (现有 fail-closed 语义)
  if rec is CORRUPT:                       return CHANGED + WARNING
  if dbFp != null:
      if !matches(dbFp, key):              return CHANGED
      if rec is VALID && !matches(rec, key): return CHANGED   // 冲突, 不静默取 DB
      knownHosts.healIfAbsent(...);        return OK
  if rec is VALID:
      if !matches(rec, key):              return CHANGED
      persistFingerprintIfMissing(F);      return OK
  decision = gate.request(K, T, F, serverId, serverName, priorEvidence = typeSidecar != null)
  when decision:
      APPROVED -> if knownHosts.saveIfAbsent(...) { persistFingerprint(F); logTrusted() }
                  return if matches(readRecord(), key) OK else CHANGED
      REJECTED -> logRejected(reason);      return NOT_INCLUDED
```

**并发与多会话**

- 同一 `K` 只允许一个 pending, 以先到的 `(T,F)` 为准; 后续同 `(T,F)` 的请求加入同一等待组, 异 `(T,F)`
  一律 `CONFLICT` 并让整组失败 (服务器在同一轮里给出两把不同主机密钥 = 负载均衡或 MITM, 无法区分)。
- 确认后只有真正写入 known_hosts 的那个等待者调 `persistFingerprint`/写日志; 其它等待者重读记录并校验后返回 OK。
- `saveIfAbsent` 在文件锁内二次复查, 绝不覆盖已存在的行。
- 同一 `host:port` 被多个服务器行引用时, 确认结果对所有等待组的 `serverId` 各落一次 DB 指纹。

**阻塞 vs 非阻塞 (设计选择)**

- 方案 A (推荐): 在 `check()` 内阻塞等待用户决定, 有界超时。一次 KEX 完成, 确认后 KEX 直接继续, 不需要重试编排。
- 方案 B: 首次尝试携带指纹中止, UI 确认后重连。需要第二套重连状态机; 3 会话可能部分成功, 必须整池拆除; 失败路径还会与
  `Failed` 观察者/`connectMutex` 竞争。
- 方案 C: 先做一次"只取主机密钥"的探测再正式连接。多一次 KEX, 且探测到的密钥未必是正式连接协商出的那把 (多密钥/多类型),
  等于对错误的对象确认。
- 结论: **A + 有界等待 + 无 UI 快速失败**。代价是 3 条 `Dispatchers.IO` 线程最多等 120s, 不占 `SshIoDispatcher`。

**取消语义 (三条路径, 缺一即挂)**

1. 对话框「取消」→ `gate.reject(requestId)` → `check()` 返回 NOT_INCLUDED → 连接失败, 服务自行清理。
2. 通知栏/UI「断开」→ `SshVpnService.onStartCommand` 在 `scope.launch { disconnect() }` **之前**调
   `gate.cancelAll(CANCELLED)`; 否则断开要等 `connectMutex`, 而锁正被等待确认的 connect 持有。
3. 120s 超时 / 服务销毁 → `gate.cancelAll(TIMEOUT|CANCELLED)`。Activity 旋转/退到后台**不取消**, pending 在单例里。

## 3. UI

- **主入口**: `MainActivity` 的根级 `HostKeyTrustDialog` (放在 `MainScreen` 的 `Box` 内, 覆盖全部导航页),
  由 `VpnController.pendingHostKeyTrust` (`StateFlow<PendingHostKeyTrust?>`) 驱动。单例状态保证 Activity 重建后对话框重现。
- **内容**: 服务器名 (未知时 `host:port`)、`host:port`、密钥类型、等宽可复制的 `SHA256:…` 指纹、
  "请登录服务器执行 `ssh-keygen -lf /etc/ssh/ssh_host_*_key.pub` 核对"、以及两个按钮:
  **「信任并连接」**(危险操作确认) / **「取消连接」**。
- **阻塞语义**: 连接被阻塞, UI 不被阻塞; 返回键/点击外部 = 取消 (fail closed), 不是"稍后再说"。
  「信任并连接」后无需手动重试: KEX 继续, 状态卡从"等待确认主机密钥"回到连接阶段。
- **后台**: 无对话框; 前台服务通知更新为「等待确认主机密钥 · host:port」(点击打开 App, 提供"断开"动作)。
  **不从通知直接确认** (看不到指纹就没有确认的意义)。
- **无 UI 时**: `gate.setUiAvailable(false)` (MainActivity onStart/onStop 维护; `onStop` 判 `!isChangingConfigurations`) 时新请求立即
  `UI_UNAVAILABLE` 失败, 通知与日志提示"请在应用中确认主机密钥后重连"; 开机自启/后台重连绝不挂着等 120s。
- **CHANGED 不是提示**: 已信任但对不上时只报错: "主机密钥已变更 (服务器重装或中间人攻击)。请到 服务器编辑 →
  重置服务器指纹 后重试。" 连接流程里**不提供**一键信任新密钥的入口。
- **服务器编辑页**: 现有"已信任的主机密钥指纹"区块改为同时展示 DB 指纹与 known_hosts 指纹; 不一致时红色
  「信任记录冲突」并只允许"重置信任记录" (同时清 DB + 文件 + 类型旁路, 顺序: 文件→DB, 失败则中止)。
- **向导**: 同一根对话框覆盖向导页; 确认成功后把指纹带入 `ServerWizardViewModel.save()` 的 `ServerConfig`,
  避免只信任了文件、DB 永远为空。
- **文案**: 4 份 `strings.xml` (`values`, `values-en`, `values-zh-rCN`, `values-ru`); 状态文案仍走 `StatusDisplay`
  的 `resolve` 机制, 不硬编码。

## 4. 数据模型与迁移

- **不变**: Room 仍为 v7, 不加列、不加表。DB `servers.hostKeyFingerprint` 继续作为"每服务器行"的权威钉。
  known_hosts 继续作为"每 host:port"的全局备用锚, 类型旁路表保留。
- **known_hosts v2 私有格式** (文件首行 `# sshinjector known_hosts v2`):
  `host,port <type> <base64(blob)> <SHA256:...>`。key 字段改为**单次** base64 (现为双重), 指纹固定为标准
  OpenSSH 公式; host 字段保持 `host,port` (与 `KnownHostsManager` 查找键一致, 改 OpenSSH 的 `[host]:port`
  语法不在本波范围, 由流 6 的格式文档统一说明)。
- **读取兼容**: 单次 base64 解析成功且类型匹配 → v2; 否则回退双重 base64 (v1)。尾字段非法不影响判定:
  判定以 key blob 为准, `getStoredFingerprint()` 仍严格返回 null 供展示。
- **迁移 (幂等, 仅一次)**:
  1. 文件无 v2 头且非空 → 先复制 `known_hosts.bak-v1`, 再在锁内逐行解析。
  2. 可解析行改写为 v2; **不可解析行原样保留** (它仍会让 check() 走 `CORRUPT` → CHANGED, 绝不因迁移降级为 TOFU)。
  3. 临时文件 + fsync + rename 原子替换; 失败保留原文件并记 WARNING。
  4. 类型旁路: 为每个有 known_hosts 行或 DB 指纹的 host:port 补齐类型; 不删任何类型 (除非用户重置)。
- **DB 回填**: `TRUSTED_FILE` 命中时若 DB 为空 → 写 DB; `TRUSTED_DB` 命中时若文件缺失 → 写文件+类型。
  这样向导建出的服务器在首次连接后两端一致。
- **冲突不自动收敛**: DB 与文件都有值但不等 → 保持原样, check 失败, 编辑页展示两者, 只由用户重置。
- **重置**: `resetHostKey` 先删 known_hosts 行+类型旁路, 再清 DB; 任一步失败即中止并提示。反序会在文件仍在时清掉 DB,
  下次连接可能静默信任旧记录。
- **回滚**: 无 DB 迁移, 回滚只涉及代码。旧版本读 v2 行时 `getStoredHostKey()` 的双重解码会失败, 但 `check()`
  只依赖尾指纹 + 类型旁路, 连接仍可用; 需要完全回退时恢复 `known_hosts.bak-v1`。

## 5. API 变更、文件清单与测试

**新增 (建议命名)**

- `domain/vpn/HostKeyTrustGate.kt`: `interface HostKeyTrustGate { val pending: StateFlow<PendingHostKeyTrust?>;
  fun request(...): HostKeyTrustDecision; fun approve(id): Boolean; fun reject(id): Boolean;
  fun cancelAll(reason); fun setUiAvailable(available: Boolean) }` + `PendingHostKeyTrust` (只含 host/port/type/
  fingerprint/serverName/priorEvidence/deadline, **不含 key 材料**) + `HostKeyTrustDecision`/`RejectReason`。
- `data/remote/ssh/HostKeyTrustCoordinator.kt`: `@Singleton` 实现; `backpressureLock` 式的单一私有锁 +
  `CountDownLatch`/超时; 两参 remove 防迟到 approve; 可注入时钟/超时常量供单测。
- `di/HostKeyTrustModule.kt`: `@Binds HostKeyTrustGate → HostKeyTrustCoordinator`。
- `ui/component/HostKeyTrustDialog.kt`: 纯展示 + 两个回调。
- 测试: `HostKeyTrustCoordinatorTest.kt`。

**修改**

- `JschKnownHosts.kt`: `check()` 按 §2; `KnownHostsManager` 增加 `readRecord`/`saveIfAbsent`/`healIfAbsent`/
  `migrateIfNeeded`; ~~`saveHostKey` 改原子写~~ (**DONE 2026-12-23**: 同目录临时文件 → 写入 + flush +
  fsync → `ATOMIC_MOVE`, 不支持时回退普通 replace, 失败清理临时文件; `JschKnownHosts.kt:41-78`)。若超 600 行, 先把 `KnownHostsHostKeyRepository` 拆成
  `KnownHostsHostKeyRepository.kt` (遵守 600 行预算)。**与流 6 同文件: 必须等流 6 合并后再施工。**
- `JschSshClient.kt`: 构造注入 `HostKeyTrustGate` (加默认值只为测试), 供两处 repository 构造使用。
- `SshSessionPool.kt` / `RemoteCommandRunner.kt`: 构造 repository 时传 gate + `serverId/serverName`。
- `VpnController.kt`: 暴露 `pendingHostKeyTrust` 与 `approve/rejectHostKeyTrust` 门面。
- `MainViewModel.kt` + `MainActivity.kt`: 对话框数据/回调; onStart/onStop 维护 UI 可见性 (`onStop` 判 `isChangingConfigurations`)。
- `SshVpnService.kt`: ACTION_DISCONNECT / ACTION_FORCE_DISCONNECT / onDestroy 先 `cancelAll`, 再走原断开路径。
- `VpnObservers.kt` + `VpnNotificationController.kt`: pending 时刷新通知文案 (不新增可确认动作)。
- `VpnHealthProbeRunner.kt`: 主机密钥拒绝消息映射到 `HealthStep.SSH`, 文案带 host:port 与原因。
- `ServerEditViewModel.kt` / `ServerEditScreen.kt` / `ServerEditSections.kt`: DB+文件双指纹展示与冲突状态。
- `ServerWizardViewModel.kt`: 保存时带上已确认的指纹 (见 §3)。
- 4 份 `strings.xml`; `docs/specs/2026-10-18-device-verification-checklist.md` 增加场景。
- 测试更新: `KnownHostsManagerTest`, `KnownHostsHostKeyRepositoryTest`, `JschSshClientLeakTest` (构造参数),
  `MainViewModelFormatTest` (若新增枚举文案)。

**单测清单**

- repository: DB 命中 OK; DB 不匹配 CHANGED; 文件命中 OK; 文件不匹配 CHANGED; 坏行 CHANGED 且**不**发起确认;
  DB 与文件冲突 CHANGED; 无记录 + 批准 → 落盘+OK; 拒绝 → NOT_INCLUDED 且零写入; 超时 → 零写入; 写失败 → 非 OK;
  同指纹 3 线程合并为一次确认; 异指纹冲突全拒; 旧格式/旧公式指纹兼容; DB 命中且文件缺失时回填。
- manager: v1→v2 迁移幂等; 坏行迁移后仍坏且不被删; 备份存在; 单/双 base64 均可读; 类型旁路补齐且不误删;
  原子写 (写一半模拟异常时原文件完整)。
- gate: 同键合并/异键并行/冲突; approve 恰好释放一次; reject/timeout/cancelAll; 迟到 approve 返回 false;
  uiAvailable=false 立即拒绝; 无 key 材料残留。

**真机矩阵 (manual, 见 checklist)**

首连弹窗指纹与服务器 `ssh-keygen -lf` 一致 → 确认后连上, 二次连接不再弹; 拒绝后无记录、重试再弹;
后台/开机自连快速失败且通知可读; 服务器重装 → CHANGED 且只能经编辑页重置恢复; 坏行 → CHANGED 不弹;
DB 有指纹而文件被删 → 无弹窗并自愈; 确认期间点断开 → 立即取消; 确认期间旋转屏幕 → 对话框重现;
向导安装流程弹一次并确认; 3 会话只弹一次。

## 6. 验收标准与开放决策

**验收**

1. 任何未确认的主机密钥都不会写入 known_hosts、类型旁路或 DB (单测断言零写入)。
2. 已有记录 (含坏行/冲突) 永远不会进入确认路径; 只有完全未知 (或仅类型旁路) 才提示。
3. `shkc=yes` 下确认后无需重连, 同一轮 KEX 继续; 拒绝/超时连接干净失败。
4. 无 UI 时不会等待; 有 UI 时最长 120s; 断开可立即取消。
5. 3 会话并发只产生一个 pending, 异指纹冲突导致整轮失败。
6. 迁移不删除任何行, 不改变任何已信任 key 的判定结果; 有备份。
7. `./gradlew testDebugUnitTest detekt ktlintCheck lint` 全绿; 文件行数 ≤600; 分层门禁不新增 import。
8. checklist 新场景全部通过 (无 adb 时以导出的应用内日志判读)。

**开放决策**

1. 超时时长: 120s (推荐) vs 更长; 是否允许锁屏后继续等待。
2. 是否要求生物识别/设备解锁才能确认 (当前 App 已解锁, 暂不需要)。
3. 向导确认后是否立即把指纹写入新服务器行 (推荐是) 还是等首次连接回填。
4. 端点 host/port 变更时是否同时删除旧 known_hosts 记录 (推荐保留: 改回旧端点仍可信任)。
5. known_hosts 是否最终改为 OpenSSH 标准语法 (本波只做私有 v2; 与流 6 的格式文档一起决定)。
6. `CONFLICT` 时是否允许在编辑页"二选一保留" (推荐不允许, 只能全部重置)。
7. 是否需要"清除全部主机信任记录"的高级设置 (推荐不提供, 误点即失去全部固定)。

## Implementation status (2026-12-23)

> 流 102 初核 · 流 115/120/127/143 复核 · 流 184 复核 · 流 198 复核 (读文件 + grep, 本机未跑 Gradle, 无真机)。行号为复核时的工作树; 工作树正被其它流改动, 状态以复核时刻为准。
> 其它文档的旧结论已过时 (本流不改它们): `2026-12-23-wave-static-audit-2.md` §7.2 与 `2026-12-23-release-readiness.md` 的旧结论。

### 1. 已落地

- **三态答案 `HostKeyTrustAnswer { APPROVED, REJECTED, UI_UNAVAILABLE }`: DONE** (`HostKeyTrustAnswer.kt`): 三者同样 fail closed, 区分的是失败归因。
- **Gate 的 `UI_UNAVAILABLE` 归因: DONE** (`HostKeyTrustGate.kt`; `HostKeyTrustGateTest` 22 例): UI 不可见/禁用 (入口检查与 `setUiAvailable(false)`)、排队请求随代际作废、调用方被取消 (`clearIfCurrent`) 都返回 `UI_UNAVAILABLE`, 不归成 USER。`cancelAll()` 的当前提示先按 REJECTED 收尾, 但 coordinator 那组已是 Cancelled (首次完成者胜)。
- **Coordinator 的映射: DONE** (`HostKeyTrustCoordinator.kt`; `HostKeyTrustCoordinatorTest` 11 例): 用户拒绝 = `Rejected(USER)`; `UI_UNAVAILABLE` 答案、**null UI**、**UI 抛异常** = `Rejected(UI_UNAVAILABLE)` (绝不折叠成 USER); 超时 = TIMEOUT、同键异指纹 = CONFLICT; `cancelAll` 组 = `Cancelled` (迟到批准不能翻回 Approved)。
- **MainActivity onStart/onStop 接线: DONE** (`MainActivity.kt:111,125`): `onStop` 仅在 `!isChangingConfigurations` 时置 false (`MainViewModel.kt:461` → `hostKeyTrustGate?.setUiAvailable`)。`MainViewModelHostKeyTrustTest` 7 例。
- **known_hosts v2 codec: DONE** (`KnownHostsV2Codec.kt`; `KnownHostsV2CodecTest` 40 例): 首行 v2 头, 单次 base64, 标准 OpenSSH 指纹; 明文前缀与 blob 不一致 = 损坏 fail closed; 坏行保留为 issue。
- `di/HostKeyTrustModule.kt` (Gate + Coordinator 进程级单例, 惰性 Provider 破环); 判定 `HostKeyTrustDecision.kt` (`HostKeyTrustDecisionTest` 21 例)。
- `KnownHostsHostKeyRepository` 已拆出: `check()` 走 `decideHostKeyTrust`, DB/文件不符或坏行 = CHANGED, 只有完全未知才请求确认; 批准且 `saveIfAbsent` 写入后才 `onFirstTrust`, 拒绝/超时/取消零写入。
- 注入链 `JschSshClient.hostKeyTrust` (默认 null 仅服务单测) → `SshSessionPool`/`RemoteCommandRunner`; `VpnController` 暴露 `pendingHostKeyTrust` + `approve/reject` + `cancelPendingHostKeyTrust` (`forceReset()` 也 `cancelAll()`); `MainActivity` 根级 `HostKeyTrustDialog`; `SshVpnService` 5 处先取消再断开。
- **附加出口的协调器注入: DONE** (`TunnelPluginFactory.kt:60`; `Socks5TunnelPluginFactoryHostKeyTrustTest` 3 例: 同实例 / 缺省 null / 主出口复用)。
- 测试: 全链路 `HostKeyTrustFlowTest` 10 例 + `HostKeyTrustWiringTest` 9 例 (本机未复跑)。
- **DB↔文件回填 (`healIfAbsent`): DONE** (`KnownHostsHostKeyRepository.kt:184-203`, 调用点 `:79`): 仅当 DB 指纹核实本次密钥且文件记录为 `Absent` 时补写 known_hosts + 类型旁路 (复用 `saveIfAbsent`, 在文件锁内二次复查); 已有/损坏/不匹配记录永不回填; 写失败记 WARNING 但判定仍 OK。`KnownHostsHostKeyRepositoryTest` 新增 7 例 (恰好一次/类型旁路/二次不重写/DB 不符/坏行/已有不符/写失败)。

### 2. 仍待办

- **known_hosts v2 迁移 + 类型旁路: IN PROGRESS** (代码已接线、工作树未提交、本机未跑 Gradle) — `JschKnownHosts.kt` 599 行, `migrateIfNeededLocked()` (`:546`) 由 init (`:295`)/写 (`:339`)/删 (`:376`)/`readRecord` (`:407`)/`getStoredHostKey` (`:454`) 调用, `KnownHostsV2Codec.isV2` 分支在 `:343/:378/:457/:555`: 备份 `known_hosts.bak-v1` → 补类型旁路 → 转 v2 保留坏行 → 原子替换, 失败保留 v1 下次重试。`KnownHostsManagerTest:489-654` 覆盖迁移与 v2 读取; `git status` 显示 `JschKnownHosts.kt`/`KnownHostsManagerTest.kt` 均为未提交修改。
- **UI/诊断剩余项: PENDING** (已核) — pending 时的通知文案 (`VpnNotificationController`/`VpnObservers` 无接线) 与 `VpnHealthProbeRunner` 的主机密钥拒绝→`HealthStep.SSH` 显式映射 (现只走 SSH 兜底); 附加出口注入已 DONE。
- **向导设备验证**与**真机矩阵** (首连/拒绝/旋转/3 会话合并/后台快速失败/重装/坏行): PENDING; 向导细节以 `2026-12-23-wizard-fingerprint-plan.md` 为准, checklist 未加条目。

### 3. fail-closed 语义 (不得回退)
- 后台/UI 不可见: 当前 pending 按 **UI_UNAVAILABLE** 收尾并清空 (不是 USER), 新请求立即失败且不发布; 被这样拒绝的请求**必须重试** (恢复可见不复活, 也未落盘任何信任记录)。
- **配置变更 (旋转/深色模式/语言) 豁免**: `onStop` 判 `isChangingConfigurations`, 请求保持 pending, Activity 重建后对话框重现。
- 未确认的主机密钥零写入 (known_hosts / 类型旁路 / DB); `check()` 的 decide 层仍传 `uiAvailable = hostKeyTrust != null` (`KnownHostsHostKeyRepository.kt:72`, 生产恒 true), 真实可见性由闸门内部执行。

### 4. 风险
- `check()` 最长阻塞 120s 占 3 条 `Dispatchers.IO` 线程; 断开必须先 `cancelAll` 再等 `connectMutex`; 迁移必须保留坏行 (不得降级 TOFU)。
- **`cancelAll` 降级路径: DONE** (`HostKeyTrustGate.cancelAll`): 先在锁内摘走提示并递增代际, 再在锁外调协调器, 最后在 `finally` 里完成捕获的答案; 协调器或其提供者抛异常时只记一条 WARNING, 提示按 `REJECTED` 收尾, 绝不挂到 120s 提示超时。该路径没有把组标成 `Cancelled`, 所以结果可能表现为 `Rejected(USER)` 而不是 `Cancelled` —— 这是有记录的 fail-closed 归因, 不是信任放行。测试: `cancelAll completes the pending answer when the coordinator provider throws` (gate 共 28 例)。
