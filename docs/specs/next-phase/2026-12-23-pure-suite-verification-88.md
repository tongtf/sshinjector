# 纯 JVM 套件验证 · 流 L74 (AutoTunerTest / UsageRecommendationTest / DnsMapLimitsTest / FakeIpCounterClampTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream74-verify`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`), arm64 | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| DNS 库 | `dnsjava:dnsjava` (`org.xbill.DNS.Name/Record/Type`) | 3.6.5 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.2 |
| 注解 | `javax.inject:javax.inject` / `androidx.annotation:annotation-jvm` (`@VisibleForTesting`) | 1 / 1.9.1 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, 不进被测代码/测试的 classpath):
`kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.2`, `org.jetbrains:annotations 23.0.0`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`, `-opt-in=kotlin.RequiresOptIn`, `-no-stdlib -no-reflect` (标准库经 `-classpath` 显式给出)。测试编译额外加 `-Xfriend-paths=<classes-main>` (与 Gradle 同模块测试配置一致; 两组测试都访问 `internal` 成员, 这一项是必需的)。

步骤 (每组两段编译 + 逐套件运行):
1. 编译生产源 → `classes-main-{a,b}` (全部 exit 0, 零诊断);
2. 编译测试类 → `classes-test-{a,b}` (全部 exit 0, 零诊断);
3. `java -cp <stdlib:coroutines:junit:hamcrest:…:classes-main:classes-test> org.junit.runner.JUnitCore <套件>`。

## Suites

| 测试类 | 被测生产源 (全部为真实源码) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.AutoTunerTest` | `domain/vpn/AutoTuner.kt`; 模型 `domain/model/ResourceProfile.kt` (`ResourceTier`/`AppCategory`/`CategoryQuota`/`ProfileLimits`); `AppUsageSummary` 来自 `domain/vpn/AppUsageStore.kt` (为编译它一并引入同文件依赖的 `AppUsagePersistence.kt`/`ResourceLimits.kt`) | Kotlin 标准库 + coroutines + `javax.inject` + JUnit |
| `cn.srv0.sshinjector.domain.vpn.UsageRecommendationTest` | `domain/vpn/UsageRecommendation.kt`; 同上模型与 `AppUsageSummary` | 同上 |
| `cn.srv0.sshinjector.domain.vpn.DnsMapLimitsTest` | `domain/vpn/DnsInterceptor.kt` + `DnsFakeIp.kt` + `DnsCache.kt` + `LruStringMap.kt` + `AdBlocker.kt` + `GfwListMatcher.kt`; `domain/obs/LogLevel.kt` | Kotlin 标准库 + coroutines (`Channel`) + dnsjava + `javax.inject` + `androidx.annotation` + JUnit |
| `cn.srv0.sshinjector.domain.vpn.FakeIpCounterClampTest` | 同上 (clamp 是 `DnsFakeIp.kt` 里的实例扩展函数) | 同上 |

**Stub 清单 (只在仓库外的验证目录里, 不是对源码的修改)**:

- `android.util.Log` (no-op `object`, 只覆盖 `d/w/e/i/v`) —— Android 框架类, JVM 上不存在;
- `cn.srv0.sshinjector.data.local.DomainListManager` —— 只保留编译所需的类型与 `matches(host: String)` (签名与真实文件 `data/local/DomainListManager.kt:114` 一致), 恒返回 false; 真实实现拖入 Room/Preferences, 与本波四套件无关;
- `cn.srv0.sshinjector.domain.usecase.VpnController` —— 只保留 companion 日志 sink `appLog` / `appLogThrottled` (参数名与默认值和真实文件 `domain/usecase/VpnController.kt:305-324` 一致); 真实类是 557 行的 VPN 编排类, 其日志 sink 正是 AGENTS.md 允许 stub 的那一项。

