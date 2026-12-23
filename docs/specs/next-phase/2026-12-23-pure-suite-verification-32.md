# 纯 JVM 套件验证 · 流 27 (CidrRouteTest / CidrRouteRawTest)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-27`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, **以及 `kotlin-stdlib 2.4.20`**。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest> -d <out>`。
生产源与测试源放在**同一次编译调用**里, 编译退出码 0, 无警告。
**本轮没有任何 stub** —— 两个套件只依赖 JDK (`java.net.InetAddress`, `java.nio.ByteBuffer`)、Kotlin 标准库与 JUnit。

## Suites

| 测试类 | 被测生产源 (最小闭包) | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.CidrRouteTest` | `domain/vpn/CidrRoute.kt` | JDK + kotlin-stdlib + JUnit |
| `cn.srv0.sshinjector.domain.vpn.CidrRouteRawTest` | `domain/vpn/CidrRoute.kt` | JDK + kotlin-stdlib + JUnit |

两个套件都只测 `CidrRoute` 这个纯值对象: `parse` 合法性/越界过滤、`matches` 的 IPv4/IPv6 边界与跨族行为、
`matchesRaw` 与 `matches` 的等价性矩阵、非零偏移、limit 语义、截断缓冲区、整型溢出偏移,
以及构造器对越界前缀长度的校验。全部地址都是 IP 字面量或手工字节数组, 不触发 DNS、无 Android 依赖、无 sleep。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `CidrRouteTest` | OK | 19 | 0 | 0 | 0 | PASS — `OK (19 tests)`, 0.05s |
| `CidrRouteRawTest` | OK | 13 | 0 | 0 | 0 | PASS — `OK (13 tests)`, 0.044s |
| 合计 | 2/2 OK | 32 | 0 | 0 | 0 | 全部 PASS |

用例数按 `@Test` 注解清点 (19 / 13) 与 JUnit 实际执行数逐一相符; 两个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

## Failures

无。两个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。`CidrRoute` 是纯算术/字节匹配,
  平台差异面很小 (`InetAddress.getByName` 对 IP 字面量的解析在 Android 与桌面 JVM 上可能有细节差别,
  但用例都用标准字面量/手工字节数组, 绕开了名字解析)。
- **最小闭包, 不是完整模块**: 只编译 `CidrRoute.kt` 一份生产源, 没有真实的调用方
  (`TcpStateMachine` 的排除路由判定 / 规则解析) —— 验证的是前缀匹配算法本身, 不是它在数据面的接线。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试,
  也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余 900+ 用例。
- `matchesRaw` 用 `ByteBuffer` 直接构造, 未覆盖 direct buffer 形态; 生产路径读的是 TUN 收到的堆内数组,
  语义等价 (`ByteBuffer.get(int)` 对两者行为一致)。

## 结论

- `CidrRouteTest`: **PASS** (19/19)。
- `CidrRouteRawTest`: **PASS** (13/13)。
- 本轮**未发现真实 bug**: 两个套件对当前源码全绿, 无断言失败、无异常。
