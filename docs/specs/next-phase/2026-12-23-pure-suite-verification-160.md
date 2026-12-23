# 纯 JVM 套件验证 · 流 S31 (`DataPlaneSnapshotTest`)

> 2026-12-23 OCR-review 修复波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/AGENTS.md/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-s31-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件, 不是 `HEAD` 的副本: HEAD `24d0287`, 两个文件都是已修改 (`M`) 状态。

被测文件 (SHA-256):

| 文件 | SHA-256 | git 状态 |
|---|---|---|
| `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DataPlaneSnapshot.kt` | `0ae5944428268bb9e0f7b7204fe782e51cfcc98f2adf7593c7c33e215b87373c` | 已修改 |
| `app/src/test/java/cn/srv0/sshinjector/domain/vpn/DataPlaneSnapshotTest.kt` | `96b83c2a04f1c2e938fc0b8fb01e10fb26b4fe48008f36ff907687e0505b9fa3` | 已修改 |

本次验证对象包含刚移除的两个构造参数默认值 (`dnsTagRejected` / `reconcilerJobs` 不再带默认值, 采样点漏传由编译器拦截)。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0` 与 `kotlinx-coroutines-core-jvm 1.10.1` (缺 coroutines 时编译器起不来)。

**未使用任何 Android stub**: 被测生产源只 import Kotlin 内建与 `java.util.Locale` (KDoc 里提到的 `VpnController` 只是文档引用, 不参与编译), 测试只 import `org.junit`、`java.io.File`, 两者都不触碰 Android 框架类型, 所以不需要 `android.jar`、`mockable-android-*.jar`、`R.jar` 或 `BuildConfig`, 也不需要仓库里既有的 AGP 编译输出。

编译参数与 `app/build.gradle.kts` 对齐: `-no-stdlib -jvm-target 17 -opt-in=kotlin.RequiresOptIn` (不传 `-no-jdk`, 由 JDK 17 提供 `java.*` 类型)。测试编译额外加 `-Xfriend-paths=<prod-out>`, 等价于 Gradle 同模块测试对 `internal` 声明 (`DataPlaneSnapshot` 是 `internal`) 的可见性。

命令 (essence):

```bash
JAVA=/opt/homebrew/opt/openjdk@17/bin/java
# 1) 生产源 (1 file) → prod-out
"$JAVA" -Xmx5g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <stdlib> -d prod-out DataPlaneSnapshot.kt
# 2) 测试源 (1 file) → test-out
"$JAVA" -Xmx5g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=prod-out \
  -classpath <prod-out:stdlib:junit:hamcrest> -d test-out DataPlaneSnapshotTest.kt
# 3) 运行 (CWD = 仓库根), 3 次
"$JAVA" -ea -cp <test-out:prod-out:stdlib:junit:hamcrest> \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.DataPlaneSnapshotTest
```

## Suite

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.DataPlaneSnapshotTest` | **25** | `DataPlaneSnapshot.kt`: `render()` 的方向语义 (上行=读 TUN / 下行=写 TUN)、每个排障字段存活、空节整节省略、字段顺序、故障归因/出口诊断的固定位置、逐字 golden、`bytesText`/`rateText` 的算术与 `Locale.ROOT` 稳定性、以及"`dnsTagRejected`/`reconcilerJobs` 不得带构造默认值"(直接读源码断言) | JUnit4 (`org.junit.Assert`/`@Test`)、`java.io.File` (仅那条源码断言用例); 无协程、无 Android 类型 |

用例数按 `@Test` 注解清点 (`grep -c '@Test'` = 25), 与 JUnit 实际执行数一致; 文件没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

## Results

| 阶段 | 结果 |
|---|---|
| 生产源编译 | OK (exit 0, **0 warning**), 4 个 class |
| 测试源编译 | OK (exit 0, **0 warning**), 1 个 class |
| 运行 1 | **`OK (25 tests)`**, 0.038s |
| 运行 2 | **`OK (25 tests)`** |
| 运行 3 | **`OK (25 tests)`** |

用例数 25 / 失败 0 / 错误 0 / 跳过 0, 三次运行结果完全一致 (无抖动)。

**变异自检** (只在产物目录的副本上做, 不碰仓库): 给 `dnsTagRejected` 重新加回默认值 `= 0`, 单独编译后放在 classpath 最前、从含变异源码树的临时 CWD 运行:

| 变异 | 结果 |
|---|---|
| `val dnsTagRejected: Long,` → `val dnsTagRejected: Long = 0,` | `Tests run: 25, Failures: 1` — 恰好是 `dns tag rejected and reconciler jobs have no constructor defaults`, `AssertionError: 不得再有默认值 (采样点必须显式传入): val dnsTagRejected: Long = 0,` |

这说明"默认值已移除"这条不变量确实由套件守住, 不是恒绿。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时。本套件不触碰 Android 框架 (若被测代码触碰, 会以明显的 `NoClassDefFoundError` 暴露, 本次没有); 无 Robolectric、无 instrumentation、无 Hilt。
- **不是全量模块编译**: 只编译了 1 个生产文件与 1 个测试文件, 未用 `R.jar`/`BuildConfig`/AGP 既有输出; 其它应用代码是否可编译不在本流范围。
- **工作树是脏的**: HEAD `24d0287`; 两个文件都处于已修改状态, 其它并发流仍在改文件。结论只描述编译那一刻的树; 源码再变必须重跑。
- **CWD 敏感**: 那条读源码的用例按相对路径查找 `src/main/...` 或 `app/src/main/...`, Gradle 跑单测时 CWD 是模块目录 (`src/main/...` 命中), 本次从仓库根运行 (`app/src/main/...` 命中) —— 在别的目录运行会以 `AssertionError: 找不到 DataPlaneSnapshot.kt` 失败, 那是环境问题不是代码问题。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置。
- 无覆盖率、无完整变异测试、无 ktlint/detekt/lint 门禁; 变异自检只有上表 1 处, 是可靠性佐证而不是穷尽证明。未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总。

## 结论

- `DataPlaneSnapshotTest`: **PASS (25/25)**, 连续 3 次全绿; 生产源与测试源均编译通过且零 warning。
- 默认值移除的不变量被变异自检捕获, 套件有判定力。
- 本轮**未发现真实 bug**: 当前源码下, `DataPlaneSnapshot` 的渲染文案、节省略语义、方向语义与速率/字节算术全部符合套件断言, 无断言失败、无异常、无跳过。
