# 发布就绪检查清单 (2026-12-23 安全 / 性能波次)

> 用途: 本波次全部并行流结束后的**收口判据**。只回答"能不能发", 不重复施工细节。
> 完整验证步骤见 `docs/specs/2026-12-22-handoff.md` §6; 威胁面见
> `2026-12-23-security-threat-model.md`; 静态审计见 `2026-12-23-wave-static-audit.md`。
> 执行者: 编排者 (唯一跑 Gradle 的人)。**任何流仍在写文件时不得开跑**。
> 默认判定是 **No-Go**: 未验证 ≠ 可发布, 只有 §2 全部绿才允许改判。

## 1. 前置条件

- [ ] 全部并行流已结束: 无进行中/收尾中的流 (`2026-12-23-security-performance-wave-plan.md` §3)。
- [ ] 工作树已冻结: 门禁期间任何人不得再改 `app/`、`scripts/`、`di/`、`gradle/`、`.github/`。
- [ ] `git status` 逐项核对完毕: 无半成品、无重复声明、无 `.backup/` 或 `*.tmp` 误留;
      每个 modified/untracked 文件都能对上某个流的交付物 (静态审计 R1: 审计期间树仍在变, 结论会过期)。
- [ ] 备份已记录: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/backups/`
      (拆分前版本); 发布 keystore 另有一份安全副本, 不在仓库里。
- [ ] `keystore.properties` + `keystore/release.jks` 已在本机: release 缺配置必须失败 (fail-closed),
      只有 debug 才回退本机 debug key。
- [ ] JDK 17 可导出 (§2 第一行); 当前机器不自带 JDK。
- [ ] 本轮按协议**未提交 Git**: 记下 `git rev-parse HEAD` 与 diff 规模, 作为 §7 回滚基准。

## 2. 门禁命令 (仓库根目录, 逐条执行)

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17

./gradlew assembleDebug
./gradlew testDebugUnitTest
python3 scripts/check_test_baseline.py

./gradlew ktlintCheck
./gradlew detekt          # detekt 与 lint 必须分开跑 (同一调用会 OOM)
./gradlew lint

python3 scripts/check_file_size.py --strict
python3 scripts/check_layering.py --strict

python3 scripts/mutation_smoke.py --working-tree   # 耗时长; 未提交时必须带 --working-tree

./gradlew createDebugUnitTestCoverageReport -Pcoverage
python3 scripts/check_coverage.py
```

另加一道签名核对 (不进主门禁, Go 判据要用): 无 `keystore.properties` 时 `./gradlew assembleRelease`
**必须失败**; 有配置时产物签名必须是统一 release 证书。

## 3. 对照基线

| 项目 | 上一轮官方结果 | 判据来源 |
|---|---|---|
| 单测 | **1668** 用例, 0 失败, 0 跳过 | `scripts/test-baseline.json` (`min_tests: 1668`) |
| 覆盖率 | overall **42.19%**, 无包回归 | `scripts/coverage-baseline.json` |
| Mutation smoke | **23/23** 全部捕获 | 上一轮记录 |
| 结构门禁 | file-size **0** / layering **0** | 两个脚本 `--strict` |

- 这些是**上一轮**的结果, 不代表本波次; 本波次必须重跑。
- **基线只从全绿的运行上调**: 任一门红时不许 `--update`。覆盖率只在包归属口径真的变了并有书面理由时
  才允许 `--update`, 单纯下降不许。
- 用例数以下限为判据 (XML 合计 ≥ 1668), 不许删用例或加 `@Ignore` 来凑绿。
- 本波次新增用例尚未计入基线: `min_tests` 只是下限, 最终数字以 §9 记录的 XML 实际合计为准, §6 再更新基线。

## 4. Go 判据 (全部满足才可发)

- [ ] §2 全部门禁绿: 五道 Gradle 门 + 两道 Python strict 门 + mutation 23/23 + 覆盖率检查。
- [ ] 本波次范围内**无开放的 P0 安全项**。主机密钥信任 (TM-01) 要么**端到端**接线并通过 (后端闸门 + UI 可作答 +
      真机首连/拒绝/断开验证), 要么有**书面延期理由**并经用户明确同意 (延期 = 风险签字, 不是默认放行)。
