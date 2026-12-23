# 纯 JVM 套件验证 · 流 33 (WizardHostKeyStringsTest / ServerEditTrustStringsTest / AdBlockSettingsScreenSourceGuardTest)

> 2026-12-23 flow-logic 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-33`。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**运行所需的附加 jar (只进 `java -cp` 的编译器进程):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `org.jetbrains.intellij.deps:trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`, **以及 `kotlin-stdlib 2.4.20`**。

编译参数: `-no-stdlib -no-reflect -jvm-target 17 -classpath <stdlib:junit:hamcrest> -d <out>`。
三个测试源放在**同一次编译调用**里, 编译退出码 0, 无警告。
**本轮没有任何 stub** —— 三个套件只依赖 JDK (`java.io.File`, `javax.xml.parsers.DocumentBuilderFactory`, `org.w3c.dom.Element`)、
Kotlin 标准库与 JUnit, 不需要 Android 类, 也不需要被测生产代码参与编译 (它们通过读源码/XML 文本做断言)。

运行方式: `java -cp <classes:stdlib:junit:hamcrest> org.junit.runner.JUnitCore <测试类>`,
**cwd = `app/`** (三个测试都用 `File(relative)` / `File("app", relative)` 双候选定位源码与 `strings.xml`,
从 `app/` 起跑即命中第一种)。

## Suites

| 测试类 | 被测对象 | 依赖面 |
|---|---|---|
| `cn.srv0.sshinjector.ui.screen.server.WizardHostKeyStringsTest` | `ui/screen/server/ServerWizardScreen.kt` + 四份 `strings.xml` (`wizard_host_key_unavailable`) | JDK DOM + kotlin-stdlib + JUnit |
| `cn.srv0.sshinjector.ui.screen.server.ServerEditTrustStringsTest` | `ui/screen/server/ServerEditSections.kt` + 四份 `strings.xml` (`server_host_key_db_label` / `_conflict` / `_db_only`) | JDK DOM + kotlin-stdlib + JUnit |
| `cn.srv0.sshinjector.ui.screen.settings.AdBlockSettingsScreenSourceGuardTest` | `ui/screen/settings/AdBlockSettingsScreen.kt` + `AdBlockSettingsViewModel.kt` + 四份 `strings.xml` (`adblock_save_failed`) | JDK + kotlin-stdlib + JUnit |

三个套件都是**结构守卫**: 直接读真实源码与 XML 文本, 断言 i18n key 在四份 locale 各声明一次且非空白/无格式符、
调用点带守卫分支 (hostKey 为 null 才渲染、CONFLICT/DB_ONLY 分支各自渲染)、错误提示不由屏幕自动清除、
`_saveFailed` 只在失败置位 / 成功清除且取消分支 rethrow。不启动 Android、不碰 Compose 运行时、无 sleep。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `WizardHostKeyStringsTest` | OK | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)`, 0.145s |
| `ServerEditTrustStringsTest` | OK | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)`, 0.22s |
| `AdBlockSettingsScreenSourceGuardTest` | OK | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 0.081s |
| 合计 | 3/3 OK | 20 | 0 | 0 | 0 | 全部 PASS |

用例数按 `@Test` 注解清点 (7 / 8 / 5) 与 JUnit 实际执行数逐一相符; 三个文件都没有 `@Ignore`、没有 `Assume.`、没有 `runCatching` 静默吞异常。

## Failures

无。三个套件 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: 在 JDK 17.0.20.1 上运行, 不是 Android 运行时。三个套件本身只做文本/DOM 解析,
  平台差异面很小 (`DocumentBuilderFactory` 的默认行为在 Android 与桌面 JVM 上可能有细节差别, 但解析的都是
  项目自带的合法 XML)。
- **只验证测试本身, 不验证被测 UI**: 断言的是源码文本结构, 不是 Compose 渲染结果; 屏幕真正显示什么仍需
  真机/截图验收清单 (AGENTS.md 指向的 device-verification-checklist)。
- **依赖工作目录**: 从 `app/` 起跑; 若从其它目录运行且找不到文件, 测试会显式失败并打印尝试过的绝对路径
  (不会静默跳过), 但本轮只验证了 `app/` 这一种 cwd。
- 未运行 Gradle `testDebugUnitTest`, 没有 JUnit XML/`testLogging` 输出形态, 没有覆盖率、变异测试,
  也不覆盖 ktlint/detekt/lint 门禁; 不代表全仓其余 900+ 用例。

## 结论

- `WizardHostKeyStringsTest`: **PASS** (7/7)。
- `ServerEditTrustStringsTest`: **PASS** (8/8)。
- `AdBlockSettingsScreenSourceGuardTest`: **PASS** (5/5)。
- 本轮**未发现真实 bug**: 三个套件对当前源码与四份 `strings.xml` 全绿, 无断言失败、无异常。
