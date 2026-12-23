# 纯 JVM 套件验证 · 流 94 (`TunnelManagerExitStateSourceGuardTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-94`
> (编译输出、`run.sh`、`full.log` 都在那里)。工作树基线: `391efd8` + 本波次未提交改动。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, **以及 `kotlin-stdlib 2.4.20`**。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest> -d <out>`,
**单趟**只编译测试源本身:

- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/tunnel/TunnelManagerExitStateSourceGuardTest.kt`

该守卫只在**运行期读源码文本** (`java.io.File` + JUnit 断言), 不 import 任何生产类, 因此
**不需要编译任何主源码, 也没有任何 stub**。

### cwd 两种模式

`readSource(relative)` 的候选是 `File(relative)` 与 `File("app/$relative")`, 即同时兼容
cwd = `app/` (Gradle 单测的 cwd) 与 cwd = 仓库根; 被读的真实源码是
`app/src/main/java/cn/srv0/sshinjector/domain/vpn/tunnel/TunnelManager.kt`。
两种 cwd 都实际跑过 (见 Results)。

运行方式:
```
java -cp <test-classes:stdlib:junit:hamcrest> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManagerExitStateSourceGuardTest
```

## Suite

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.tunnel.TunnelManagerExitStateSourceGuardTest` | `TunnelManager.kt` 的失败出口状态结构不变量 (`FailedExit` 不持插件 / 失败分支在 stateLock 内、identity remove 之后登记 / `publishExits` 同临界区读两张表并映射 `ExitHealth.Failed` / `stopExit`、`stopAll` 摘两张表 / `exit`、`exitsSnapshot` 只读活动表 / 缺文件显式失败并带绝对候选路径) | JUnit4 + `java.io.File`; 无 Android/Hilt/Mockito/协程依赖 |

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `TunnelManagerExitStateSourceGuardTest` | OK (exit 0, 无警告) | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)` |

- 两种 cwd 各跑一遍: 仓库根 `OK (8 tests)` (0.087s), `app/` `OK (8 tests)` (0.070s)。
- 仓库根 cwd 再复跑 3 次, 全部 `OK (8 tests)`。
- 用例数按 `@Test` 注解清点 = 8, 与 JUnit 实际执行数 (8 个点, 无 `S`/`F`/`E` 标记) 一致。
  文件里没有 `@Ignore`、没有 `Assume.`。
- 覆盖点: `FailedExit` private 且无 `plugin` 引用; `startExit` 中 `failedExits` 唯一登记点且落在
  `synchronized(stateLock)` 块内、晚于双参 `exits.remove(id, entry)`; `publishExits` 同锁读两张表、
  两次 `toSnapshot` 映射顺序正确、`+ failed` 在 `exits.values` 之后、失败条目 `health = ExitHealth.Failed`;
  `stopExit` 锁内摘两表、仅失败记录也发布、`disconnect` 在锁外; `stopAll` 同临界区清两表后才发布;
  `exit`/`exitsSnapshot` 不碰 `failedExits`; 缺文件时异常信息包含两个候选的绝对路径。

## Failures

无。8 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 上读源码文本的行为**: 在 macOS JDK 17.0.20.1 上运行; 守卫验证的是**当前工作树**的
  `TunnelManager.kt` 文本结构, 不是 Android 运行时行为, 也不编译/执行 `TunnelManager` 本身
  (行为面由 `TunnelManagerExitTest` 覆盖, 不在本流范围)。
- **结构守卫的固有局限**: 断言基于文本下标与花括号配对, 源码若被大改 (重命名/重排) 守卫会先红,
  但这只说明结构变化, 不等价于行为回归; 反之, 语义等价的结构不变量它也只能覆盖注释里列出的 6 条。
- **只验证这一个套件**: 不代表全仓其余用例; 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging`
  输出形态, 没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁。

## 结论

- `TunnelManagerExitStateSourceGuardTest`: **PASS (8/8)**, 仓库根与 `app/` 两种 cwd 均通过, 复跑稳定。
- 本轮**未发现真实 bug**: 当前 `TunnelManager.kt` 满足守卫的全部结构不变量, 无断言失败、无异常。
