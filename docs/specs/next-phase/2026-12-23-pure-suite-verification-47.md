# 纯 JVM 套件验证 · 流 51 (`WhitelistViewModelTest`)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-51`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 (生产 + 测试) | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` | 5.12.0 / 5.4.0 |
| Mock 运行期 | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| ViewModel | `androidx.lifecycle:lifecycle-viewmodel-android` (AAR → classes.jar) | 2.9.4 |
| Hilt 注解 | `com.google.dagger:hilt-android` (AAR → classes.jar) + `hilt-core` + `dagger` | 2.60.1 |
| 注解散件 | `javax.inject:javax.inject` / `androidx.annotation:annotation-jvm` | 1 / 1.9.1 |
| Android API | `android-37.0/android.jar` (`/opt/homebrew/share/android-commandlinetools/platforms/`) | compileSdk 37 |
| 生成的 `R` | `app/build/intermediates/compile_and_runtime_r_class_jar/debug/processDebugResources/R.jar` (当前源码树已生成的产物) | — |

编译器**自身**运行所需的附加 jar: `kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`,
`org.jetbrains.intellij.deps:trove4j 1.0.20200330`, `org.jetbrains:annotations 23.0.0`,
`kotlinx-coroutines-core-jvm 1.10.1`, `kotlin-stdlib 2.4.20`。

**运行期缺 `kotlin-reflect`**: 缓存里没有 2.4.20 的 `kotlin-reflect` (只有 1.6.10/1.8.21/1.9.20/2.0.10/2.2.10/2.3.20),
用最接近的 **2.3.20**。它是 `mockito-kotlin` 的 `wheneverBlocking` 在挂起点判定 `KClass.isValue` 时需要的,
不属于被测代码的依赖面。

## 编译与运行方式

两趟编译 (均 `K2JVMCompiler` 直接调用, 非 Gradle 增量编译), 每趟**退出码 0, 无任何编译警告**:

1. **主趟** = 10 个真实主源码文件 + 2 个 stub (见下表), 编译到 `main-out`:

   | 类别 | 文件 |
   |---|---|
   | 被测 | `ui/screen/whitelist/WhitelistViewModel.kt` |
   | 真实依赖 | `ui/screen/whitelist/InstalledApp.kt`, `ui/screen/whitelist/InstalledAppsSource.kt`, `domain/repository/ServerStore.kt`, `domain/usecase/ServerRepository.kt` (typealias), `domain/model/DomainModels.kt`, `domain/obs/{AppLogHub,AppMetrics,LogLevel,LogLine}.kt` |
   | stub | `domain/usecase/VpnController.kt`, `data/local/preferences/SettingsDataStore.kt` |

2. **测试趟** = `WhitelistViewModelTest.kt` + `testing/MainDispatcherRule.kt` (真实测试基座), classpath 最前是 `main-out`,
   并带 `-Xfriend-paths=<main-out>` (镜像 Gradle 的 main/test friend 关系, 否则测试里的 `internal AppLogHub.resetForTest()` 不可见)。

**stub 说明** (都在仓库外的临时目录, 未改动任何真实文件, 不替代被测逻辑):

- `cn.srv0.sshinjector.domain.usecase.VpnController` — 真实类是 Android/Hilt 编排层, JVM 上无法编译。`WhitelistViewModel`
  只用 companion 的日志出口, stub 只保留 `appLog` / `appLogThrottled` 两个签名并**转发到真实的 `AppLogHub`**
  (节流窗口与审计环仍是生产代码)。其余成员不在本验证范围。
- `cn.srv0.sshinjector.data.local.preferences.SettingsDataStore` — 真实类是 506 行的 Android/DataStore/Hilt 类 (构造依赖
  `@ApplicationContext Context`, `dnsMode` 的默认值来自 `domain/vpn/DnsTransportPolicy.kt`, 而后者引用整个 `DnsInterceptor`)。
  被测代码只消费 `dnsMode`, 且测试用 Mockito mock 掉整个类, 所以 stub 只声明 `val dnsMode: Flow<Int>`。

运行:

```bash
java -javaagent:<tmp>/libs/byte-buddy-agent-1.14.15.jar \
  -cp <tmp>/test-out:<tmp>/main-out:kotlin-reflect-2.3.20.jar:<all libs> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.screen.whitelist.WhitelistViewModelTest
```

`-javaagent` 是为 Mockito 5 的 inline mock maker (mock final 类 `InstalledAppsSource` / `SettingsDataStore`) 提供 instrumentation;
`android.jar` 也在运行期 classpath 上作 canary —— 任何真实触碰 Android 框架方法的路径都会以 `Stub!` 异常暴露 (本次没有)。

