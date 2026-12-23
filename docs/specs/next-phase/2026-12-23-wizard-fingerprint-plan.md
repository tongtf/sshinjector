# 向导预置主机指纹 (provisioning 成功 → 服务器行直接带钉) 设计与实施计划

> 流 93 · 2026-12-23 安全/性能波次。本文件是唯一交付物: 只写方案, 不改源码/测试/脚本/CI。
> 交叉引用: `2026-12-23-host-key-trust-plan.md` §3 最后一条「向导: 确认成功后把指纹带入
> `ServerWizardViewModel.save()` 的 `ServerConfig`」—— 本计划就是那条的具体施工图。
> 非目标: DB 加列保存主机密钥类型 (Room v8)、known_hosts v2 格式迁移、证书型主机密钥。

## 0. 现状 (为什么现在不加这条线, 首连必然再弹一次)

- 向导的 SSH 会话链: `ServerWizardViewModel.startProvision()` (`ServerWizardViewModel.kt:288`)
  → `ServerProvisioner.provision` → 每次 `exec()` (`ServerProvisioner.kt:301`) 调
  `RemoteCommandExecutor.execSingleShot(SshConnectionTarget(host, port, …))`
  → `JschSshClient.runRemoteCommand` (`RemoteCommandRunner.kt:63`) 内部 `JSch().getSession(...)`
  (`:88`)、挂 `KnownHostsHostKeyRepository` (`:99-109`)、`s.connect()` (`:122`)。
- 主机密钥就在这次 KEX 里被看到: `KnownHostsHostKeyRepository.check()` 已经拿 `HostKey` 算出
  `computeFingerprint` (`KnownHostsHostKeyRepository.kt:57`), 首次信任后 `saveIfAbsent` 落
  known_hosts + 类型旁路表 (`:91`), 再回调 `onFirstTrust(saved)`。
- 但该回调指向 `JschSshClient.persistFingerprint(config, fp)` (`SshSessionPool.kt:291`), 而
  provisioning 的临时 `ServerConfig` 是 `id = 0` (`RemoteCommandRunner.kt:69-78`) →
  `if (config.id <= 0) return` (`SshSessionPool.kt:295`) **直接吞掉**。指纹只进了文件, 没进任何
  可复用的返回值。
- `WizardResult.Success/LocalOnly` 只带 `account/keyAlias` (`ServerWizardViewModel.kt:42-50`);
  `save()` 组 `ServerConfig` 时不填 `hostKeyFingerprint` (`:340-348`, 字段默认 null,
  `DomainModels.kt:26`) → 新行 `servers.hostKeyFingerprint = NULL` → 首次真正建隧道时
  `check()` 判定「完全未知」→ 弹确认框。
- 仓库语义: `saveServerEdit(-1)` 走新建分支 `incoming.toEntity(...)` (`ServerRepositoryImpl.kt:87-89`),
  `toEntity` 原样带 `hostKeyFingerprint` (`:310`); `mergeForEdit` (`:122-144`) 只服务已有行,
  且**忽略 incoming 的指纹** (端点未变保留旧值, 端点变了置 null), DAO 事务再 `clearFingerprint`
  (`Daos.kt:62-92`)。密码: 向导 `password = null` → 新建行不存密码; 编辑路径才保留旧密文。

## 1. 目标与不变量

1. 向导成功 (FullSuccess / LocalOnly) 后保存的服务器行, 其 `hostKeyFingerprint` = **本次
   provisioning 会话在 KEX 里实际接受的那把主机密钥**的 SHA-256 (OpenSSH 标准公式)。
   首次建隧道不再需要信任确认。
2. 指纹**只能**来自 JSch 的 `HostKey`/已知主机记录, **绝不**来自用户输入, 也**绝不**来自服务器
   命令输出 (远端可被中间人控制, 它"自称"的指纹没有意义)。
3. 指纹必须与 `(host, port)` 绑定: 保存时若端点已变, 宁可不钉也不能钉错端点。
4. 采集失败 (拿不到 / 多次不一致 / 未知) **不阻塞保存**: 留 null, UI 提示, 下次连接照常弹确认。
5. 不改变任何既有编辑语义 (`mergeForEdit`、端点变更清指纹、密码保留)。

## 2. 采集点: JSch 会话 (推荐)

