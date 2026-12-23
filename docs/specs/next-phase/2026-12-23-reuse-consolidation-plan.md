# 复用收口专项计划 (2026-12-23)

> 范围: 只处理已确认的三组"应复用但重复实现"。
> 决策已锁定: **先 TargetEof → 再物理网络快照映射 → 最后字节格式化** (收益/风险比降序)。
> 不做大规模抽象, 不新建 `Utils`/`Helper` 层; 每组都必须有确定性单测与"零行为变化或明确变更"说明。

## 0. 总览

| 组 | 重复点 | 优先级 | 风险 | 预计改动 |
|---|---|---|---|---|
| A. TargetEof 归因 | `Socks5Relay` 3 处 + `Socks5Connection.close` 1 处 | **P0** | 低 | 1 个 helper + 真值表测试 |
| C. 物理网络快照映射 | `VpnNetworkMonitor` / `VpnRoutePlanner` 各一套 | P1 | 中低 | 1 个 mapper + 测试 |
| B. 字节格式化 | `MainViewModel` 2 份 + `ResourceProfileComponents` 1 份 | P2 | 中 (UI 文案) | 1 个 formatter + golden 测试 |

验收共同要求: `assembleDebug` / `testDebugUnitTest` / `ktlintCheck` / `detekt` / `lint` 全绿, 文件 ≤600 行。

---

## A. TargetEof 归因 (先做)

### 现状证据

- `domain/vpn/Socks5Relay.kt:126-128` (远端 EOF):
  `state != Relaying -> LOCAL_ABORT; !transportAlive -> SESSION_LOST; else -> REMOTE_CLEAN`
- `domain/vpn/Socks5Relay.kt:174` (循环条件退出): `transportAlive ? LOCAL_ABORT : SESSION_LOST`
- `domain/vpn/Socks5Relay.kt:189` (catch): 同上
- `domain/vpn/Socks5Connection.kt:411` (close): `transportAlive == false ? SESSION_LOST : LOCAL_ABORT`

这四条的顺序有语义: 误报 `REMOTE_CLEAN` 会把截断下载伪装成正常结束; 误报 `SESSION_LOST` 只是多一个 RST + 计数。顺序必须锁在一处。

### 目标设计

在 `domain/vpn/Socks5Connection.kt` 增加一个同包扩展 (不新建文件):

```kotlin
/**
 * 回程结束归因的唯一实现。
 * [remoteEof] = 本次结束是否由远端读回 -1 触发 (close/catch/循环退出为 false)。
 * 顺序不可交换: 已不是 Relaying 时, 即使会话已断也算本栈主动关闭;
 * 只有真正在 Relaying 中读到 EOF 且会话仍活, 才是 REMOTE_CLEAN。
 */
internal fun Socks5Connection.classifyTargetEof(
    transportAlive: Boolean,
    remoteEof: Boolean,
): TargetEof =
    when {
        remoteEof && state != SocksState.Relaying -> TargetEof.LOCAL_ABORT
        !transportAlive -> TargetEof.SESSION_LOST
        remoteEof -> TargetEof.REMOTE_CLEAN
        else -> TargetEof.LOCAL_ABORT
    }
```

四个调用点改为:

- EOF: `classifyTargetEof(tunnel.transportAlive, remoteEof = true)`
- 循环退出: `classifyTargetEof(tunnel.transportAlive, remoteEof = false)`
- catch: 同上
- close: 先取样 `transportAlive`, 再 `classifyTargetEof(alive, remoteEof = false)`; 必须在断开 `targetTunnel` **之前**取样 (现有注释已说明)。

### 测试

新建 `app/src/test/java/cn/srv0/sshinjector/domain/vpn/TargetEofClassificationTest.kt`:

- 真值表: `state ∈ {Relaying, Closed, Connecting}` × `alive ∈ {true,false}` × `remoteEof ∈ {true,false}` → 断言精确枚举。
- 回归: `remoteEof=true, state=Closed, alive=false` 必须是 `LOCAL_ABORT` (顺序回归)。
- 回归: `remoteEof=true, state=Relaying, alive=false` 必须是 `SESSION_LOST`。
- `remoteEof=false` 时永远不是 `REMOTE_CLEAN`。

现有 `TcpCloseBannerTest` (FIN/RST 端到端) 与 `Socks5EofFlushTest` 保持不动。

### 验收

- `grep -rn "TargetEof\." app/src/main/java` 只剩: 枚举定义、上述 helper、`TcpHandshake` 的 `when` 消费处。
- 无 `state != SocksState.Relaying -> TargetEof` 之类的就地判定。
- 全部单测通过。

---

## C. 物理网络快照映射

### 现状证据

- `vpn/VpnNetworkMonitor.kt:196-198`: 从 `NetworkCapabilities` 组装 `PhysicalNetworkSnapshot(id=...)`。
- `domain/usecase/VpnRoutePlanner.kt:163`: 从 `NetworkCapabilities` + `LinkProperties.dnsServers` 组装同名快照。
- 两处都必须遵守: 排除 `TRANSPORT_VPN`、读 `VALIDATED`、Wi-Fi/蜂窝标记、DNS 列表。任何一处漏字段都会让"白名单模式下 activeNetwork 就是本 VPN"重新变成事故。

