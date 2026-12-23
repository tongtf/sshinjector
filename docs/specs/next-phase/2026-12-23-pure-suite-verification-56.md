# 纯 JVM 套件验证 · 流 27 (ServerDeleterTest)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-56`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 (与 `app/build.gradle.kts` 的 1.10.1 一致) |
| DI 注解 | `javax.inject:javax.inject` (供 `@Inject`/`@Singleton`) | 1 |
| AndroidX 注解 | `androidx.annotation:annotation-jvm` (供 `@StringRes`) | 1.9.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, **以及 `kotlin-stdlib 2.4.20`**。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <上述运行时依赖> -d <out>`。
同一次编译调用里的源码 = 真实生产/测试源码 + 一个 stub:

| 源码 | 说明 |
|---|---|
| `domain/model/DomainModels.kt` | 真实 (`ServerConfig` / `WhitelistApp`) |
| `domain/repository/ServerStore.kt` | 真实 |
| `domain/repository/LastServerStore.kt` | 真实 |
| `domain/usecase/ServerRepository.kt` | 真实 (`typealias ServerRepository = ServerStore`) |
| `domain/usecase/ServerDeletionPlan.kt` | 真实 |
| `domain/usecase/ServerDeleter.kt` | 真实 (被测对象, 含 `mergeDeleteFailures`) |
| `domain/usecase/ServerDeleterTest.kt` | 真实 (被测套件) |
| `RStub.kt` | **唯一 stub**: `DomainModels.kt` 引用 AGP 生成的 `cn.srv0.sshinjector.R`, 这里只声明它用到的 13 个 `R.string` 常量 (值 0, 编译期用, 运行期从不读取)。`androidx.annotation.StringRes` 用真实 jar, 未 stub。 |

编译退出码 **0**, 无警告 (日志 0 字节)。

运行方式: `java -cp <out:运行时依赖> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.usecase.ServerDeleterTest`,
cwd = 仓库外临时目录 (本套件不做文件 IO, cwd 不影响结果)。

## Suite

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.usecase.ServerDeleterTest` | `ServerDeleter.kt` + `ServerDeletionPlan.kt`, 经手写假件实现 `ServerStore` / `LastServerStore` | kotlinx-coroutines (core + test, `runTest` 虚拟时间) + kotlin-stdlib + JUnit |

当前 HEAD 的测试文件共 **18** 个用例 (`grep @Test` = 18, 无 `@Ignore`), 覆盖编排语义:
非 last 服务器不提升不清 last、删默认且删 last 时"删行 → 提升恰好一次 → 清 last"的顺序、
已有默认时只清 last、删唯一服务器、并发删除的读-改-写串行化 (`deleteMutex`)、删行失败不提升不清 last 且锁已释放、
提升失败仍清 last / 不误清无关 last、清理失败上抛与抑制异常链 (主异常优先)、清理失败有界重试恰好一次、
双重清理失败的上抛形态、`mergeDeleteFailures` 三条纯函数不变量 (主异常保持身份 / 无主异常返回清理异常 /
同实例不自我 suppress)、取消路径 (`finally` + `NonCancellable` 清理、锁释放)。
全部用 CompletableDeferred 闸门 + `runTest` 虚拟时间, 无 sleep。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ServerDeleterTest` | OK (exit 0, 无警告) | 18 | 0 | 0 | 0 | PASS — `OK (18 tests)`, 0.101s |
| 合计 | 1/1 OK | 18 | 0 | 0 | 0 | 全部 PASS |

用例数按 `@Test` 注解清点 (18) 与 JUnit 实际执行数 (输出 18 个点, `OK (18 tests)`) 逐一相符; 文件里没有 `@Ignore`、没有 `Assume.`。

## Failures

无。0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。被测代码是纯领域逻辑 (协程 + Mutex + 两个领域端口),
  平台差异面很小; 但 `Dispatchers.IO` 在 JVM 上真实存在, 并发用例依赖真实的挂起/唤醒 (由确定性闸门而非 sleep 驱动)。
- **`R` 是手写 stub**: 只影响 `DomainModels.kt` 的编译, 本套件从不读取 `R.string` 的值; 真实 AGP 生成的 `R` 未参与。
- **假件实现的是领域端口**: `FakeServerStore` / `FakeLastServerStore` 直接实现 `ServerStore` / `LastServerStore`,
  未触及 Room DAO、DataStore 或 Hilt 绑定; `ServerDeleter` 的真实依赖接线不在本轮范围内。
- **未运行 Gradle `testDebugUnitTest`**: 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试,
  也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余用例。
- 未编译 `ServerDeletionPlanTest` / `ServerDeleterSourceGuardTest` (不在本流范围)。

## 结论

- `ServerDeleterTest`: **PASS** (18/18)。
- 本轮**未发现真实 bug**: 当前 `ServerDeleter.kt` + `ServerDeletionPlan.kt` 的实现与套件锁定的全部不变量一致,
  无断言失败、无异常。