除此之外没有任何替身: `LogLevel`、`AdBlocker`、`GfwListMatcher`、`LruStringMap`、`DnsCache`、`DnsFakeIp`、`DnsInterceptor`、`ResourceProfile`、`AutoTuner`、`UsageRecommendation`、`AppUsageStore`、`AppUsagePersistence`、`ResourceLimits` 全部按仓库里的原文编译。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `AutoTunerTest` | OK | 11 | 0 | 0 | 0 | PASS — `OK (11 tests)`, 用时 0.066s |
| `UsageRecommendationTest` | OK | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)`, 用时 0.049s |
| `DnsMapLimitsTest` | OK | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)`, 用时 0.051s (共跑 4 次, 全绿) |
| `FakeIpCounterClampTest` | OK | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 用时 0.067s (共跑 4 次, 全绿) |

合计 34 用例。用例数按 `@Test` 注解清点 (`grep -c '@Test'` = 11/7/7/9) 与 JUnit 实际执行数逐一相符, 无遗漏、无动态过滤。

覆盖点摘要:
- `AutoTunerTest`: 配额样本门槛与 5pp 防抖、和恒为 100 且保底/下限不被违反、极端分布下仍全量重分配、`minConns` 保留、部分现有配额也产出可落库分布; 单应用上限只给大户建 (`PEAK`, 峰值+2)、手动 uid 永不触碰、长期闲置的自动上限撤销 (`UNUSED`)、样本不足不猜; 未知应用按流量形状归类 (下载/浏览器/社交通讯/不明显保持 OTHER)。
- `UsageRecommendationTest`: 初始建议 = 峰值+余量、有上限时只升不降 (ratchet)、下限 4 在 0..64 全峰值域成立、三项样本门槛、排序按增幅降序。
- `DnsMapLimitsTest`: `applyMapLimits` 只在容量**变化**时整表重建 (缩/增都算)、假/真/缓存三表互相独立、缓存按 LRU 精确压到容量且过期优先、非正容量整次忽略、重复同值下发不重建。
- `FakeIpCounterClampTest`: 无符号 clamp 的五条属性 (不低于基线、不低于已见最大值、等于三者无符号最大、幂等、双参数单调) + 历史回归 (负计数器不得塌成 0) + `maxSeen` 超 32 位先掩码。

## Failures

无。34 用例 0 失败、0 错误、0 跳过, 不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 这次在 JDK 17.0.20.1 上跑, 不是 Android 运行时; `android.util.Log` 是 no-op stub, 因此日志内容/级别不在验证范围内 (四套件都不断言日志)。
- **Stub 的边界**: `DomainListManager` 恒返回 false、`VpnController` 的日志 sink 不落盘。四套件都不触碰域名名单与日志链路; 换成真实实现只会增加依赖, 不会改变被测逻辑。
- `DnsMapLimitsTest` 的 KDoc 说"映射表与容量都是 companion 上的共享状态", 但当前源码里它们是**实例字段** (`DnsInterceptor.kt:415-427`)。这不影响结果 (每个用例先 `baseline()` 建自己的实例, `@After` 再建一个新实例恢复默认容量), 属于注释与代码的陈旧描述, 不是行为缺陷。
- 单 JVM 顺序执行, 无 instrumentation、无 Hilt、无 Robolectric、无覆盖率、无变异测试; 不覆盖 ktlint/detekt/lint 门禁, 也不代表全仓其余用例。
- 未运行 Gradle 的 `testDebugUnitTest`, 因此 JUnit 报告 XML / `testLogging` 输出形态与 CI 不同 (这里只有控制台汇总)。

## 结论

- `AutoTunerTest`: **PASS** (11/11)。
- `UsageRecommendationTest`: **PASS** (7/7)。
- `DnsMapLimitsTest`: **PASS** (7/7)。
- `FakeIpCounterClampTest`: **PASS** (9/9)。
- 本轮**未发现真实 bug**: 四套件对当前源码全绿, 无断言失败、无异常。