`runRemoteCommand` 在 `s.connect()` 成功之后读 `s.getHostKey()` (`Session.getHostKey()` 在
`SshSessionPool.kt:253` 已有先例), 转成展示型值:

```kotlin
// 纯映射, 放 RemoteCommandRunner 或 JschKnownHosts 同包; hostKey 为 null 时返回 null
internal fun hostKeyPresentationOf(host: String, port: Int, hostKey: HostKey?): HostKeyPresentation? =
    hostKey?.let { HostKeyPresentation(host, port, it.type, computeFingerprint(it)) }
```

`HostKeyPresentation` (`domain/vpn/HostKeyTrustDecision.kt:41`) 复用即可: 它按设计**不含密钥材料**,
只有 host/port/type/fingerprint, 正好能穿过 data → domain → ui 三层而不扩大敏感面。

- `ExecResult` (`JschSshClient.kt:32`) 追加 `val hostKey: HostKeyPresentation? = null` (默认值,
  所有既有构造点/测试无需改动)。
- `runRemoteCommand` 在 `s.connect()` 后立即取值, 成功/超时两条正常返回带上它;
  `catch (Exception)` 的失败返回保持 null (失败 outcome 不会保存服务器)。
- 为什么不用 `onFirstTrust` 回调单点采集: ① 该回调只在**首次信任且真正写盘**时触发,
  host 早已可信 (known_hosts 或其它服务器行已有记录) 时永远不触发, 而向导同样需要钉;
  ② 它传的是"写入 known_hosts 的指纹", 与本次会话接受的是同一把, 但语义绕了一层;
  ③ `persistFingerprint` 的 `id <= 0` 早退是给临时 config 的正常行为, 不该为向导反过来改它。

**备选 (若不允许动 SSH 层)**: `ServerWizardViewModel` 注入 `KnownHostsManager`, provisioning 结束后读
`getStoredFingerprintState(host, port)`: `Present(fp)` → 钉; `Absent`/`Malformed` → null + 警告。
代价: 依赖文件状态时序 (保存前文件被删就丢)、pin 的是"磁盘上那把"而不是"本次协商那把",
且仍需 `getStoredHostKeyType` 只为日志; 不推荐作为主路径。

## 3. 跨 exec 折叠与传递

一次 provisioning 会开多个 JSch 会话 (每个 exec 一条), 每把都要核对一致性:

```kotlin
// ServerProvisioner 私有; 纯逻辑, 可单测
internal class HostKeyCollector {
    var pin: HostKeyPresentation? = null; private set
    var conflict = false; private set
    fun observe(next: HostKeyPresentation?) {
        if (next == null || conflict) return
        val cur = pin
        if (cur == null) pin = next
        else if (cur.keyType != next.keyType || cur.fingerprintSha256 != next.fingerprintSha256) {
            conflict = true; pin = null   // 同一端点给出两把密钥 = 负载均衡或 MITM, 无法区分
        }
    }
}
```

- `ServerProvisioning.Outcome.FullSuccess` 追加 `hostKey: HostKeyPresentation? = null`;
  `LocalOnly` 同理 (`ServerProvisioning.kt:45-55`)。失败/篡改 outcome 不带。
- `WizardResult.Success/LocalOnly` 追加 `hostKey: HostKeyPresentation? = null`。
- `save()` 取 pin 并做端点复核:
  `hostKey?.takeIf { it.host == _host.value.trim() && it.port == (_port.value.toIntOrNull() ?: 22) }`,
  然后 `ServerConfig(..., hostKeyFingerprint = pin?.fingerprintSha256)`。
  不复核就可能把 A 端点的钉写给 B 端点 (向导状态机目前不允许 RESULT 期间改 host, 但这是
  结构不变量, 不该靠流程巧合)。
- 落库: `saveServerEdit(-1L, config, false)` → `toEntity` → `insert`; 不走 `mergeForEdit`,
  `endpointChanged = false`, 所以不会触发 `clearHostKeyFingerprint`。
- 之后用户在编辑页改 host/port 仍按既有语义清空钉 (`ServerRepositoryImpl.kt:141`,
  `Daos.kt:85-87`) —— 这正是我们要的: 钉跟着端点走。

## 4. 失败策略 (provisioning 成功 ≠ 指纹可用)

