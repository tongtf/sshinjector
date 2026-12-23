# 纯 JVM 套件验证 · 流 L156 (`HostKeyTrustDialogStringsTest` / `HostKeyTrustWiringSourceGuardTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-156`。
> 源码快照: 验证时工作树 = HEAD `391efd8` + 其它流的未提交改动, 本报告只对下列哈希负责。

被测的测试文件, 生产源与真实输入 (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../ui/component/HostKeyTrustDialogStringsTest.kt` (202 行) | `71a3ae172b10725f` |
| `app/src/test/.../ui/HostKeyTrustWiringSourceGuardTest.kt` (318 行) | `e43be5c82fdf1462` |
| `app/src/main/.../ui/component/HostKeyTrustDialog.kt` | `eeb3053532c8f8f2` |
| `app/src/main/.../ui/viewmodel/MainViewModel.kt` | `9e59df6f16887c0d` |
| `app/src/main/.../ui/MainActivity.kt` | `b60d750f3d715cc7` |
| `app/src/main/.../vpn/VpnNotificationController.kt` | `d2d208d17b15886b` |
| `app/src/main/res/values/strings.xml` | `5c861301b2c82fa5` |
| `app/src/main/res/values-en/strings.xml` | `33ace20159db2916` |
| `app/src/main/res/values-ru/strings.xml` | `ee563a8358470b6a` |
| `app/src/main/res/values-zh-rCN/strings.xml` | `00c1b99a1aa5b751` |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`、`kotlinx-coroutines-core-jvm 1.10.1` (缺 coroutines 时编译器在初始化主类阶段就 `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`, 还没开始编译)。

**不需要任何 Android 替身**: 两个测试类只 import JDK (`java.io.File`、`javax.xml.parsers`、`org.w3c.dom`) 与 JUnit, 生产源是**运行期按文本读取**的, 不参与编译。因此没有 `android.jar`、没有 `Log`/`R`/`VpnController` 桩, 替身清单为空。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest> -d classes <两个测试源>`。

## Suite

| 测试类 | 用例数 | 覆盖的生产面 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.component.HostKeyTrustDialogStringsTest` | **8** | `HostKeyTrustDialog` 的 i18n 契约: 四份 locale 各声明 7 个 `host_key_trust_*` key 且恰好一次; 占位符集合与调用契约一致 (`host` = `%1$s`+`%2$d`, `key_type` = `%1$s`) 且跨语言相同; 无空白文案; 无多余/未转义 `%`; 标题/确认/取消两两不同; 对话框源码引用的 key 集合与锁定集合一致 | JUnit、JDK DOM 解析器, 真实 `src/main/res/values*/strings.xml` + `HostKeyTrustDialog.kt` |
| `cn.srv0.sshinjector.ui.HostKeyTrustWiringSourceGuardTest` | **9** | UI 接线结构守卫 (只读源码文本): `pendingHostKeyTrust` 是 getter 委托而非构造期快照; 批准/拒绝原样转发 `requestId` 且要求闸门 `== true`; `cancelHostKeyTrust` 调 `cancelAll`, 闸门访问点恰好 4 处且全部安全调用、无 `?: true` fail-open; `MainScreen` 根 `Box` 内由 `collectAsState` 驱动渲染对话框; `onDecision(true)` = 批准、`false`/`onDismiss` = 拒绝; 通知栏无第二条确认路径; 对话框只用既有 `host_key_trust_*` 资源且无硬编码文案; 确认/取消按钮分别交出 `true`/`false`; 缺源文件时带解析后的绝对路径失败 | JUnit, 真实 `MainViewModel.kt` / `MainActivity.kt` / `HostKeyTrustDialog.kt` / `VpnNotificationController.kt` |

用例数按 `@Test` 注解清点 = **8 + 9**, 与 JUnit 实际执行数一致; 两个文件里都没有 `@Ignore` / `Assume.`, 不存在被静默跳过的用例。

**运行目录**: `HostKeyTrustDialogStringsTest` 的 KDoc 明确要求 cwd = `app/` (相对路径 `src/main/res`、`src/main/java/...`), 只在 `app/` 下运行。`HostKeyTrustWiringSourceGuardTest.source()` 显式兼容 `app/` 与仓库根两种 cwd, 两种都跑了。

## Results

单次编译 (两个测试源): **退出码 0, 0 error, 0 warning** (`compile.log` 为空, 0 行)。

| 套件 | cwd | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|---|
| `HostKeyTrustDialogStringsTest` | `app/` | OK | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)`, 0.089s, 退出码 0 |
| `HostKeyTrustWiringSourceGuardTest` | `app/` | OK | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 0.035s, 退出码 0 |
| `HostKeyTrustWiringSourceGuardTest` | 仓库根 | OK | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 0.039s, 退出码 0 |
| **合计 (去重按用例)** | | OK | **17** | **0** | **0** | **0** | **PASS** |

**变异自检** (只在产物目录的副本上做, 不碰仓库):

| 变异 | 结果 |
|---|---|
| `values-ru/strings.xml`: `host_key_trust_host` 的 `%2$d` → `%2$s` | `Tests run: 8, Failures: 3` — 首个失败: `placeholders match the dialog contract in every locale`, `AssertionError: values-ru/host_key_trust_host: placeholder set drifted (host needs %1$s + %2$d, key_type %1$s) expected:<[%1$s, %2$d]> but was:<[%1$s, %2$s]>` |
| `MainViewModel.kt`: `pendingHostKeyTrust` 的 `get() = vpnController.pendingHostKeyTrust` 改成属性初始化器 | `Tests run: 9, Failures: 1` — 首个 (唯一) 失败: `pendingHostKeyTrust is a getter delegation not a constructor snapshot`, `AssertionError: 源码里缺少标记 'get() = vpnController.pendingHostKeyTrust' (from=17352)` |

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **没有生产 Kotlin 编译**: 两个套件都是"读源码文本 / 解析资源 XML"的纯 JVM 测试, 生产源不参与编译; 本验证证明的是测试对**当前工作树真实文件**的判定, 不是生产代码可编译。
- **不是 Gradle 测试**: 没有 `testDebugUnitTest`、没有 AGP/资源编译、没有 Hilt/KSP, 只有 `JUnitCore` 控制台汇总; 无覆盖率、无 ktlint/detekt/lint。
- **`HostKeyTrustDialogStringsTest` 只在 `app/` 下运行**: 它自身声明 cwd 必须是 `app/`; 在仓库根实测 `Tests run: 8, Failures: 7`, 首个失败 `AssertionError: src/main/res/values/strings.xml 不存在 (单测工作目录必须是 app/)` (不是代码 bug, 故未计入结果表)。
- **工作树是脏的**: HEAD `391efd8` + 其它流的未提交改动; 本报告只对开头列出的哈希负责, 源码再变化需要重跑。
- **变异自检只有两个点变异**, 是可靠性佐证而不是完整变异测试。

## 结论

- `HostKeyTrustDialogStringsTest`: **PASS** (8/8, 定点变异被 3 条用例捕获)。
- `HostKeyTrustWiringSourceGuardTest`: **PASS** (9/9, `app/` 与仓库根两种 cwd 均通过, 定点变异被对应用例捕获)。

**未发现真实 bug** (在上述 JVM 范围内)。
