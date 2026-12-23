# 纯 JVM 套件验证 · 流 L98 (`EcdsaP384EncodingTest` / `SshKeyManagerAlgorithmTest` / `SshKeyManagerCommentTest`)

> 2026-12-23 资源泄漏波次, 只读验证流: 不调 Gradle/gradlew, 不改任何源码/测试/脚本/CI/其它文档 (本文件除外), 无 git 写操作。
> 产物目录在仓库外: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l98-verify`。
> 被编译的是**工作区当前状态** (HEAD `391efd8` + 并发流的未提交改动; 其中 `SshKeyManager.kt` 为 `M`), 不是某个 commit 的副本。
> 源码快照 SHA-256 前 12 位 (验证开始与落笔前两次一致):

| 文件 | SHA-256 前 12 位 |
|---|---|
| `test/.../ssh/EcdsaP384EncodingTest.kt` | `b171dcab6dc5` |
| `test/.../ssh/SshKeyManagerAlgorithmTest.kt` | `2c87981fb734` |
| `test/.../ssh/SshKeyManagerCommentTest.kt` | `155a74c862b4` |
| `main/.../ssh/SshKeyManager.kt` | `de2b4dad25a9` |
| `main/.../ssh/SshKeyValidation.kt` | `9fbc94110c80` |
| `main/.../ssh/SshKeyAuth.kt` | `74e0e9d6e68b` |
| `main/.../ssh/SshKeyEncoding.kt` | `e67810fee567` |
| `main/.../ssh/AndroidKeyStoreIdentity.kt` | `0b51936974cc` |
| `main/.../domain/obs/LogLevel.kt` | `ff86c1f65030` |

## Toolchain

全部构件取自本机 Gradle 缓存 (`~/.gradle/caches/modules-2/files-2.1/`) 与已安装的 Android SDK, 未联网、未启动 Gradle:

| 角色 | 构件 | 版本 |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin 编译器 | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (入口 `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| 被测代码标准库 | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| SSH 库 | `com.github.mwiede:jsch` | 2.28.7 |
| 测试框架 | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| DI 注解 | `javax.inject:javax.inject` / `com.google.dagger:hilt-android` (AAR 的 `classes.jar`, 只为 `@ApplicationContext`) | 1 / 2.60.1 |
| Android API stub | `platforms/android-37.0/android.jar` (本地 SDK) | API 37 |

编译器**自身**进程的 classpath 另含 `kotlin-script-runtime 2.4.20`、`kotlinx-coroutines-core-jvm 1.10.2`、`org.jetbrains:annotations 23.0.0`。

编译参数与 `app/build.gradle.kts` 对齐: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`;
测试编译额外加 `-Xfriend-paths=<classes-main>`, 同源等价于 Gradle 同模块测试对 `internal` 声明的可见性
(三个套件调用的 `describeKeystoreKeyAlgorithm` / `requireGeneratableKeyAlgorithm` / `generatedKeyComment` /
`newGeneratedKeyAlias` 以及 `AndroidKeyStoreIdentity.buildEcdsaPublicKeyBlob` 前的 `internal` 门槛都靠它)。

**Stub 清单** (全部在 `stubs-src/`, 都是"生成代码 / Android 框架 / 未被套件执行的传递依赖"的替身, 不替代任何被测生产逻辑):

- `cn.srv0.sshinjector.domain.usecase.VpnController` (Kotlin) — 只给日志汇 `appLogThrottled`, 参数名与真实
  companion 逐字一致 (`message` / `windowMs` / `level` / `throttleKey`; 调用点用了具名实参)。真实 `VpnController`
  是 Hilt 管理的 VPN 运行时门面, 与被测语义无关, 三个套件运行期都不触碰它。
- `cn.srv0.sshinjector.data.remote.ssh.atomicWriteText` / `atomicWriteBytes` (Kotlin, 与真实实现同签名) — 真实实现在
  `JschKnownHosts.kt`, 而该文件余下的 `KnownHostsManager`/迁移器/编解码器会拖进协程与更大的闭包。工作区快照里
  `SshKeyManager.kt` (并发流的未提交改动) 恰好改用这两个原子写函数, 所以编译闭包需要它们。替身只是普通文件写,
  **不是**生产的原子写语义; 三个套件运行期都不调用它们。

其它 Android/Hilt 类型**没有**再做运行期替身: `Context`、`KeyGenParameterSpec`、`KeyProperties`、`Base64`、
`Log`、`KeyInfo`、`KeyPermanentlyInvalidatedException` 等只作为类型/调用签名由 `android.jar` 提供,
三个套件运行期都不执行任何 Android API (实测无 `Stub!` 异常)。

命令 (逐字; `env.sh` 从缓存拼出全部 classpath; 在仓库根目录执行以让相对路径生效):

```bash
WORK=/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l98-verify
# 0) hilt-android AAR 的 classes.jar (只取 @ApplicationContext)
unzip -p <hilt-android-2.60.1.aar> classes.jar > "$WORK/hilt-android-classes.jar"
# 1) 生产源编译 → classes-main (6 个真实 .kt + 2 个 Kotlin stub)
java -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -classpath "$MAIN_CP" -d "$WORK/classes-main" @"$WORK/sources-main.txt"
# 2) 测试源编译 → classes-test (3 个文件)
java -cp "$COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn \
  -Xfriend-paths="$WORK/classes-main" -classpath "$WORK/classes-main:$TEST_CP" \
  -d "$WORK/classes-test" @"$WORK/test-sources.txt"
