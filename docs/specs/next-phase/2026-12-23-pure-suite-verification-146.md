# 纯 JVM 套件验证 · 流 L153 (`ServerEditViewModelTest` · `ServerListViewModelTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l153-verify`。
> 验证时工作树 = HEAD `391efd8` + **412 个未提交改动条目** (仓库被其它流并发修改), 本报告只对下表哈希负责。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`) 与本机 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Compose 编译器插件 (仅主源编译) | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` (`-Xplugin`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` (打包 classpath 里另有 `kotlinx-coroutines-android`) | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` (inline mock maker) + `org.mockito.kotlin:mockito-kotlin`, Byte Buddy (+agent), Objenesis | 5.12.0 / 5.4.0 / 1.14.15 / 3.3 |
| 反射 (仅运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存里没有 2.4.20) |
| Lifecycle | `androidx.lifecycle:lifecycle-viewmodel(-ktx)` (`ViewModel`/`viewModelScope`/`AndroidViewModel`) | 编译图 2.9.1 / 运行图 2.9.4 |
| Hilt 注解 | `com.google.dagger:hilt-android` (`@HiltViewModel`), `javax.inject:javax.inject` | 2.60.1 / 1 |
| Android 平台 jar (编译) | `platforms/android-37.0/android.jar` (SDK) | API 37 |
| Android 平台 jar (运行) | AGP 9.3.1 的可 mock `android.jar` (transforms 缓存), 等价 `testOptions.unitTests.isReturnDefaultValues = true` (项目确实设置了它) | AGP 9.3.1 产物 |

依赖 classpath 由上一次真实构建留下的 debug 单元测试 lint model
(`app/build/intermediates/unit_test_lint_model/debug/generateDebugUnitTestLintModel/debug-artifact-{libraries,dependencies}.xml`)
重建: **97 条编译 jar / 123 条打包 jar**, 逐条确认存在于缓存, 无任何下载。编译器**自身**进程的 classpath 另含
`kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`。

**手写 stub (只两个, 都是 AGP 生成物, 无任何 Android/Hilt 类替身)**:

| Stub | 为什么需要 | 保真度 |
|---|---|---|
| `cn.srv0.sshinjector.R` | AGP 生成的资源类 | 缓存里上次 debug 构建的 `R.txt` (706 个符号) ∪ 当前 main+test 源码引用的全部 `R.<type>.<name>` = **707 个字段 / 6 个类型** (string 699, drawable 1, mipmap 2, xml 3, color 1, style 1), id 确定且互不相同; 资源内容本身不加载 |
| `cn.srv0.sshinjector.BuildConfig` | AGP 生成; 主源引用 `BuildConfig.DEBUG` | `DEBUG = true` + 占位版本字段 |

没有其它 stub: `android.app.Application`/`Intent`/`Log` 等来自可 mock 的 `android.jar`, `ViewModel`/`viewModelScope` 来自真实 lifecycle jar, Hilt 注解来自真实 `hilt-android`/`javax.inject` jar。

## Suites

| 测试类 | 用例数 (`@Test` 清点 = JUnit 执行数) | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.screen.server.ServerEditViewModelTest` | 21 | `ui/screen/server/ServerEditViewModel.kt` (真实类; save/load/delete 委托、known_hosts × DB 指纹矩阵 `trustRecordStatus`/`toUiState`、reset 语义) | JUnit4, coroutines-test (`runTest`/`StandardTestDispatcher`), Mockito + mockito-kotlin (mock `ServerRepository`/`ServerDeleter`/`KnownHostsManager`/`SshKeyManager`/`SettingsDataStore`), Hilt 注解, 可 mock `android.jar`, `testing/MainDispatcherRule.kt` |
| `cn.srv0.sshinjector.ui.screen.server.ServerListViewModelTest` | 7 | `ui/screen/server/ServerListViewModel.kt` (真实类; 「连接中」转圈的终态判定 + 30s 兜底 + 旧 watchdog 不误清新尝试 + 未知 id / 启动服务失败的消息路径) | JUnit4, coroutines-test, Mockito + mockito-kotlin (mock `Application`/`ServerRepository`/`ServerDeleter`/`VpnController`), `SshVpnService` 类型引用, Hilt 注解, 可 mock `android.jar`, `testing/MainDispatcherRule.kt` |

两个测试文件里**没有** `@Ignore` / `Assume.`, 不存在被静默跳过的用例。

编译与运行命令 (essence):

```bash
# 1) 生产源编译 → classes-main: 工作区全部 292 个 app/src/main/java/**/*.kt + R/BuildConfig stub
java -cp <compiler-embeddable:stdlib:script-runtime:daemon:trove4j:annotations-23:coroutines-core> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <android-37.0/android.jar:97 条编译 jar> -d classes-main \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect \
  -Xplugin=kotlin-compose-compiler-plugin-embeddable-2.4.20.jar \
  @main-sources.txt stubs-src/cn/srv0/sshinjector/R.kt stubs-src/cn/srv0/sshinjector/BuildConfig.kt
# 2) 测试源编译 → classes-test (MainDispatcherRule.kt + 两个套件)
java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath <编译 jar:android.jar:classes-main> -d classes-test \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect -Xfriend-paths=classes-main \
  app/src/test/java/cn/srv0/sshinjector/testing/MainDispatcherRule.kt \
  app/src/test/java/cn/srv0/sshinjector/ui/screen/server/ServerEditViewModelTest.kt \
  app/src/test/java/cn/srv0/sshinjector/ui/screen/server/ServerListViewModelTest.kt
# 3) 运行
java -cp <classes-test:classes-main:mockable android.jar:122 条打包 jar (去 kotlinx-coroutines-android):kotlin-reflect-2.3.20> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.screen.server.<Suite>
```

编译结果: 主源 **exit 0, 0 error, 2 warning** (均为 `PacketProcessor.kt:157/183` 的 `ParsedPacket?` 平台可空性提示), **1643 个 class**; 测试源 **exit 0, 0 error, 0 warning**, **38 个 class**。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ServerEditViewModelTest` | OK (同一份测试编译, 0 warning) | 21 | 0 | 0 | 0 | PASS — `OK (21 tests)` |
| `ServerListViewModelTest` | OK (同上) | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)` |
| **合并一次运行** (`JUnitCore` 同时装载两类) | OK | **28** | 0 | 0 | 0 | `OK (28 tests)`, exit 0 |

- 两个套件各单独运行 **3 次** (21/21、7/7), 合并运行 **3 次** (28/28): 共 9 次运行全部 `OK`、退出码全为 0, 无抖动。
- 额外做了一次对照: 运行 classpath **带上** `kotlinx-coroutines-android 1.10.1` (即与真实打包 classpath 一致) 时合并运行同样 `OK (28 tests)`。上表的 3 次复跑用的是不含它的 classpath (标准 JVM 单测语义, `Dispatchers.Main` = `MainDispatcherRule` 安装的测试调度器); 结论不依赖这个选择。
- 用例数按 `@Test` 注解清点 (21 + 7 = 28) 与 JUnit 实际执行数逐一相符。

**源码快照 (SHA-256, 所有文件 mtime 均早于本次编译, 即哈希描述的就是被编译的字节)**:

| 文件 | SHA-256 |
|---|---|
| `ui/screen/server/ServerEditViewModelTest.kt` (测试) | `13020b1d8ffbdf322919a45abfcbef70b2f3cb9edd31e6dda14fe0964a24cc14` |
| `ui/screen/server/ServerListViewModelTest.kt` (测试) | `0474edb236110df5f649eb3e604b581c2d2cff00f1b6b350dab72b86db6161e4` |
| `ui/screen/server/ServerEditViewModel.kt` | `d86400fd7b2d48cb8d7cab23dace4b1f7607c3229a3ebac5c20f3f2c404bf776` |
| `ui/screen/server/ServerListViewModel.kt` | `4d5f2860ccbc54e90b4c4e4b10de0f26ec7b1a9d4ba9aa49c242f451294db9cf` |
| `testing/MainDispatcherRule.kt` | `6b7e185b8b9c334eee2fb0482fddd013139dd742ecc8387010cca0034bec163c` |

## Failures

无。28 个用例 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

装配期没有出现失败: 依赖 classpath 逐条命中缓存, 唯一需要修正的是我自己脚本里 BSD `paste -s` 读 stdin 的用法 (与套件无关, 不涉任何源码改动)。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。运行用的 `android.jar` 是 AGP 的可 mock 版本, 框架方法返回默认值 (`Log.e` 等无实际操作); 没有 Robolectric、没有 instrumentation、没有真机。
- **没有 Gradle**: 依赖 classpath 是上一次构建的 lint model 快照, 不是现场解析; 该快照自身也不完全一致 (lifecycle 编译图 2.9.1 vs 打包图 2.9.4), 而且 `app/build.gradle.kts` 正被其它流并发修改, 快照未必匹配当前依赖声明。没有 KSP/Hilt/Room 代码生成 (`R`/`BuildConfig` 是仅有的两个生成物 stub); 没有 JUnit XML、没有 ktlint/detekt/lint/覆盖率/变异门禁。
- **不是全量验证**: 主源是全量编译 (292 个文件), 但只运行了这 2 条套件, 不代表全仓其余用例。
- **Mockito 是 inline mock maker**: `Application`/`VpnController` 等 Android/大依赖类型是 mock, 只能证明被测 ViewModel 与它们的交互契约, 不代表真实框架/服务行为。
- **墙钟依赖**: `ServerEditViewModelTest` 里两条用例按设计等待真实 `Dispatchers.IO` (`join()` 与 Mockito `timeout(2_000)`), 对机器速度敏感; 9 次运行全部通过, 但不是长时间压测。
- **`kotlin-reflect` 是 2.3.20 而不是 2.4.20**: 缓存里没有 2.4.20 的 reflect; 它只在运行期被 mockito-kotlin 的 `KClass.isValue` 用到, 产品代码不依赖反射。
- **`-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似**, 只影响可见性检查, 不影响生成代码。
- **工作树是并发修改中的状态**: 验证期间有 412 个未提交改动条目; 本报告只对上面五个哈希负责, 之后的改动可能改变结论。

## 结论

- `ServerEditViewModelTest`: **PASS** (21/21, 三次)。
- `ServerListViewModelTest`: **PASS** (7/7, 三次)。
- 合并运行: **PASS** (28/28, 三次; 带 `kotlinx-coroutines-android` 的对照组合同样通过)。
- 本轮**未发现真实 bug**: 无断言失败、无异常、无跳过。
