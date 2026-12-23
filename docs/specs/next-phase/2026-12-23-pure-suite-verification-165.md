# 纯 JVM 套件验证 · 流 S36 (DnsDeliveryGenerationTest)

> 2026-12-23 OCR-review 修复波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream36-verify`。
> 编译的树 = `HEAD 24d0287` + 当前未提交工作树 (直接读磁盘上的 `app/src/main/java` 与 `app/src/test/java`, 不是 HEAD 提交)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`)、本机 Android SDK 与上一次构建留下的 `app/build` 产物 (只读), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Compose 编译器插件 | `kotlin-compose-compiler-plugin-embeddable` (`-Xplugin`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (随依赖 Classpath) | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock 框架 | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` / `net.bytebuddy:byte-buddy(-agent)` / `org.objenesis:objenesis` | 5.12.0 / 5.4.0 / 1.14.15 / 3.3 |
| Android 平台 jar | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` (API 37) | API 37 |
| 依赖 Classpath | 上一次 debug 单测构建的 lint model (`app/build/intermediates/unit_test_lint_model/.../debug-artifact-libraries.xml`) 里的 **135 个 jar**, 逐个核实存在 | 上次构建快照 |
| 生成符号 | `R.jar` (`app/build/intermediates/compile_r_class_jar/.../R.jar`) + `javac/.../classes` (BuildConfig/Hilt 汇总) | 上次构建 |
| KSP 生成源 (只读) | `app/build/generated/ksp/debug/kotlin` (5 个 `.kt`) 与 `.../java` (194 个 `.java`), 只作解析输入 | 上次构建 |

编译器**自身**进程的附加 jar (不进被测代码/测试的 Classpath): `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17`、`-opt-in=kotlin.RequiresOptIn`、`-no-stdlib` (标准库经 `-classpath` 显式给出); 主源编译用 `-no-jdk` (SDK `android.jar` 自带 `java.*` stub); 测试编译加 `-Xfriend-paths=<classes-main>`, 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`TunWriter.sessionTagForTest`、`dnsSessionGeneration`、`VpnController.reconcilerScope` 等都是 `internal`)。

三条编译命令的核心 (完整驱动脚本在产物目录 `run.sh`):

```bash
JAVA=/opt/homebrew/opt/openjdk@17/bin/java
# 1) 生产源 + KSP 生成源 → out/main (292 kt + 5 ksp-kt + 194 ksp-java)
$JAVA -Xmx5g -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-jdk -no-stdlib -classpath "$DEPS:$R_JAR:$JAVAC_CLASSES:$ANDROID_JAR" \
  -d out/main -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xplugin="$COMPOSE" $MAIN_SRCS
# 2) 测试源 (3 个文件) → out/test
$JAVA -Xmx3g -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-jdk -no-stdlib -no-reflect \
  -classpath "$DEPS:$R_JAR:$JAVAC_CLASSES:$ANDROID_JAR:out/main:$TEST_LIBS" \
  -Xfriend-paths=out/main -d out/test -jvm-target 17 -opt-in=kotlin.RequiresOptIn $TEST_SRCS
# 3) 运行 (cwd = 仓库根; 结构守卫用例按 cwd 找 app/src/main/...)
$JAVA -Xmx2g -cp "out/stub:out/test:out/main:$DEPS:$R_JAR:$TEST_LIBS:$ANDROID_JAR" \
  -Djdk.attach.allowAttachSelf=true \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.usecase.DnsDeliveryGenerationTest
```

**Stub 说明 (最小)**: 只有 `android.util.Log` 一个手写 stub (`stub-src/android/util/Log.java`, 编译到 `out/stub` 并排在运行时 Classpath 最前): `v/d/i/w/e/wtf/println` 返回默认值, `isLoggable` 恒 `false`, 与 AGP `testOptions.unitTests.isReturnDefaultValues = true` 的单测语义一致 (`VpnController.kt` 顶层 `IS_DEBUG = Log.isLoggable(...)` 在类加载时就会执行)。其余 Android 类由 SDK `android.jar` 提供: 本套件只在 Mockito mock 的类型位置见到它们 (`android.content.Context` 等), mock 拦截后不会执行 stub 方法。没有任何生产类被 stub 或替换。

## Suite

| 测试类 | 被测生产源 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.domain.usecase.DnsDeliveryGenerationTest` | `domain/usecase/VpnTunIo.kt`、`domain/usecase/VpnPacketRouting.kt`、`domain/vpn/TunWriter.kt`、`domain/vpn/DnsInterceptor.kt` + `DnsResponseQueue.kt`、`domain/vpn/StageCounters.kt`、`domain/obs/AppLogHub.kt`、`domain/usecase/VpnController.kt` | JUnit + Mockito 5 (inline mock maker) + kotlinx-coroutines + 真实回环 UDP socket (127.0.0.1, 不绑特权端口) |

测试装置: `testing/TcpStateMachineFixture.kt` (内含 `VpnControllerFixture`) 与 `testing/FakeTunSink.kt`, 与用例一起编译。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `DnsDeliveryGenerationTest` | OK (0 warning) | 11 | 0 | 0 | 0 | PASS |

- 用例数按 `@Test` 注解清点 = **11**, JUnit 实际执行 `Tests run: 11`, 逐一相符, 无动态过滤。
- 运行输出: `OK (11 tests)`, 用时 1.604s。
- 再重复运行 3 次 (不重编译): 3 × `OK (11 tests)` —— 并发/闩锁用例 (有界等待) 无抖动。
- 生产源编译: exit 0, **1662 个 class**, 只有 2 条既有 warning (`PacketProcessor.kt:157/183` 的 `ThreadLocal.get()` 平台可空性), 与 `2026-12-23-main-compile-probe.md` 记录一致, 不是本轮改动引入。

## Failures

无。0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 + macOS, 不是 Android 运行时; `android.util.Log` 是 return-defaults stub, `android.jar` 里其它类只以 mock 类型出现, 不覆盖真实设备上的 `Log`/binder/keystore 行为。
- `-Xfriend-paths` 是对 Gradle `internal` 可见性的近似, 不是真实模块配置; 只影响"能否编译", 不影响已通过用例的语义。
- 主源编译复用上一次 Gradle 构建的 KSP 生成源 (`app/build/generated/ksp`, 只读): 若工作树改动触及 Room/Hilt 生成代码而快照过期, 只可能影响主源编译, 不影响本套件实际加载的手写生产类; 本次编译 0 error。
- Mockito 5 inline mock maker 在 JDK 17 上运行 (显式传 `-Djdk.attach.allowAttachSelf=true` 让 byte-buddy agent 自附加); mock 语义与 Gradle 单测一致, 但 JVM 参数不是由 Gradle 注入的。
- 单 JVM 顺序执行, 无 instrumentation、无 Hilt、无 Robolectric、无覆盖率、无变异测试; 不覆盖 ktlint/detekt/lint 门禁, 也不代表全仓其余用例。
- 用例 `a bypass task whose generation still matches runs` 会开真实 `DatagramSocket` 向 `127.0.0.1:53` 发包 (不绑特权端口, socket 在 protect 回调里立即关闭, 失败路径也被断言吸收); 依赖本机回环网络, 在无回环的环境里可能表现不同。

## 结论

- `DnsDeliveryGenerationTest`: **PASS** (11/11, 4 次运行全绿)。
- 本轮**未发现真实 bug**: 该套件对当前工作树源码全绿, 无断言失败、无异常、无跳过。