# 3) 运行 (-ea 对齐 Gradle Test 默认开断言)
java -ea -cp "$RUNTIME_CP" org.junit.runner.JUnitCore cn.srv0.sshinjector.data.remote.ssh.<Suite>
```

## Suites

生产闭包 = 6 个真实文件 (`SshKeyManager.kt`、`SshKeyValidation.kt`、`SshKeyAuth.kt`、`SshKeyEncoding.kt`、
`AndroidKeyStoreIdentity.kt`、`domain/obs/LogLevel.kt`) + 2 个 stub (`VpnController.kt`、`AtomicWriteStub.kt`)。
`SshKeyAuth.kt` / `SshKeyEncoding.kt` 是为了让 `SshKeyManager.kt` 的成员入口 (`deleteKeyImpl`/`getPublicKeyImpl`/
`createJSchIdentityImpl`/`encodePublicKeyToOpenSSH`) 保持真实实现而一并编译的, 不是套件直接被测对象。

| 测试类 | 用例数 | 被测生产源 | 依赖面 |
|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.EcdsaP384EncodingTest` | 4 | `SshKeyValidation.kt` 的 `describeKeystoreKeyAlgorithm` + `AndroidKeyStoreIdentity.kt` 的 `buildEcdsaPublicKeyBlob` (曲线判定 `ECDSA_P384_MIN_BITS`) | JDK (`KeyPairGenerator` EC / `ECPublicKey`) + jsch (类签名) + JUnit4 |
| `cn.srv0.sshinjector.data.remote.ssh.SshKeyManagerAlgorithmTest` | 4 | `SshKeyManager.kt` 的 `ALG_*` / `DEFAULT_ALGORITHM` + `SshKeyValidation.kt` 的 `requireGeneratableKeyAlgorithm` | 纯 Kotlin/JUnit4 (运行期不加载任何 Android 类) |
| `cn.srv0.sshinjector.data.remote.ssh.SshKeyManagerCommentTest` | 3 | `SshKeyValidation.kt` 的 `generatedKeyComment` / `newGeneratedKeyAlias` / `GENERATED_KEY_ALIAS_MAX_LENGTH` | JDK (`KeyPairGenerator` EC/RSA) + JUnit4 |

用例清单 (按源码 `@Test` 注解, 无 `@Ignore`/`Assume.`):

- `EcdsaP384EncodingTest` (4): `P-384 keypair is described as ECDSA P-384 not generic EC` · `P-256 keypair remains distinguishable from P-384` ·
  `P-384 public key blob declares ecdsa-sha2-nistp384` · `P-256 public key blob still declares ecdsa-sha2-nistp256`
- `SshKeyManagerAlgorithmTest` (4): `default generated key is ecdsa p384` · `P-256 generation is rejected instead of silently falling back to a weak curve` ·
  `every offered algorithm is accepted` · `unknown algorithm is rejected`
- `SshKeyManagerCommentTest` (3): `P-384 comment is short and self describing` · `P-256 and RSA comments are distinguishable` ·
  `generated key alias is bounded and unique`

## Results

| 阶段 | 结果 |
|---|---|
| 生产源编译 (6 个真实 `.kt` + 2 个 Kotlin stub = 8 个文件) | **OK** — 13 个 class, 退出码 0, 0 error, 0 warning (日志为空) |
| 测试源编译 (3 个文件) | **OK** — 3 个 class, 退出码 0, 0 error, 0 warning (日志为空) |

