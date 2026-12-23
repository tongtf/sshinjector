# 纯 JVM 套件验证 · 流 L143 (`ServerProvisioningUtilsTest` / `SecurityTest` / `SetupScriptConsistencyTest`)

> 2026-12-23 resource-leak 波次, 只读验证流: 不调 Gradle, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l143-verify`。
> 被编译的是**工作区当前状态**的源码与测试文件: HEAD `391efd8`, 工作树里有其它并发流的未提交改动
> (其中 `HostKeyTrustDecision.kt` 是未跟踪的新文件, `ServerProvisioning.kt` 有未提交修改), 不是 `HEAD` 的副本, 也不是 `app/build` 里的旧产物。

被测文件与直接相关源码 (SHA-256, 前 16 位):

| 文件 | SHA-256 |
|---|---|
| `app/src/test/.../data/remote/config/ServerProvisioningUtilsTest.kt` | `1adcc4d82f0ce112` |
| `app/src/test/.../data/remote/config/SecurityTest.kt` | `cfb630284516dc82` |
| `app/src/test/.../data/remote/config/SetupScriptConsistencyTest.kt` | `119901280341d811` |
| `app/src/main/.../data/remote/config/ServerProvisioningUtils.kt` | `8ded4ea9bc38e24c` |
| `app/src/main/.../domain/model/ServerProvisioning.kt` | `74fc45dc26b6e757` |
| `app/src/main/.../domain/vpn/HostKeyTrustDecision.kt` (只为 `HostKeyPresentation` 类型) | `c1e1069e367eef7f` |
| `app/src/main/assets/ssh_setup_script.sh` (被两个套件读取的数据文件) | `970fa22c82197baf` |

三个测试文件与 `ServerProvisioningUtils.kt`、`ssh_setup_script.sh` 相对 HEAD 无改动; `ServerProvisioning.kt` 的未提交改动只是给 `Outcome` 的两个子类加了 `hostKey: HostKeyPresentation? = null` 字段。

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`), 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| 生产源所需协程类型 (`Flow`) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.2 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

编译器**自身**进程的 classpath (`java -cp`) 另含 `kotlin-script-runtime 2.4.20`、`kotlin-daemon-embeddable 2.4.20`、`org.jetbrains.intellij.deps:trove4j 1.0.20200330`、`org.jetbrains:annotations 23.0.0`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`。测试编译额外加 `-Xfriend-paths=<out>` (三个测试都直接调 `internal` 的 `isValidPublicKey`/`extractSha256`, 等价于 Gradle 同模块测试的可见性)。

**零 stub**: 本次不需要任何手写替身。三份生产源只用 JDK (`java.security.MessageDigest`) 与纯 Kotlin/协程类型 (`HostKeyPresentation`、`Flow`), 不引用 Android、Hilt、Room 或 `VpnController`, 所以连 `android.jar` 都没有放上 classpath。

步骤 (两段构建 + 多次运行):

1. **生产源编译** → `out/` (**22 个 class**, 退出码 0): `ServerProvisioningUtils.kt`、`ServerProvisioning.kt`、`HostKeyTrustDecision.kt`。
2. **测试源编译** → `test-out/` (**3 个 class**, 退出码 0): 三个测试类。
3. **运行**: `java -ea -cp <out:test-out:依赖> org.junit.runner.JUnitCore <测试类…>`。

命令 (essence; 完整脚本 `run.sh` 在产物目录):

```bash
java -Xmx2g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath <kotlin-stdlib:coroutines> -d out <3 production files>
java -Xmx2g -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xfriend-paths=out \
  -classpath <kotlin-stdlib:coroutines:out:junit:hamcrest> -d test-out <3 test files>
java -ea -cp <out:test-out:kotlin-stdlib:coroutines:junit:hamcrest> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.data.remote.config.ServerProvisioningUtilsTest \
  cn.srv0.sshinjector.data.remote.config.SecurityTest \
  cn.srv0.sshinjector.data.remote.config.SetupScriptConsistencyTest
