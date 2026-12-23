# 纯 JVM 套件验证 · 流 92 (`DataPlaneSnapshotTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-92`
> (编译输出、`run.sh`、`full.log` 都在那里)。工作树基线: `391efd8` + 本波次未提交改动
> (`DataPlaneSnapshot.kt` +35 行, `DataPlaneSnapshotTest.kt` +148/−2 行, 均已 `M`, 即下面验证的就是工作区当前状态)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、
`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0` 与
`kotlinx-coroutines-core-jvm 1.10.2`。这些只进编译器进程, **不进**被测代码/测试的运行 classpath。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect`。
测试编译需要 `-Xfriend-paths=<classes-main>`: `DataPlaneSnapshot` 是 `internal`, 而测试是独立的编译单元
(Gradle 的 Kotlin 插件在 test 编译时自动传 friend paths, 手工编译必须显式给)。

**Stub: 0 个。** `DataPlaneSnapshot.kt` 只依赖 Kotlin 标准库 (locale 固定用全限定名 `java.util.Locale.ROOT`),
测试只依赖 JUnit4 —— 纯渲染器, 不需要任何 Android 类或资源类。

命令 (essence, 完整脚本见产物目录的 `run.sh`):

```bash
# 1) 生产源
java -cp <compiler-embeddable:stdlib:script-runtime:daemon:trove4j:annotations-23:coroutines-1.10.2> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib> -d classes-main -jvm-target 17 -no-stdlib -no-reflect \
  app/src/main/java/cn/srv0/sshinjector/domain/vpn/DataPlaneSnapshot.kt
# 2) 测试
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <stdlib:junit:hamcrest:classes-main> -d classes-test \
  -jvm-target 17 -no-stdlib -no-reflect -Xfriend-paths=classes-main \
  app/src/test/java/cn/srv0/sshinjector/domain/vpn/DataPlaneSnapshotTest.kt
# 3) 运行
java -cp <stdlib:junit:hamcrest:classes-main:classes-test> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.DataPlaneSnapshotTest
```

## Suite

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.DataPlaneSnapshotTest` | `domain/vpn/DataPlaneSnapshot.kt` (`render()` 文案/分隔符/省略语义 + `bytesText`/`rateText` 算术) | JUnit4 (无 mock、无协程、无 Android 类型) |

生产源 1 个, 编译出 **2 个 class** (data class + `Companion`); 测试源 1 个, 编译出 **1 个 class**。
两次编译 (main / test) 均退出码 0、**0 error、0 warning**。

覆盖点: 方向语义 (`upBytes` = 读 TUN = 上行 / `downBytes` = 写 TUN = 下行)、全部排障字段存活、
`日志丢弃` / `审计日志` / `DNS 代际拒绝` / `reconciler 子任务` 的 0 显式渲染与字段顺序、
单字段变化不得扰动其余字节 (逐字对账)、计数器互相独立、故障归因与出口诊断的省略/追加顺序、
`bytesText` 各档位、`rateText` 的整数除法与无基线回退, 以及两条 golden 全串。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `DataPlaneSnapshotTest` | OK (两趟均 exit 0, 0 warning) | 24 | 0 | 0 | 0 | PASS — `OK (24 tests)` |

- 用例数按 `@Test` 注解清点 = **24**, 与 JUnit 实际执行数 (24 个点, 无 `S`/`F`/`E` 标记) 一致; 无 `@Ignore`、无 `Assume.`。
- 共运行 **3 次** (1 次首跑 + 2 次稳定性复跑): 均 `OK (24 tests)`, 首跑用时 0.039s。

## Failures

无。24 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时; 本套件是纯逻辑类, 不加载任何 Android 框架方法, 本验证没有也不需要 `android.jar`。
- **只验证这一个套件**: 只编译了它的闭包 (1 个生产源 + 1 个测试源), 不代表全仓其它源码或用例。
- 依赖版本取自缓存而非 Gradle 解析结果; 没有覆盖率、变异测试、ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。
- 结论只描述编译那一刻的树: HEAD `391efd8` + 这两个文件的本波次未提交改动。

## 结论

- `DataPlaneSnapshotTest`: **PASS (24/24)**, 3 次运行全绿。
- 本轮**未发现真实 bug**: 当前工作区源码下, 快照渲染的方向语义、字段顺序、0 显式渲染、单字段隔离性与 golden 全串全部符合断言, 无断言失败、无异常、无跳过。
