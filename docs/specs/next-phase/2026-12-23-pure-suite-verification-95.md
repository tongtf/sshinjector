# 纯 JVM 套件验证 · 流 95 (`TcpStateMachineSourceGuardTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-95`
> (编译输出、`run.sh`、`full.log` 都在那里)。工作树基线: `391efd8` + 本波次未提交改动。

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
`org.jetbrains:annotations 23.0.0`, **以及 `kotlinx-coroutines-core-jvm 1.10.1`**。
首次调用编译器时缺 coroutines, 编译器进程直接 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`
(在 `KotlinCoreApplicationEnvironment.createApplication` 处) —— 这是编译器运行时的依赖, 不是被测代码的问题;
补上该 jar 后正常。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest> -d <out> <测试源>`,
单趟编译, 退出码 0, **无任何编译警告**。

运行方式:
```
java -cp <test-classes:stdlib:junit:hamcrest> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.domain.vpn.TcpStateMachineSourceGuardTest
```
分别在 **仓库根** 与 **`app/`** 两个 cwd 下执行 (该守卫的 `readSource` 显式兼容两种 cwd)。

### Stubs

**无需任何 stub**。该守卫只读源码文本 (`java.io.File`) 并用 JUnit 断言, 不加载 Android 框架、不碰
`TcpStateMachine` 的任何类/字段, 因此没有手写替身。

## Suite

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.TcpStateMachineSourceGuardTest` | 源码文本守卫: `domain/vpn/TcpStateMachine.kt` + `domain/vpn/TcpFakeIpLease.kt` 的结构不变量 | JUnit4 仅此一项 |

5 条 `@Test` (无 `@Ignore`、无 `Assume.`):

1. `connection map is only removed by the two-arg identity remove` — `tcpConnections.remove` 全源码恰好 1 处且为 `remove(key, conn)`;
2. `closeTcpConnection claims the connection before any side effect` — `Closed` 判重与置位在同一 `synchronized(conn)` 内, 且早于第一个副作用;
3. `reset closes every entry instead of replacing that with a map clear` — `reset()` 在快照循环里逐个 `closeTcpConnection`, `clear()` 不得取代它;
4. `markEstablished re-checks Closed inside the lock before acquiring` — `Closed` 复查在锁内, 假 IP 与分类名额 acquire 都在复查之后;
5. `fake ip release is gated by the fakeIpAcquired flag` — `releaseUnusedFakeIps` 在 `synchronized(conn)` 内调用, 且 `fakeIpAcquired` 闸门早于计数递减。

两个源码文件都由守卫自身读到 (仓库根下走 `app/<相对路径>`, `app/` 下走 `<相对路径>`), 本轮均存在、均被真实读取。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TcpStateMachineSourceGuardTest` | OK (exit 0, 无警告) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)` |

- **cwd = 仓库根**: 两次运行均 `OK (5 tests)` (首跑 0.068s)。
- **cwd = `app/`**: 两次运行均 `OK (5 tests)` (首跑 0.034s)。
- 用例数按 `@Test` 注解清点 = 5, 与 JUnit 实际执行数 (5 个点, 无 `S`/`F`/`E` 标记) 一致。
- 无任何 stderr 输出。

## Failures

无。5 个用例 0 失败、0 错误、0 跳过, 两个 cwd 下共 4 次运行全部通过, 因此不存在"首个失败"。

## Limitations

- **只是结构守卫**: 断言是对源码文本的下标比较 (花括号配对已 brace-aware, 跳过注释/字符串/字符字面量),
  证明的是"这些结构不变量在当前源码形态下成立", 不是 `TcpStateMachine` 的运行时行为。行为面仍由
  `TcpEstablishedGuardTest` / `TcpCloseBannerTest` / `TcpWindowGateTest` 等套件覆盖, 本轮未运行它们。
- **文本匹配对重构敏感**: 守卫依赖固定签名/标记文本 (如 `internal fun closeTcpConnection(`、
  `releaseUnusedFakeIps(conn)`)。等价重构 (改名/换写法) 会让它失败或需要同步更新, 这属于守卫的预期代价, 不是数据面缺陷。
- **只证明 JVM 行为**: 在 macOS JDK 17.0.20.1 上运行, 不是 Android 运行时 (本套件与 Android 无关, 影响很小)。
- **只验证这一个套件**: 不代表全仓其余用例; 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging`
  输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁。
- 编译器进程额外依赖 `kotlinx-coroutines-core-jvm` (见 Toolchain); 这是工具链装配细节, 与仓库依赖无关。

## 结论

- `TcpStateMachineSourceGuardTest`: **PASS (5/5)**, 仓库根与 `app/` 两个 cwd 下各跑两次全部通过。
- 本轮**未发现真实 bug**: 当前源码仍满足关闭/重置路径的全部 5 条结构不变量 (identity remove、
  幂等守卫先于副作用、reset 逐个关闭、markEstablished 锁内复查、假 IP 归还闸门)。
