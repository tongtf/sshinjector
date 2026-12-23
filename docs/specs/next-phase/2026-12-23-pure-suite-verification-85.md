# 纯 JVM 套件验证 · 流 L70 (RemoteLookupTest / RemoteResolvePlannerTest)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream70-verify`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| 生产依赖 (dnsjava) | `dnsjava:dnsjava` (含传递依赖 `org.slf4j:slf4j-api 2.0.17`) | 3.6.5 |
| 协程 (生产/测试) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (`runBlocking`) | 1.10.2 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程, 不进被测代码/测试的 classpath):
`kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.2`, `org.jetbrains:annotations 23.0.0`,
以及 `kotlin-stdlib 2.4.20` (K2JVMCompiler 主类自身引用了 `kotlin.jvm.internal.markers.KMappedMarker`,
缺它会 `NoClassDefFoundError`; 它与被测代码用的是同一份 stdlib jar, 不额外引入任何库)。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`, `-no-stdlib -no-reflect` (标准库经 `-classpath`
显式给出)。测试编译额外加 `-Xfriend-paths=<classes-main>` (与 Gradle 同模块测试配置一致; 两个生产对象都是
`internal`, 没有它测试根本编译不过)。

步骤 (两段编译 + 两次运行):
1. 编译生产源 → `classes-main`: `data/remote/ssh/{RemoteLookup,RemoteResolvePlanner}.kt` +
   `domain/vpn/RemoteDomainResolver.kt` (只为一个 `RemoteResolveOutcome` sealed interface), 无诊断输出;
2. 编译测试类 → `classes-test`: `RemoteLookupTest.kt` + `RemoteResolvePlannerTest.kt`, 无诊断输出;
3. `java -cp <stdlib:dnsjava:slf4j:junit:hamcrest:coroutines:classes-main:classes-test> org.junit.runner.JUnitCore <TestClass>` (两个类分别跑一次, 再合并跑一次)。

## Suites

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.RemoteLookupTest` | `app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/RemoteLookup.kt` | Kotlin 标准库 + dnsjava (`org.xbill.DNS`) + JDK (`java.net.InetAddress`) + JUnit |
| `cn.srv0.sshinjector.data.remote.ssh.RemoteResolvePlannerTest` | `app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/RemoteResolvePlanner.kt` (+ `domain/vpn/RemoteDomainResolver.kt` 的 `RemoteResolveOutcome`) | Kotlin 标准库 + kotlinx-coroutines (`runBlocking`) + JUnit |

两个生产文件不 import Android / Hilt / Room, 所以**没有使用任何 stub**; 唯一的"额外"源码是
`RemoteDomainResolver.kt`, 它是被测代码真实依赖的 domain 类型定义, 不是替身。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `RemoteLookupTest` | OK | 13 | 0 | 0 | 0 | PASS — `OK (13 tests)`, 用时 0.071s |
| `RemoteResolvePlannerTest` | OK | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)`, 用时 0.035s |
| 合并运行 (JUnitCore 两类同进程) | OK | 21 | 0 | 0 | 0 | PASS — `OK (21 tests)`, 用时 0.129s |

用例数按 `@Test` 注解清点 (`grep -c '@Test'`: 13 / 8) 与 JUnit 实际执行数 (13 / 8, 合并 21) 逐一相符, 无遗漏、无动态过滤。

覆盖点: `RemoteLookupTest` 覆盖主机名白名单 (合法域名/punycode/IP 字面量/63 字符标签 vs 控制字符、shell 分隔符、
畸形名、超长), 查询报文 (绝对名 + RD 位 + 2 字节长度前缀 + 类型透传), `unframe` 的截断/零长/超长/多余字节拒绝,
应答解析 (保序去重、8 条上限、空/垃圾/NXDOMAIN 空表、事务 ID/问题名/问题类型不匹配拒绝、查询报文与 SERVFAIL 拒绝),
查询 ID 归一化 (0 永不出现在边界与全范围性质)。`RemoteResolvePlannerTest` 覆盖首候选成功即返回、
`Unavailable` 按 会话→DNS 轮换、全候选失败返回最后 detail、`Failed` 立刻收工不陪跑、`null` 超时归 `Failed` 并带
服务器与预算、总预算耗尽、单候选预算被剩余总预算截断、零候选不探测。

## Failures

无。21 用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 这次在 JDK 17.0.20.1 上跑, 不是 Android 运行时。`RemoteLookup` 的报文逻辑依赖 dnsjava,
  设备上跑的是同一份 dnsjava jar, 但 Android 的 `InetAddress` 文本形态 (`hostAddress` 对 IPv6 的全展开) 来自 libcore;
  本验证证明源码在标准 JVM 语义下正确, 不证明 Android 13 (minSdk 33) 上逐字节一致 (无真机证据)。
- 单 JVM 顺序执行, 无 instrumentation、无 Hilt、无 Robolectric、无覆盖率、无变异测试; 不覆盖
  ktlint/detekt/lint 门禁, 也不代表全仓其余 900+ 用例。
- 运行时 slf4j 无 provider, 打印 `No SLF4J providers were found` 并退化为 NOP logger: dnsjava 的日志不可见,
  但不影响任何断言 (被测代码不读日志)。
- 未运行 Gradle 的 `testDebugUnitTest`, 因此 JUnit 报告 XML / `testLogging` 输出形态与 CI 不同 (这里只有控制台汇总)。

## 结论

- `RemoteLookupTest`: **PASS** (13/13)。
- `RemoteResolvePlannerTest`: **PASS** (8/8)。
- 本轮**未发现真实 bug**: 两个套件对当前源码全绿, 无断言失败、无异常。
