# 纯 JVM 套件验证 · 流 12 (PooledSessionIdentityTest)

> 2026-12-23 流程逻辑波次, 只读验证流: 不调 Gradle/gradlew, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream12-verify`
> (含 `build.sh`、`assemble_deps.py`、`deps.txt`、编译产物与每次运行的 JUnit 输出 `run*.log`)。
> 被编译的是**工作区当前状态** (HEAD `391efd8`, `SshSessionPool.kt` 有未提交改动), 不是某个 commit:
> `SshSessionPool.kt` sha256 前 16 位 `6a98558ba7de76d3`, 测试文件 `73cdfcb2e3324533`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito.kotlin:mockito-kotlin` → `mockito-core` / `byte-buddy`(+agent) / `objenesis` (inline mock maker) | 5.4.0 → 5.12.0 / 1.14.15 / 3.3 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` / `-test-jvm` | 1.10.1 |
| SSH 库 | `com.github.mwiede:jsch` (测试 mock 的 `Session` 类型) | 2.28.7 |
| Android 框架签名 | 本地 SDK `platforms/android-37.0/android.jar` | API 37 |
| Compose 编译器插件 | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` (编译整个 main 源集必需) | 2.4.20 |

**依赖 classpath 的组装 (无 Gradle)**: `assemble_deps.py` 解析上次构建留下的 unit-test lint 模型
`app/build/intermediates/unit_test_lint_model/debug/generateDebugUnitTestLintModel/debug-artifact-libraries.xml`,
取每条库记录的 `jars` 路径, 得到 **135 个已解析 jar, 全部存在** (含 `debugUnitTest` 的 implementation/testImplementation
依赖及其 AAR 解包产物)。编译器**自身**进程的附加 jar (不进被测代码 classpath): `kotlin-script-runtime 2.4.20`、
`kotlin-reflect 2.3.20`、`trove4j 1.0.20200330`、`annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.2`。

**编译参数**: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`, main 源集另加
`-Xplugin=<compose plugin>`; 测试加 `-Xfriend-paths=<classes-main>` (等价 Gradle 同模块测试对 `internal` 的可见性)。

步骤:

1. **编译生产源**: `app/src/main/java` 全部 **291 个 `.kt`** + KSP 生成的 5 个 Room `*_Impl.kt`
   → `classes-main` (**1632 个 class**), 退出码 0, 无 error (加 `-nowarn` 只为让日志可读)。
   classpath = 135 jar + `android.jar` + 上次构建的 `R.jar`
   (`app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar`) + 用 `javac` 编出的
   `BuildConfig` + 上次构建的 Hilt/Dagger/Room Java 产物
   (`app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes`)。
   **没有任何生产代码被 stub 或裁剪。**
2. **编译测试**: `PooledSessionIdentityTest.kt` 一个文件 → `classes-test` (1 个 class), 退出码 0。
3. **运行**: `java -ea -XX:+EnableDynamicAgentLoading -cp <classes-test:classes-main:135 jars:android.jar> org.junit.runner.JUnitCore cn.srv0.sshinjector.data.remote.ssh.PooledSessionIdentityTest`
   (`-ea` 对齐 Gradle Test 默认开启 assertions; `-XX:+EnableDynamicAgentLoading` 是 JDK 17 上 Mockito inline mock maker 自挂 agent 所需)。

**唯一运行时环境说明**: 本套件不执行任何 Android 代码 (`PooledSession` 只依赖 `Session` 与 `CoroutineScope`),
所以**不需要**手写 `android.util.Log` 空实现; `android.jar` 留在 classpath 上只为类型解析。
没有任何手写 stub。

## Suite

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.PooledSessionIdentityTest` | `SshSessionPool.kt` 的 `PooledSession` (身份 = `session` + `scope`; 其余可变状态是 body 属性) | JUnit4 + kotlinx-coroutines-test (`TestScope`) + mockito-kotlin (`Session` mock) + JSch + JDK |

