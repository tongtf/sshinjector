# 纯 JVM 套件验证 · 流 S29 (`ServerEditViewModelTest`)

> 2026-12-23 OCR-review fix wave, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/AGENTS.md/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-s29-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本: HEAD `24d0287`, 验证时工作树有 **61 个未提交改动条目** (其它流并发修改)。本报告只对下表哈希负责。

被测文件 (SHA-256, 编译前后各算一次, 完全一致):

| 文件 | SHA-256 | git 状态 |
|---|---|---|
| `app/src/test/java/cn/srv0/sshinjector/ui/screen/server/ServerEditViewModelTest.kt` | `8a2da4c67027841a1cedff1f65062ca66915a40205809e44d4a1f641cbe18fea` | 已修改 (+90/−2) |
| `app/src/main/java/cn/srv0/sshinjector/ui/screen/server/ServerEditViewModel.kt` | `d0a9584eee4f84d014b1015bf02b32b0d58d8808f2a22085818d440d0fa85d43` | 已修改 |
| `app/src/main/java/cn/srv0/sshinjector/ui/screen/server/ServerEditSections.kt` | `8098bf509e37b17d536a023a3593abb96cc15823d37cfbc82ed0d071d7a99d5f` | 已修改 |
| `app/src/test/java/cn/srv0/sshinjector/testing/MainDispatcherRule.kt` | `6b7e185b8b9c334eee2fb0482fddd013139dd742ecc8387010cca0034bec163c` | 未修改 |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/` 与 `~/.gradle/caches/9.5.0/transforms/`) 与本机 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Compose 编译器插件 (仅主源编译) | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` (`-Xplugin`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 协程 | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito:mockito-core` (inline mock maker) + `org.mockito.kotlin:mockito-kotlin`, Byte Buddy (+agent), Objenesis | 5.12.0 / 5.4.0 / 1.14.15 / 3.3 |
| 反射 (仅运行期, mockito-kotlin 需要) | `org.jetbrains.kotlin:kotlin-reflect` | 2.3.20 (缓存里没有 2.4.20) |
| Lifecycle | `androidx.lifecycle:lifecycle-viewmodel(-ktx)` (`ViewModel`/`viewModelScope`) | 来自 lint model 快照 |
| Hilt 注解 | `com.google.dagger:hilt-android` (`@HiltViewModel`), `javax.inject:javax.inject` | 2.60.1 / 1 |
| Android 平台 jar (编译) | `platforms/android-37.0/android.jar` (SDK) | API 37 |
| Android 平台 jar (运行) | AGP 9.3.1 的可 mock `android.jar` (transforms 缓存), 等价 `testOptions.unitTests.isReturnDefaultValues = true` (`app/build.gradle.kts:51`) | AGP 9.3.1 产物 |

依赖 classpath 由上一次真实构建留下的 debug 单元测试 lint model
(`app/build/intermediates/unit_test_lint_model/debug/generateDebugUnitTestLintModel/debug-artifact-{libraries,dependencies}.xml`)
重建: **97 条编译 jar / 123 条打包 jar**, 逐条确认存在于缓存, 无任何下载。编译器**自身**进程的 classpath 另含
`kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0` 与 `kotlinx-coroutines-core-jvm 1.10.1`。

**手写 stub (只两个, 都是 AGP 生成物, 无任何 Android/Hilt 类替身)**:

| Stub | 为什么需要 | 保真度 |
|---|---|---|
| `cn.srv0.sshinjector.R` | AGP 生成的资源类 | 从上次 debug 构建的**合并后** `runtime_symbol_list/debug/processDebugResources/R.txt` 生成全部 2693 个标量字段 (17 个类型, 真实资源 id); `int[] styleable` 数组未生成 (无源码引用) |
| `cn.srv0.sshinjector.BuildConfig` | AGP 生成 | 直接用 AGP 上次生成的 `app/build/generated/source/buildConfig/debug/.../BuildConfig.java` 原文件, 由 `javac` 编译 (`DEBUG = true`) |

没有其它 stub: `android.*` 来自可 mock 的 `android.jar`, `ViewModel`/`viewModelScope` 来自真实 lifecycle jar, Hilt 注解来自真实 `hilt-android`/`javax.inject` jar。

命令 (essence):

```bash
# 1) 生产源编译 → classes-main: 工作区全部 292 个 app/src/main/java/**/*.kt + R stub
java -Xmx5g -cp <compiler-embeddable:stdlib:script-runtime:daemon:trove4j:annotations-23:coroutines-core> \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -Xplugin=<kotlin-compose-compiler-plugin-embeddable-2.4.20.jar> \
  -classpath <mockable android.jar:android-37.0/android.jar:97 条编译 jar:classes-main-buildconfig> \
  -d classes-main @main-sources.txt stubs-src/cn/srv0/sshinjector/R.kt
# 2) 测试源编译 → classes-test (MainDispatcherRule.kt + ServerEditViewModelTest.kt)
java -Xmx5g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=<abs>/classes-main \
  -classpath <mockable android.jar:android.jar:97 条编译 jar:classes-main:classes-main-buildconfig> \
  -d classes-test .../MainDispatcherRule.kt .../ServerEditViewModelTest.kt
# 3) 运行
java -ea -cp <classes-test:classes-main:classes-main-buildconfig:mockable android.jar:123 条打包 jar (去 kotlinx-coroutines-android):kotlin-reflect-2.3.20> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.screen.server.ServerEditViewModelTest
```

## Suite

| 测试类 | 用例数 (`@Test` 清点) | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.screen.server.ServerEditViewModelTest` | **24** (HEAD 版 21, S9 新增 3 例并改 1 例) | `ui/screen/server/ServerEditViewModel.kt` (save/load/delete 委托、known_hosts × DB 指纹矩阵 `trustRecordStatus`/`toUiState`、读失败 fail-closed 与 DB 钉保留、reset 与在途 load 的代际) + `ui/screen/server/ServerEditSections.kt` (`fingerprintLine`/`FingerprintLine`) | JUnit4, coroutines-test, Mockito + mockito-kotlin (mock `ServerRepository`/`ServerDeleter`/`KnownHostsManager`/`SshKeyManager`/`SettingsDataStore`), Hilt 注解, 可 mock `android.jar`, `testing/MainDispatcherRule.kt` |

文件里没有 `@Ignore`、没有 `Assume.`, 不存在被静默跳过的用例。

## Results

| 阶段 | 结果 |
|---|---|
| 生产源编译 (292 文件) | **OK** (exit 0), 1660 个 class, **2 warning** (均为 `PacketProcessor.kt:157/183` 的 `ParsedPacket?` 平台可空性提示, 与 S29 无关) |
| 测试源编译 · **真实文件** | **FAIL** (exit 1), **1 error**: `ServerEditViewModelTest.kt:34:27: error: unresolved reference 'onBlocking'.` |
| 补充实验: 仅删掉第 34 行 import 的**临时副本** | OK (exit 0), 32 个 class, 0 warning |
| 补充实验运行 ×3 | **`OK (24 tests)`** 三次 (1.089s / 2.041s / 1.721s) |

补充实验的副本位于产物目录 (`supp/ServerEditViewModelTest.kt`), 与真实文件的差别**只有**删除
`import org.mockito.kotlin.onBlocking` 一行 (`diff` 输出 `34d33`); 仓库里的文件未被改动。
`@Test` 清点 = 24, 补充实验 JUnit 实际执行 = 24, 逐一相符。

## Failures

真实测试文件的**首个也是唯一**失败:

```
app/src/test/java/cn/srv0/sshinjector/ui/screen/server/ServerEditViewModelTest.kt:34:27: error: unresolved reference 'onBlocking'.
import org.mockito.kotlin.onBlocking
                          ^^^^^^^^^^
```

成因 (已用最小实验钉死, 与 harness 无关): `mockito-kotlin 5.4.0` (项目在 `app/build.gradle.kts:259` 显式声明, lint model 解析到的也是同一个 5.4.0 jar) 里 `onBlocking` 是 `KStubbing` 的**成员扩展函数**, 只能在 `stub { }` 的 receiver 内直接调用, 不存在 `org.mockito.kotlin.onBlocking` 这个顶层声明:

- 最小文件 `import org.mockito.kotlin.onBlocking` + 空函数 → 同一编译器同样报 `unresolved reference 'onBlocking'`;
- 去掉该 import 后, `x.stub { onBlocking { ... } doSuspendableAnswer { ... } }` 正常编译 (exit 0)。

也就是说这行 import 是多余的且非法, 它单独让整个测试类无法编译; 删掉它之后套件 24/24 全绿。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。运行用的 `android.jar` 是 AGP 的可 mock 版本, 框架方法返回默认值; 无 Robolectric、无 instrumentation、无真机。
- **没有 Gradle**: 依赖 classpath 是上一次构建的 lint model 快照, 不是现场解析; 没有 KSP/Hilt/Room 代码生成 (`R`/`BuildConfig` 是仅有的两个生成物 stub); 没有 JUnit XML、没有 ktlint/detekt/lint/覆盖率/变异门禁。
- **不是全量验证**: 主源是全量编译 (292 个文件), 但只验证了这 1 条套件。
- **Mockito 是 inline mock maker**: `ServerRepository`/`KnownHostsManager` 等是 mock, 只证明 ViewModel 与它们的交互契约, 不代表真实数据层行为。
- **墙钟依赖**: 三条用例按设计等待真实 `Dispatchers.IO` (`join()`、`runCurrent`、Mockito `timeout(2_000)`), 3 次全绿是证据不是长时间压测。
- **`kotlin-reflect` 是 2.3.20 而不是 2.4.20**: 缓存里没有 2.4.20; 只在运行期被 mockito-kotlin 用到。
- **`-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似**; 本次用绝对路径 (相对路径的一次尝试出现假 unresolved, 纯 harness 细节)。
- **工作树是并发修改中的状态**: 61 个未提交改动条目; 本报告只对上面四个哈希负责, 之后的改动可能改变结论 (尤其第 34 行 import 若被其它流修掉)。

## 结论

- `ServerEditViewModelTest` (真实文件): **FAIL** — 测试源编译失败, 0 个用例执行, 首个 (唯一) 失败 = `ServerEditViewModelTest.kt:34:27 unresolved reference 'onBlocking'`。
- 同一文件仅删除那行 import 的临时副本: **PASS (24/24, 三次)**; 生产源 292 文件全量编译通过。
- **发现真实 bug: 是** (测试源, 非产品代码) — S9 在 `ServerEditViewModelTest.kt` 加了一个 `mockito-kotlin 5.4.0` 不存在的顶层 import; 生产代码 `ServerEditViewModel.kt`/`ServerEditSections.kt` 本身编译干净, 删掉该 import 后其 24 条断言全部通过。