```

**运行目录 (cwd)**: 运行必须在仓库根 `/Users/tongtengfei/workspace/sshinjector` (两个套件先找 `src/main/assets/ssh_setup_script.sh`, 再找 `app/src/main/assets/ssh_setup_script.sh`; 根目录命中第二个候选), 或在 `app/` 目录 (命中第一个候选)。两种 cwd 都实测通过; 在两者之外的目录 `SetupScriptConsistencyTest.readScript()` 会 `assertNotNull` 失败, `SecurityTest` 的脚本断言也会因空串失败。

## Suites

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.config.ServerProvisioningUtilsTest` | **5** | `ServerProvisioningUtils.kt`: `isValidPublicKey` (带空格的 comment 被接受 / 无 comment 被接受 / 换行注入拒绝 / `command="x"` 前缀被算法白名单拒绝 / comment 里的控制字符拒绝) | JUnit4 + Kotlin 标准库 |
| `cn.srv0.sshinjector.data.remote.config.SecurityTest` | **8** | `ServerProvisioningUtils.kt` (`isValidPublicKey`/`extractSha256`) + `assets/ssh_setup_script.sh` 的静态安全契约 (无 shell 拼接注入、哈希提取、幂等、sshd -t 门控回滚、chattr 锁、root 属主) | JUnit4 + `java.io.File` |
| `cn.srv0.sshinjector.data.remote.config.SetupScriptConsistencyTest` | **9** | `ServerProvisioning.SETUP_SCRIPT_SHA256` + `assets/ssh_setup_script.sh` (哈希一致、固定账号、加固项、POSIX `set -eu`、dropbear 分支、不碰 `/root/.ssh`) | JUnit4 + `java.io.File` + `java.security.MessageDigest` |

用例数按 `@Test` 注解清点 (5 + 8 + 9 = 22), 与 JUnit 实际执行数逐一相符; 三个文件都没有 `@Ignore`、没有 `Assume.`、没有动态过滤。

## Results table

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `ServerProvisioningUtilsTest` | OK (exit 0) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 0.017s |
| `SecurityTest` | OK (exit 0) | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)`, 0.030s |
| `SetupScriptConsistencyTest` | OK (exit 0) | 9 | 0 | 0 | 0 | PASS — `OK (9 tests)`, 0.046s |
| **合并一次运行** (`JUnitCore` 同时装载三类) | OK | **22** | 0 | 0 | 0 | `OK (22 tests)`, 0.042s |

- `SetupScriptConsistencyTest` 另在 cwd=`app/` 复跑一次, 同样 `OK (9 tests)` (0.066s) —— 两条候选路径都验证过。
- 核心数据: `ssh_setup_script.sh` 的实际 SHA-256 = `970fa22c82197baf17aed117578b5eda266de1a95e5cb0bd23281eb50ff84976`, 与 `ServerProvisioning.SETUP_SCRIPT_SHA256` 逐字符一致。

## Failures

**0 失败、0 错误、0 跳过**, 因此不存在"首个失败"。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS (arm64), 不是 Android 运行时; 但这三套被测逻辑本身就是纯 JVM (字符串/正则/MessageDigest/文本文件), 平台相关性低。
- **两个脚本套件读的是工作区里的资产文件, 不是打包后的 APK 资产**: 它们证明的是"当前磁盘上的 `app/src/main/assets/ssh_setup_script.sh` 与硬编码哈希/安全契约一致", 不证明 Gradle 打包流程会把同一份文件原样放进 APK (该链路由 `SetupScriptConsistencyTest` 的存在目的间接覆盖, 但没有在本轮被执行)。
- **不是全量模块编译**: 只编译了这三个套件的闭包 (3 个生产源 + 3 个测试类); `ServerProvisioner.kt`、真正的 `ServerProvisioning` 消费方、UI 与 Hilt 装配都未编译。`ServerProvisioning.kt` 引用的 `HostKeyPresentation` 来自未跟踪的 `HostKeyTrustDecision.kt` (纯粹为了类型解析), 其判定函数并未被本套件覆盖。
- **工作树是脏的**: HEAD `391efd8`; 结论只描述编译那一刻的树 (哈希见上), 源码再变必须重跑。
- `-Xfriend-paths` 是对 Gradle 同模块 `internal` 可见性的近似, 不是真实 Gradle 模块配置。
- 无覆盖率、无变异测试、无 ktlint/detekt/lint 门禁; 未运行 Gradle `testDebugUnitTest`, 因此没有 JUnit XML 报告, 只有 `JUnitCore` 控制台汇总; 也不代表全仓其余用例。

## 结论

- `ServerProvisioningUtilsTest`: **PASS (5/5)**。
- `SecurityTest`: **PASS (8/8)**。
- `SetupScriptConsistencyTest`: **PASS (9/9)** (仓库根与 `app/` 两种 cwd)。
- 合并运行: **PASS (22/22)**。
- 本轮**未发现真实 bug**: 公钥校验的"comment 可含空格、前两 token 严格"、SHA-256 提取、脚本哈希一致性 (`970fa22c…4976`) 与脚本安全契约全部符合断言, 无断言失败、无异常、无跳过。