11 个 `@Test`, 覆盖: body 属性不进 equals/hashCode; 每个可变字段变化后 `pool.indexOf` 仍命中正确槽位
(`ConcurrentLinkedQueue`); 构造参数仍参与相等性; 兼容构造器只写 body 属性; 每条条目 `activeChannels` 独立;
`copy()` 只复制身份、计数器全新; `copyPreservingStall()` 保留 stall 但计数器全新; 注入计数器不参与 equals;
可变字段变化不破坏 hash 查找。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `PooledSessionIdentityTest` | OK | 11 | 0 | 0 | 0 | PASS (`OK (11 tests)`) |

- 源码 `@Test` 清点 = 11, 与 JUnit 实际执行数逐一相符, 无遗漏、无动态过滤。
- 全量 main 编译路径下独立运行 **3 次**: `OK (11 tests)`, 用时 0.919s / 1.028s / 0.908s。
- 另外在中间态 (见 Failures) 用回退路径 (只从源码编 `SshSessionPool.kt`, 其余 main 类取上次构建的
  `classes.jar` + `-Xfriend-paths`) 也跑了 **3 次**: `OK (11 tests)`, 0.804s / 0.947s / 0.712s。
  6 次运行全部 11/11。

## Failures

最终配置下无失败 (0 failure / 0 error / 0 skip), 因此**不存在"首个失败"**。

如实记录组装过程中的一次**环境性**中断 (不是产品缺陷, 也不是本套件的失败):

- 第一次全量 main 编译 (14:49) 在**无关文件** `domain/vpn/SshIoDispatcher.kt:175` 报
  `error: unresolved reference 'shutdown' on receiver of type 'Executor'`。该文件当时正被另一条流并发修改
  (14:49 的未提交状态里 `override val executor: Executor` 上调用了 `executor.shutdown()`)。
- 本流是只读的, 不修别人的文件; 先用回退路径完成验证 (上表 3 次)。
- 该流在 14:51 修好 (`this@SshIoDispatcher.executor.shutdown()`), 随后全量 main 编译重跑
  **退出码 0** (42s), 测试重编重跑仍是 11/11。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时 (ART)。没有 Robolectric, 没有 instrumentation,
  没有 Hilt 图; Android 框架类仅用于类型解析。
- **依赖版本来自上次构建的 lint 模型**, 不是本次 Gradle 实际解析出的依赖图; 135 个 jar 全部存在,
  但若本轮 `app/build.gradle.kts` 又增删了依赖, 这里可能落后一版 (无 Gradle 可核对)。
- **生成 Java 来自上次构建**: Hilt/Dagger/Room 的 Java 产物与 `BuildConfig` 用旧输出, `R.jar` 用上次构建的资源符号;
  被测 Kotlin 源 (含 `SshSessionPool.kt`) 全部从当前工作区源码重编。
- 源码快照 = 执行时刻的工作区, 多流并发编辑中; 两个被验证文件都是未提交修改 (HEAD `391efd8`)。
  两个文件的 sha256 前 16 位见文首。
- `-Xfriend-paths` 是对 Gradle `internal` 可见性的近似, 不是真实模块配置。
- 单 JVM 顺序执行, 无覆盖率、无变异测试, 不覆盖 ktlint/detekt/lint 门禁, 也不代表全仓其余用例。
  本套件是纯逻辑用例 (无真实线程等待、无时序敏感断言), 连跑稳定只能说明这批断言当前全绿,
  不能替代变异冒烟对"用例有判定力"的门禁。

## 结论

- `PooledSessionIdentityTest`: **PASS** (11/11, 共 6 次独立运行, 两条编译路径)。
- 本轮**未发现真实 bug**: 套件对当前工作区源码全绿, 无断言失败、无异常、无跳过。
  唯一一次编译失败来自另一条流 14:49 的中间态编辑 (`SshIoDispatcher.kt`), 与该套件无关, 且已被该流在 14:51 修复。
