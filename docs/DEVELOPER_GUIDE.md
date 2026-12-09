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
`KEYSTORE_*` / `RELEASE_KEYSTORE_B64`；缺失时回退本机 debug key 并告警。CI Release 会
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

新增测试约定见 [[Testing]]（Wiki）或 `docs/specs/2026-11-30-test-coverage-plan.md`。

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