| 情形 | 行为 |
|---|---|
| 所有会话都拿到同一把密钥 | 正常钉, 结果页可选打一行 `已记录主机指纹` (含类型) |
| `s.getHostKey()` 恒 null / 从未成功连接 | 不钉; 结果页 supporting text「未能记录主机指纹, 首次连接时将要求确认」; 保存按钮**照常可用** |
| 多次观测不一致 (`conflict`) | 不钉; 同上提示; 应用日志 `WARNING`「向导主机密钥不一致 · host:port」 |
| known_hosts 写失败但会话成功 | 不钉 (备选方案下才会发生); 同上 |
| provisioning 失败 / 篡改 | 行为完全不变: 不保存 |

- 警告日志按静态前缀各用一个节流键: 冲突 `VpnController.appLogThrottled(..., level = LogLevel.WARNING, throttleKey = "向导主机密钥不一致")`,
  未记录 `throttleKey = "向导未能记录主机指纹"` (动态 host 不进节流键) —— 共用一键时同一窗口内一条会压掉另一条, 而两者成因不同。
- **绝不**因为拿不到指纹就把 RESULT 判成失败或禁用保存: 指纹是加固项, 不是服务器可用的前提。
- `LocalOnly` 同样处理 (它也会落库一行服务器)。

## 5. OpenSSH / dropbear / chroot / 无 adb

- 主机密钥属于 **sshd 进程**, 与发行版无关: OpenSSH 完整模式 (chroot + `Match User sshproxy`) 和
  dropbear/OpenWrt 基础模式 (`/etc/dropbear/sshinjector.configured`) 都会在 KEX 出示主机密钥。
- 向导登录的是**管理员账户** (root/sudo), 不是 `sshproxy`; `Match User sshproxy` 的
  chroot/ForceCommand 不影响这次会话, 也不影响主机密钥。
- dropbear 常见只有 RSA/ECDSA/Ed25519 主机密钥: 白名单已覆盖 `ssh-ed25519`/`ecdsa-*`/`rsa-sha2-*`;
  RSA 在 known_hosts 里记 `ssh-rsa`, 提案时由 `normalizeHostKeyType` 映射回 `rsa-sha2-512`
  (`JschSessionAlgorithms.kt:125-130`)。指纹对 key blob 计算, 与签名算法无关。
- 无 adb 时的证据面: 向导结果页文本 + 应用日志 (导出)。
  `SSH 协商 · host:port — … 主机密钥=<type>` (`SshSessionPool.kt:251-256`) 与保存后首次连接
  的 `主机密钥首次信任` 行**是否缺席**就是判据。

## 6. 测试

- **纯映射/折叠** (`ServerProvisionerTest` 或新 `HostKeyCollectorTest`): 首值胜; 同值多会话保持;
  异值 → `conflict` 且 `pin == null`; null 观测不影响已有值; conflict 后不再被后续值翻回。
- **假主机密钥** (新 `HostKeyCaptureTest`, 包 `data.remote.ssh`): 用固定 ed25519 公钥 blob 构造
  `HostKey("example.com", HostKey.GUESS, blob)`; 断言 `hostKeyPresentationOf` 的
  `fingerprintSha256` 用**测试内独立实现** (`MessageDigest` + 无填充 Base64) 复算相等, 并与
  `ssh-keygen -lf` 得到的一次性 golden 常量相等; 断言与旧版公式 (`legacyFingerprintOfBlob`) 不同;
  `hostKey = null` → null; RSA key 的 `keyType == "ssh-rsa"`。
- **Provisioner outcome**: 假 `RemoteCommandExecutor` 的 `ExecResult` 带 hostKey → `FullSuccess.hostKey`
  透传; 冲突 → null。既有 `ExecResult(0, "0\n", "")` 位置参数因默认值不受影响。
- **ViewModel** (`ServerWizardViewModelTest`): Success/ LocalOnly 带 pin → `saveServerEdit` 捕获的
  `ServerConfig.hostKeyFingerprint` 等于它; pin 为 null → 仍保存成功 (`saved == true`);
  pin 的 host/port 与当前输入不一致 → 不写入。
- **仓库往返** (`ServerRepositoryTest`): 新建 `config(hostKeyFingerprint = "SHA256:x")` →
  `serverDao.insert` 实体带该值; 既有「端点不变保留 / 端点变化清空」两例保持绿 (不得回归)。