### 目标设计

新建 `domain/vpn/PhysicalNetworkSnapshotMapper.kt` (单一职责, 不是 Utils):

```kotlin
internal fun physicalNetworkSnapshot(
    networkHandle: Long,
    caps: NetworkCapabilities?,
    dnsServers: List<String> = emptyList(),
): PhysicalNetworkSnapshot
```

- `caps == null` → 只带 id 的空快照 (与 `VpnNetworkMonitor` 当前 fallback 一致)。
- `isVpn = caps.hasTransport(TRANSPORT_VPN)`, `isWifi`, `isCellular`, `hasInternet = INTERNET`, `isValidated = VALIDATED`, `dnsServers = dnsServers`。
- 不在此文件做排序/选择 (那是 `PhysicalNetworkSelector` 的职责)。

两个调用点:
- `VpnNetworkMonitor`: `physicalNetworkSnapshot(id, cm.getNetworkCapabilities(net))` (保持 dns 为空)。
- `VpnRoutePlanner`: `physicalNetworkSnapshot(net.networkHandle, cm.getNetworkCapabilities(net), lp?.dnsServers.orEmpty())`。

### 测试

新建 `app/src/test/java/cn/srv0/sshinjector/domain/vpn/PhysicalNetworkSnapshotMapperTest.kt`:

- mock `NetworkCapabilities` (Mockito inline) 或抽一个纯 facts 入参版本; 覆盖: VPN 标记、VALIDATED、Wi-Fi/蜂窝、INTERNET、null caps、DNS 原样传递。
- 与 `PhysicalNetworkSelectorTest` 互补, 不重复选择逻辑。

### 验收

- 两处 `hasTransport(` / `hasCapability(` 的组装只在 mapper 中出现一次。
- `check_layering.py --strict` 仍 0; 不引入 Room/DAO/UI 依赖。

---

## B. 字节格式化 (最后做, UI 文案风险)

### 现状证据

- `ui/viewmodel/MainViewModel.kt` companion:
  - `formatMemorySize`: 负数 `-`, <1GB 用 `%.1f MB`, 否则 `%.1f GB`。
  - `formatBytes`: 负数 `-`, B 整数, KB/MB 1 位小数, GB 2 位小数。
- `ui/screen/settings/ResourceProfileComponents.kt:501`:
  - private `formatBytes`: 负数没有特判 (`-1 B`), KB **0 位**小数, MB 1 位, GB 2 位。
- 调用方: DashboardStatusCard、DomainStatsComponents、ResourceProfileComponents、SuggestionReviewScreen、MainViewModel/Session。

三份不是逐字相同: 统一时必须显式选择精度, 否则会改 UI 文案。

### 目标设计

新建 `ui/component/ByteSizeText.kt`:

```kotlin
internal fun formatBytes(
    bytes: Long,
    kbDecimals: Int = 1,
): String = when {
    bytes < 0 -> "-"
    bytes < 1024 -> "$bytes B"
    bytes < 1024L * 1024 -> "%.${kbDecimals}f KB".format(Locale.ROOT, bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(Locale.ROOT, bytes / (1024.0 * 1024))
    else -> "%.2f GB".format(Locale.ROOT, bytes / (1024.0 * 1024 * 1024))
}

internal fun formatMemorySize(bytes: Long): String = ...
```

- `MainViewModel` 的两个方法保留同名 `@JvmStatic` 成员, 但变成一行 delegate (测试与调用点 0 改动)。
- `ResourceProfileComponents` 删除 private 实现, 调共享函数; 用 `kbDecimals = 0` 保持现有文案 byte-identical。
- 负数语义统一为 `-` (ResourceProfile 以前会打 `-1 B`; 仅防御路径, 若坚持零变化则给它传 `negativeDash = false`, 不推荐)。

### 测试

新建 `app/src/test/java/cn/srv0/sshinjector/ui/component/ByteSizeTextTest.kt`:

- golden 表: `-1, 0, 1, 1023, 1024, 1536, 1MB-1, 1MB, 1.5MB, 1GB, 1.5GB, Long.MAX_VALUE`。
- `kbDecimals = 0` 与 1 两种精度。
- 断言 `formatMemorySize` 与旧 companion 输出逐字一致 (从备份拷旧期望)。

### 验收

- `grep -rnE "fun (formatBytes|formatMemorySize)\(" app/src/main` 只剩 `ByteSizeText.kt` (MainViewModel 的 delegate 除外)。
- 所有现有调用点文案不变 (golden 测试锁死)。

---

## 执行顺序与并行建议

1. **A** 单独一个流 (改 `Socks5Connection`/`Socks5Relay` + 新测试)。
2. **C** 与 A 可并行 (文件不重叠)。
3. **B** 最后做, 因为它会动 `MainViewModel` 与 ResourceProfile 两处 UI 文案, 需要更仔细的 golden 对照。

每个流都必须: 先备份 → 写完新 helper 与测试 → 最后一次性改调用点; 不跑 Gradle 的流只做静态检查, 由编排者统一验证。