- [ ] 无新增**无界等待**: 生产代码无裸 `await()`/`first()`/`receive()`; 测试不新增只靠 `runTest` 60s 默认超时
      兜底的挂起等待 (`waiting` 必须显式超时)。
- [ ] Release 签名已配置且 fail-closed 已验证 (缺配置必失败, 有配置签名指纹正确)。
- [ ] 单测数 ≥ 基线, 覆盖率无未解释的包回归, mutation 无存活变异、无锚点丢失。
- [ ] `git status` 已在冻结后复核一次, 门禁结果对应的树就是准备提交的那棵树。

## 5. No-Go 判据 (任一命中即停)

- 任一门红 (编译、单测、ktlint、detekt、lint、结构门、覆盖率)。
- Mutation **存活** (用例失去判定力) 或**锚点找不到** (脚本没跟上重构) —— 两者都先修再继续。
- 覆盖率包级回归且没有书面理由。
- 未解决的编译错误 (包括只看得到 warning 的可见性/签名问题)。
- **主机密钥确认提示死锁**: 对话框永远不会被回答, 或 `check()` 在无 UI 时挂住而不是立即拒绝。
  静态接线已具备 (根级 collector + 对话框 + approve/reject), 是否仍死锁只能由真机首连/旋转/后台自连验证。
- 新增无界等待 / 依赖 60s 默认超时的挂起。
- Release 路径仍可能回退 debug key。

## 6. 跑完后的文件更新

只在 §4 满足后进行:

- [ ] `scripts/test-baseline.json` (`min_tests` = XML 实际合计)。
- [ ] `scripts/coverage-baseline.json` (整体与包级, 只升不降; 有例外须写理由)。
- [ ] `docs/specs/2026-12-22-handoff.md` §1/§3/§6 刷新为本次结果。
- [ ] `docs/specs/next-phase/2026-12-23-security-performance-wave-plan.md` 各流结果与遗留。
- [ ] `AGENTS.md`: 只在事实真的变了时改 (门禁状态、用例数、新增不变量/计数器)。
- [ ] `docs/specs/2026-10-18-device-verification-checklist.md`: 新增计数器/告警行必须同步, 否则等于不存在。
- [ ] 本文件 §9 追加一条运行记录。

## 7. 回滚

- **未提交 (当前态)**: 整体回滚 = 按 `git status` 逐文件 `git checkout -- <tracked>` + 删除本波次新增的
  untracked 文件; 或从 §1 的备份目录恢复原文件。回滚后重跑 `assembleDebug` + `testDebugUnitTest`。
- **已提交**: `git revert <sha>` (整波次一次提交时只 revert 一个)。
- **Keystore**: 从安全副本恢复 `keystore.properties` / `keystore/release.jks`, 绝不从仓库历史找回。
- **签名变了**: 设备上必须卸载重装 (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), 数据会丢, 先提醒用户;
  重装后 `am force-stop` 再启动, 否则旧进程继续跑旧代码。
- **数据库**: 本波次若未改 DB 版本 (v7) 则无需迁移回滚; 一旦升版, 降级不受支持, 只能卸载或保留数据升级。

## 8. 未决项快照 (发布时必须逐条有结论)