- **真机清单**: 新增一行 (建议 S54, 与 trust plan 的新场景合篇) 「向导安装 → 保存 → 首次连接不弹主机密钥确认」:
  ① 向导成功并保存; ② 主页连该服务器: **不得**出现 `主机密钥首次信任`/确认对话框;
  ③ 导出日志里 `SSH 协商` 的主机密钥类型与向导那次一致。反向用例: 人为让指纹不可用 (或断开前删除
  known_hosts 行) → 首次连接必须弹确认且指纹与 `ssh-keygen -lf` 一致。
- 新增用例后如需收紧 `scripts/test-baseline.json`, 只上调 `min_tests` (CI 断言 `tests >= min_tests`)。

## 7. 文件清单与实施顺序

主代码 (全部在 `app/src/main/java/cn/srv0/sshinjector/`):
`data/remote/ssh/JschSshClient.kt` (ExecResult 字段)、`data/remote/ssh/RemoteCommandRunner.kt`
(采集 + 纯映射)、`domain/model/ServerProvisioning.kt` (Outcome 字段)、
`data/remote/config/ServerProvisioner.kt` (折叠)、`ui/screen/server/ServerWizardViewModel.kt`
(WizardResult + save)、`ui/screen/server/ServerWizardScreen.kt` (结果页提示)、
`res/values{,-en,-zh-rCN,-ru}/strings.xml` (1 条文案)。

测试: `data/remote/config/ServerProvisionerTest.kt`、`ui/screen/server/ServerWizardViewModelTest.kt`、
`domain/usecase/ServerRepositoryTest.kt`、新增 `data/remote/ssh/HostKeyCaptureTest.kt`。

文档: 本文件、`docs/specs/2026-10-18-device-verification-checklist.md` (新增场景行)。

**五步顺序** (每步可独立编译 + 单测):

1. **采集**: `ExecResult.hostKey` + `runRemoteCommand` 读取 `s.hostKey` + `hostKeyPresentationOf`
   纯映射 + `HostKeyCaptureTest`。此时还没有消费者, 行为零变化。
2. **折叠**: `HostKeyCollector` + `Outcome.FullSuccess/LocalOnly` 字段 + `ServerProvisioner` 接线
   + `ServerProvisionerTest` 新用例。
3. **传递**: `WizardResult.Success/LocalOnly` 字段 + `save()` 端点复核与 `ServerConfig.hostKeyFingerprint`
   + `ServerWizardViewModelTest`。
4. **降级提示**: 结果页 supporting text + 4 份 strings + 应用日志 WARNING (静态节流键)。
5. **回归面**: `ServerRepositoryTest` 新建带指纹用例 + 真机清单行 + (可选) 上调测试基线。

## 8. 风险

1. **类型旁路表丢失 → 多密钥服务器必然 CHANGED**: 钉只存 DB 指纹, 类型在 known_hosts/`known_hosts_types`
   里。若之后文件被删, 下次连接 `storedHostKeyType == null` 且 `hasPinnedFingerprint` → 走
   `PINNED_FALLBACK_HOST_KEY_ALGORITHMS` (p256 优先, `JschSessionAlgorithms.kt:62-70`); 而向导当时按
   `MODERN` 顺序协商的若是 ed25519, 服务器又同时提供 p256 → 协商成 p256 → 指纹失配 → 只能编辑页重置。
   缓解: 保存前要求 `getStoredHostKeyType(host, port) != null` (刚确认过必然有), 日志记下类型;
   长期方案是 DB 存类型 (v8, 本计划非目标) 或 trust plan 的 heal 逻辑。
2. **`s.getHostKey()` 为 null / 多次观测不一致 → 静默不钉**: 用户看到的是"下次又弹窗", 而不是错误。
   必须靠结果页提示 + WARNING 日志让它可见; 单测钉住 conflict 分支。
3. **端点绑定与既有编辑语义**: pin 只在保存那一刻与 `(host, port)` 校验; 之后编辑页改端点会清空
   (既有行为, 不能改)。`mergeForEdit` **忽略 incoming 指纹**, 所以本方案只对向导的新建路径有效;
   若将来要让编辑页也预置指纹, 必须给 `saveServerEdit` 加显式参数, 不能指望 `ServerConfig` 透传。
4. **指纹格式**: 新写入一律标准公式 (`computeFingerprint`); 旧库/旧文件可能是旧公式, 比对由
   `fingerprintMatches` 兼容 (`JschKnownHosts.kt:131-134`), 展示值可能是旧格式 —— 不要在向导里重新格式化旧值。
