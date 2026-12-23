# 纯 JVM 套件验证 · 流 L75 (`VpnTunWriterWiringTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream89-verify`。
> 源码快照 (16:34 本地拷贝, HEAD `391efd8`, 工作树含未提交改动):
> `VpnTunWriterWiringTest.kt` = `52248f46…7b0d8d`, `testing/TcpStateMachineFixture.kt` = `52b12142…11dd09c`,
> `testing/Wait.kt` = `1e813c05…96b33a1`, `testing/FakeTunSink.kt` = `74f7d4c4…02edf26e`,
> `domain/usecase/VpnTunIo.kt` = `5f3b03c0…2e2c82a`, `domain/vpn/TunWriter.kt` = `04341933…e080528`
> (验证期间仓库仍被其它流并发修改, 结果只对该快照负责; 落笔时复核上述文件哈希未变)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (入口 `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 反射 (仅运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存中最高版本) |
| 协程 | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| 协程测试 (`runTest`/`advanceUntilIdle`) | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 1.14.15 / 3.3 |
| 注入/DI 注解 | `javax.inject:javax.inject` / `com.google.dagger:dagger` / `hilt-core` / `hilt-android` (AAR classes) | 1 / 2.60.1 / 2.60.1 / 2.60.1 |
| Room | `androidx.room:room-common-jvm` / `room-migration-jvm` / `room-runtime-android` (AAR classes) | 2.8.4 |
| AndroidX | `androidx.annotation:annotation-jvm` / `androidx.datastore:{datastore-core, datastore-preferences-core, datastore-preferences}` (AAR classes) / `androidx.sqlite:{sqlite, sqlite-framework}` (AAR classes) | 1.9.1 / 缓存版本 / 缓存版本 |
| SSH / 加密 / DNS | `com.github.mwiede:jsch` / `org.bouncycastle:bcprov-jdk18on` / `dnsjava:dnsjava` / `org.slf4j:slf4j-api` | 2.28.7 / 1.85.2 / 3.6.5 / 2.0.17 |
| Android API stub (编译 + 运行期) | `android-37.0/android.jar` (`/opt/homebrew/share/android-commandlinetools/platforms/`) | 对应 compileSdk 37 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1`。

命令 (逐字, 完整 classpath 由 `env.sh` 从缓存拼出):

```bash
WORK=/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream89-verify
# 1) 生产源编译 → out/ (201 个真实 .kt + 2 个 stub)
java -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath "$LIBS" -d "$WORK/out" @"$WORK/main-sources.txt"
# 2) 测试源编译 → test-out/ (4 个文件)
java -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -Xfriend-paths="$WORK/out" -classpath "$WORK/out:$LIBS" \
  -d "$WORK/test-out" @"$WORK/test-sources.txt"
# 3) 运行 (-ea: Gradle test task 默认开断言)
java -ea -cp "$WORK/runtime-stubs:$WORK/test-out:$WORK/out:$LIBS:$REFLECT_JAR" \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.usecase.VpnTunWriterWiringTest
```

编译/运行参数与 `app/build.gradle.kts` 对齐: `-no-stdlib -no-reflect`, `-jvm-target 17`, `-opt-in=kotlin.RequiresOptIn`;
`-Xfriend-paths` 等价于 Gradle 同模块测试对 `internal` 声明的可见性 (`markRunningForTest`、`tunWriter`、
`bytesDownCounter`、`offerDnsResponseForTest`、`VpnControllerFixture` 等都是 `internal`)。
与 [流 L30](../2026-12-23-pure-suite-verification-58.md) 不同, 本次**不需要** `-opt-in=kotlinx.coroutines.InternalCoroutinesApi`:
当前工作树的 `SshIoDispatcher.kt` 已不再调用 `handleCoroutineException`。

**stub 清单** (均为"生成代码/Android 框架"的替身, 不替代任何被测生产逻辑):

- 编译期 `cn.srv0.sshinjector.R` (只声明被编译源码实际引用的 `R.string.*`) + `BuildConfig` (`DEBUG=false` / `APPLICATION_ID`) —— AGP 资源/常量类的产物, 无 Gradle 时不存在。与流 L30 使用同一份 (同一主源闭包), 本次编译 0 error 即证明其对当前快照仍然充分。
- 运行期 `android.util.Log` 替身 (classpath 最前, `runtime-stubs/`): `android.jar` 里的方法全是 `throw new RuntimeException("Stub!")`, 替身把 `v/d/i/w/e/wtf/isLoggable/getStackTraceString/println` 实现为静默返回。`VpnController` 顶层 `IS_DEBUG = Log.isLoggable(...)` 在类加载时就会调用它, 没有替身会直接 `ExceptionInInitializerError`。本套件不断言日志内容。
- 其它 Android/Hilt 类**没有**再做运行期替身: `Context`、协作者都是 Mockito mock (android.jar 只提供类型), 运行中没有触碰未替身的 Android API。

## Suite

| 测试类 (快照 SHA-256 前 8 位) | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.usecase.VpnTunWriterWiringTest` (`52248f46`, 6 用例) | 6 | `domain/usecase/VpnTunIo.kt` (TUN 写出口/`writePacketToTun`/`dnsResponseDeliveryLoop`/`closeTunWriter`)、`domain/vpn/TunWriter.kt`、`domain/usecase/VpnController.kt`、`domain/vpn/{DnsInterceptor,PacketProcessor,StageCounters,ResourceLimits}.kt` | `testing/VpnControllerFixture` (真实 `VpnController` + mock 协作者)、`testing/Wait.kt`、`testing/FakeTunSink.kt`; Mockito + mockito-kotlin、kotlinx-coroutines(-test)、JUnit |

6 个用例 (快照内逐一清点, 无 `@Ignore`/`Assume.`):

1. `writePacketToTun counts a packet only after the writer thread wrote it` (① 只有真写出才计数)
2. `a failed stream counts a TUN failure and no downstream bytes` (② 写失败只计失败)
3. `a control packet dropped on a full queue is dropped counted, not a TUN failure` (② 控制包丢弃 ≠ TUN 写失败)
4. `closeTunWriter drains queued packets, detaches the sink and rejects further writes` (④ close 排空 + 摘出口)
5. `closeTunWriter releases a data write blocked behind a stuck writer` (④ close 释放被卡住的数据写入)
6. `the DNS delivery loop counts exactly one delivery per successfully written response` (③ DNS 投递恰好一次)

装置: `VpnControllerFixture.newController(...)` 构造真实 16 参 `VpnController` (其余边界为 mock), 真 `TunWriter`
挂在临时文件 `FileOutputStream` 上; 需要"卡住写线程"的用例用覆写 `write(ByteArray)` 的 `FileOutputStream`
子类做闸门。所有等待都是有界闩锁或 `runTest` 虚拟时间, 源码内无 `Thread.sleep`。

## Results

| 阶段 | 结果 |
|---|---|
| 生产源编译 (201 个真实 `.kt` + 2 个 stub = 203 个文件) | **OK** — 978 个 class, 0 error, 2 warning (均为 `PacketProcessor.kt:157/183` 的 `Java type mismatch: ParsedPacket? vs ParsedPacket` 可空性提示) |
| 测试源编译 (4 个文件: 测试类 + 三个 `testing/` 辅助) | **OK** — 15 个 class, 0 error, 0 warning |
| `VpnTunWriterWiringTest` 运行 | **PASS** — `OK (6 tests)`, 6.524s; 复跑 4 次 7.026s / 6.567s / 6.402s / 6.269s, 均 `OK (6 tests)` |

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `VpnTunWriterWiringTest` | OK | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)` ×5 轮 |

用例数按源码 `@Test` 注解清点 (6) 与 JUnit 实际执行数 (`OK (6 tests)`) 一致; 没有跳过。
套件含跨线程用例 (真实写线程 + 闩锁 + `runTest`), 所以连跑 5 轮: 5 次结果一致, 未观察到抖动。

## Failures

无。5 轮运行均 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

过程中的工具链层面障碍只有一个, 且不是断言失败: 首次编译时 stub 源文件实际落在 `stubs/R.kt` /
`stubs/BuildConfig.kt`, 而源文件清单写的是 `stubs/cn/srv0/sshinjector/...` → 编译器报
`source file or directory not found` 并连带 `unresolved reference 'R'`。把 stub 挪到与包名一致的目录后,
**未改任何代码**即 0 error 编译通过。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub; 运行期只有 `android.util.Log` 被替身, 若被测代码在运行期触碰未替身的 Android 类, 会以 `Stub!` 异常暴露 (本次没有)。
- **不是全量主源编译**: UI 层 (85 个文件) 与 5 个依赖 UI 的装配文件 (`SshInjectorApplication.kt`, `vpn/SshVpnService.kt`, `vpn/VpnNotificationController.kt`, `vpn/VpnObservers.kt`, `vpn/BootReceiver.kt`) 未编译 (不在本套件的闭包里); 没有 Hilt/KSP/Room 代码生成, 注解只对着 `hilt-core`/`hilt-android`/`room-common-jvm` 等 jar 编译。
- **没有走 Gradle/AGP/Hilt/KSP 的真实构建管线**: 编译参数与 `jvmTarget` 已对齐, `internal` 可见性由 `-Xfriend-paths` 近似; `R`/`BuildConfig` 是手写 stub。若 CI 的编译 classpath 与这里不同, 只可能影响"能否编译", 不影响已通过用例的语义。
- **`kotlin-reflect` 版本是近似**: 缓存里只有 2.3.20, 而 stdlib 是 2.4.20; 本次运行没有出现不兼容。
- **时序敏感**: 用例用真实线程、闩锁与 `runTest`, 结果依赖桌面 JVM 的调度时序; 等待都是有界的 (最坏情况是失败而不是挂死), 5 轮全绿只是采样, 不构成"绝无 flake"的证明。
- 只有 JUnit 控制台汇总: 无 XML 报告、无覆盖率 (JaCoCo)、无变异测试, 也不覆盖 ktlint/detekt/lint 门禁或全仓其余用例。
- 验证期间仓库被其它流并发修改; 本报告只对 16:34 的快照负责 (关键文件哈希见开头, 落笔时复核未变)。

## 结论

- `VpnTunWriterWiringTest`: **PASS** (6/6, 连跑 5 轮全绿)。
- **未发现真实 bug**: 套件对当前真实生产源全绿, 无断言失败、无异常、无跳过。它锁定的接线不变量 (只有真写进流才计下行字节/成功、写失败只计失败、控制包丢弃不算 TUN 失败、`close` 排空并释放被卡住的写入者、DNS 投递恰好一次) 在本次验证中全部成立。