| 项 | 现状 | 发布要求 |
|---|---|---|
| 真机矩阵 | 本波次 **0 次真机运行** (`2026-12-23-device-regression-plan.md` 仍是「计划, 未执行」) | 发版前按 `2026-10-18-device-verification-checklist.md` 跑 S0–S45 (+ S53 验证 `FLAG_SECURE` 逐窗口行为) |
| TOKEN/TOFU 接线 | **后端 + UI 均已接线** (2026-12-23 树内, 仅静态复核): `JschSshClient.hostKeyTrust` → `SshSessionPool`/`RemoteCommandRunner` → `KnownHostsHostKeyRepository.check()`; `di/HostKeyTrustModule` 提供进程级 Gate/Coordinator; `VpnController.pendingHostKeyTrust` + approve/reject; `SshVpnService` 五处断开路径先 `cancelPendingHostKeyTrust()`; `MainActivity` 根级 collector (`MainActivity.kt:135`) + `HostKeyTrustDialog` (`:208`, approve/reject, onDismiss=reject); onStart/onStop 维护 `setUiAvailable` (`:109-128` → `MainViewModel.setHostKeyTrustUiAvailable` → `HostKeyTrustGate.setUiAvailable`), onStop 以 `!isChangingConfigurations` 跳过旋转重建; 附加出口也拿同一个 coordinator (`TunnelPluginFactory.kt:60` 构造参数 → `clientFor` `:94` 透传, `Socks5TunnelPluginFactoryHostKeyTrustTest` 3 例)。**剩余**: 真机验证 (首连/拒绝/断开/确认期间旋转、向导指纹回填) 与迁移验证 (Gradle 单测 + 真机)。known_hosts v2 迁移 + 类型旁路补齐已在工作树实现 (`JschKnownHosts.kt:546` `migrateIfNeededLocked`), DB↔文件 heal 已落地 (`KnownHostsHostKeyRepository.kt:184` `healIfAbsent`), 但**未提交且未经 Gradle 验证**; decide 层 `uiAvailable = hostKeyTrust != null` (`KnownHostsHostKeyRepository.kt:72`, 生产恒 true), 真实可见性由闸门内部执行 | 未做到端到端 = TM-01 仍开放 → No-Go, 除非书面延期 |
| TM-01 (P0) | 首连**不再静默 TOFU** (`check()` 已走 `decideHostKeyTrust` + 闸门), 根级确认对话框已渲染并可作答 (`MainActivity.kt:135,208`); Activity 不可见时 onStop 关闸 (旋转时 `isChangingConfigurations` 跳过), 新请求立即失败而不是等满 120s (`:123-128`); 向导首连成功后回填指纹 (`ServerWizardViewModel.kt:363`, 真机未验)。**仍缺真机证据** (首连/拒绝/断开/确认期间旋转); 附加出口已接同一 coordinator (`TunnelPluginFactory.kt:94`) | 本波次必须端到端闭环 (UI + 真机弹窗/拒绝/断开) 或签字延期 |
| TM-02 (P1) | known_hosts / known_hosts_types 与密钥文件均已原子写; known_hosts v2 格式 + v1→v2 迁移 + 类型旁路补齐已在工作树实现 (`JschKnownHosts.kt:546` `migrateIfNeededLocked`: 备份 `known_hosts.bak-v1` → 补类型 → 坏行保留 → 原子替换, 失败保留 v1 下次重试), DB↔文件 heal 已落地 (`KnownHostsHostKeyRepository.kt:184` `healIfAbsent`); **未提交、未经 Gradle 验证、迁移未真机验证**。删文件/清数据不再静默 TOFU: DB 有指纹时回填 known_hosts, 完全未知时进入确认对话框, UI 不可见则立即拒绝 | 记录残留, 不阻塞但需在 handoff 写明 |
| TM-12 (P1) | 导出脱敏默认开; 剩 URL path/query、单标签主机、可关闭、**域名统计 CSV 未脱敏** | 同上 |
| TM-18 (P1) | `FLAG_SECURE` 已设; 逐窗口 (对话框/通知) 未验, 无应用启动锁 | 同上 |
| AppIconCache | `SingleFlightLruCache` 有 JVM 测试; `AppIconCache` 本身只剩薄包装 + Android 位图解码, 仍只静态审计 | 无 `AppIconCache` JVM 测试是已知缺口, 不阻塞 |
| DNS 缓存性能 | `DnsResponseCache` = access-order LRU + 私有锁; 快照只有映射表占用/应答丢弃, **没有命中率与耗时** | 上线后按 DNS 超时与失败日志判断, 再决定是否优化 |

## 9. 运行记录 (每次跑完追加)

```text
日期:        YYYY-MM-DD
HEAD:        <sha> (+ 未提交工作树)
JDK:         /opt/homebrew/opt/openjdk@17
单测:        N 用例 / 失败 N / 跳过 N
覆盖率:      overall NN.NN% (包回归: 无 / 列表+理由)
Mutation:    NN/NN 捕获 (存活: 无 / 列表)
结构门禁:    file-size N / layering N
其它:        <设备矩阵 / 延期项 / 签名核对>
判定:        Go / No-Go (理由)
```