| 套件 | 编译 | 用例数 | 失败 | 错误 | 跳过 | 结果 |
|---|---|---|---|---|---|---|
| `EcdsaP384EncodingTest` | OK | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)`, 0.061s |
| `SshKeyManagerAlgorithmTest` | OK | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)`, 0.019s |
| `SshKeyManagerCommentTest` | OK | 3 | 0 | 0 | 0 | PASS — `OK (3 tests)`, 0.221s |

合计 **11 个用例, 11 通过**。每个套件的用例数按源码 `@Test` 注解清点与 JUnit 实际执行数一致; 没有跳过。
3 个套件各跑了 4 轮 (首轮 + 3 轮复跑), 每轮结果完全相同, 未观察到抖动。

**Harness 反向对照** (证明用例确实有判定力, 不是空跑): 在仓库外复制并定点改坏三处互不相同的生产逻辑,
重新编译同一批测试, 三个套件各自只在对应用例上失败、其余用例仍通过:

| 被改坏的副本 | 结果 |
|---|---|
| `SshKeyValidation.kt`: P-384 阈值 `> ECDSA_P384_MIN_BITS` → `> 9999` | `EcdsaP384EncodingTest` FAIL — `1) P-384 keypair is described as ECDSA P-384 not generic EC`, `Tests run: 4, Failures: 1` |
| `SshKeyManager.kt`: `DEFAULT_ALGORITHM = ALG_ECDSA_P384` → `ALG_ECDSA_P256` | `SshKeyManagerAlgorithmTest` FAIL — `1) default generated key is ecdsa p384`, `Tests run: 4, Failures: 1` |
| `SshKeyValidation.kt`: comment `"sshinjector-p384"` → `"sshinjector-p384-mutated"` | `SshKeyManagerCommentTest` FAIL — `1) P-384 comment is short and self describing`, `Tests run: 3, Failures: 1` |

## Failures

无。3 个套件 × 4 轮全部 0 失败、0 错误、0 跳过, 因此不存在"首个失败"。
运行期没有出现任何 `Stub!`、`NoClassDefFoundError` 或非断言输出 (JVM 只加载了被测 Kotlin 类、JDK 类与 jsch 接口)。

## Limitations

- **只证明 JVM 行为**: JDK 17.0.20.1 on macOS, 不是 Android 运行时。`android.jar` 只是 API 37 的编译 stub,
  运行期虽在 classpath 上, 但本次 3 个套件不调用任何 Android API。
- **不是全量主源编译**: 编译的只是本套件需要的 8 个文件闭包, UI 层、Hilt/Room 装配、`JschKnownHosts.kt`
  余下部分 (KnownHostsManager/迁移/编解码) 都不在其中; `VpnController` 与 `atomicWrite*` 是手写 stub
  (见 Stub 清单), 它们的行为差异不影响已通过用例的语义, 但也无法发现那两个替身背后的缺陷。
- **没有走 Gradle/AGP 的真实构建管线**: 编译参数与 `jvmTarget` 已对齐, `internal` 可见性由 `-Xfriend-paths` 近似。
  若 CI 的 classpath 与这里不同, 只可能影响"能否编译", 不影响已通过用例的语义。
- **`const val` 在编译期内联**: `SshKeyManagerAlgorithmTest` 读到的 `ALG_*` / `DEFAULT_ALGORITHM` 是编译器从
  真实 `SshKeyManager.kt` 内联进测试字节码的值 (Gradle 下同样如此), 所以它验证的是**编译时刻**的常量一致性;
  反向对照已证明该文件一改, 用例即红。
- **只跑了这 3 个套件**: 同包其它用例 (如 `SshKeyValidationTest`、`KnownHostsV2CodecTest`、`SshKeyManagerTest`)
  不在本流范围内; 也无 XML 报告、覆盖率 (JaCoCo)、变异测试, 不覆盖 ktlint/detekt/lint 门禁。
- **没有做全量变异验证**: 上面的反向对照只是 harness 自检, 不等于 `scripts/mutation_smoke.py` 的变异覆盖。
- 验证期间仓库被其它流并发修改 (`SshKeyManager.kt` 的 `M` 就是并发流把普通写改成 `atomicWrite*`); 本报告只对
  开头哈希列出的快照负责 (落笔前复核哈希未变)。

## 结论

- `EcdsaP384EncodingTest`: **PASS** (4/4)
- `SshKeyManagerAlgorithmTest`: **PASS** (4/4)
- `SshKeyManagerCommentTest`: **PASS** (3/3)
- **未发现真实 bug**: 3 个套件对当前真实生产源全部通过, 无断言失败、无异常、无跳过。