## Suite

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.ui.screen.whitelist.WhitelistViewModelTest` | `WhitelistViewModel` 的写路径串行、批量增量、加载单飞、失败兜底、no-op 选择 | JUnit4, kotlinx-coroutines-test (`MainDispatcherRule`), mockito-kotlin, 真实 `AppLogHub`/`AppMetrics`/`ServerStore`/`DomainModels`; `InstalledAppsSource` 与 `SettingsDataStore` 被 mock |

6 个 `@Test` (与任务预期一致, 无 `@Ignore`、无 `Assume.`):

1. 重叠的 enable/disable 写串行, 最后一次请求胜出 (`writeMutex` + 锁内读最新集合);
2. 批量启用只写差异且一次事务 (去重、不逐条写、UI 状态只更新一次);
3. 批量取消只写被移除的条目;
4. 加载单飞: 在途期间重复 `loadApps`/`refreshApps` 被忽略, 完成后 `refreshApps` 强制刷新;
5. 加载失败: 进应用内日志 (WARNING)、不卡加载旗标、保留旧缓存、可重试;
6. 空选/已是目标状态不写库。

## Results

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `WhitelistViewModelTest` | OK (两趟均 exit 0, 无警告) | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)`, 连跑 3 次均通过 (每次约 1.1~1.3s) |

用例数按 `@Test` 注解清点 = **6**, 与任务说明的预期和 JUnit 实际执行数一致。

## Failures

**最终无失败**。过程中有过一次环境性失败, 如实记录:

- 首跑 (`kotlin-reflect` 不在 classpath): `Tests run: 6, Failures: 2`。首个失败是用例 4
  `loadApps is single flight while in flight and reads again after completion`:

  ```
  kotlin.jvm.KotlinReflectionNotSupportedError: Kotlin reflection implementation is not found at runtime. Make sure you have kotlin-reflect.jar in the classpath
      at kotlin.jvm.internal.ClassReference.error(ClassReference.kt:89)
      at kotlin.jvm.internal.ClassReference.isValue(ClassReference.kt:87)
      at ...WhitelistViewModelTest$loadApps is single flight...$1$1.invokeSuspend(WhitelistViewModelTest.kt:383)
      at org.mockito.kotlin.OngoingStubbingKt$wheneverBlocking$1.invokeSuspend(OngoingStubbing.kt:54)
      at ...WhitelistViewModelTest$loadApps is single flight...$1.invokeSuspend(WhitelistViewModelTest.kt:186)
  ```

  第二个失败是用例 5 (同错误, 调用点 `WhitelistViewModelTest.kt:227`)。成因是 `mockito-kotlin` 的 `wheneverBlocking`
  在内联展开处需要 `kotlin-reflect` 判定挂起函数的 `KClass.isValue`; 补上缓存里的 `kotlin-reflect-2.3.20.jar` 后
  6/6 全过。**这不是被测代码的缺陷**, 栈里的 383 行也是内联函数映射出的行号 (源文件共 381 行), 真实调用点是 186/227。

## Limitations

- **只验证这一个套件**: 不代表全仓其余用例; 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态,
  没有覆盖率、变异测试, 也不覆盖 ktlint/detekt/lint 门禁。
- **`SettingsDataStore` 是 stub**: 只声明 `dnsMode`; 真实 506 行实现 (DataStore/Hilt/Android) 未编译。测试 mock 掉整个类,
  所以它任何成员的真实行为都不在本轮结论内。
- **`VpnController` 是 stub**: 只保留日志出口两个签名 (转发真实 `AppLogHub`); 真实编排层的连接/断开/统计逻辑不在本验证范围。
- **`kotlin-reflect` 版本替换**: 用 2.3.20 代替 2.4.20 (缓存里没有后者); 它只服务 mockito-kotlin 的运行期反射。
- **只证明 JVM 行为**: 在 macOS JDK 17.0.20.1 上运行, 不是 Android 运行时; `android.jar` 只是 API 37 的编译 stub,
  且本轮 `ViewModel`/`viewModelScope` 走的是 JVM 可用的实现 (`Dispatchers.Main` 由 `MainDispatcherRule` 换成测试调度器)。
- 编译器是 `K2JVMCompiler` 直接调用, 未启用项目里的全部编译参数。

## 结论

- `WhitelistViewModelTest`: **PASS (6/6)**, 连续 3 次运行均通过。
- 本轮**未发现真实 bug**: `WhitelistViewModel` 的写路径串行/批量差异/加载单飞/失败兜底/ no-op 行为与套件断言一致。
- 唯一的环境缺口是 `kotlin-reflect` (运行期, 已用缓存中的 2.3.20 补齐), 与源码无关。
