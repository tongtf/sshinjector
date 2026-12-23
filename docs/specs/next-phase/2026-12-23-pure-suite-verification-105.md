# Pure JVM suite verification · stream L100 (`SshKeyManagerTest`)

> 2026-12-23 resource-leak wave, READ-ONLY verification stream: no Gradle, no edits to source/tests/scripts/CI/AGENTS.md/other docs, no git writes. The only file written is this report.
> Artifacts live outside the repo: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-105`.
> What was compiled is the **current working-tree state** of the sources and tests (HEAD `391efd8` plus 374 concurrently dirty files), not a copy of `HEAD` and not stale `app/build` output.

## Toolchain

No Gradle was started and nothing was downloaded. Every artifact came from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1/`) or the installed Android SDK.

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17/bin/java`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Stdlib (code under test) | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| JSch (compile-only, for `AndroidKeyStoreIdentity.kt` / `SshKeyEncoding.kt`) | `com.github.mwiede:jsch` | 2.28.7 |
| `javax.inject` (compile-only, `@Inject`/`@Singleton`) | `javax.inject:javax.inject` | 1 |
| Hilt qualifier (compile-only, `@ApplicationContext`) | `com.google.dagger:hilt-android` `classes.jar` (extracted from the AAR) | 2.60.1 |
| Android API stubs (compile-only) | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |

Compiler-process-only jars (on the compiler's `java -cp`, never on the code under test's classpath): `kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.2`, `org.jetbrains:annotations 23.0.0`.

Compile flags aligned with `app/build.gradle.kts`: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`. The test compile adds `-Xfriend-paths=<classes-main>` (same-module visibility for `internal` declarations, as Gradle gives the test source set).

## Suite

| Suite | Tests | Production sources under test (verbatim) | Stubs | Dependency surface |
|---|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.SshKeyManagerTest` | 4 (`@Test` count = JUnit executed count) | `data/remote/ssh/SshKeyValidation.kt` (the exercised logic: `importedKeyPayloadSize`, `requireImportableKeySize`, `requirePayloadSize`, `MAX_IMPORTED_KEY_SIZE`); supporting closure compiled verbatim: `data/remote/ssh/SshKeyManager.kt`, `AndroidKeyStoreIdentity.kt`, `SshKeyEncoding.kt`, `SshKeyAuth.kt`, `domain/obs/LogLevel.kt` | `VpnController` (log sink only), `atomicWriteText`/`atomicWriteBytes` (2 helpers) | JDK only at runtime (kotlin-stdlib + JUnit); `android.jar`, JSch, `javax.inject`, Hilt are compile-only |

The four test cases: `payload size counts passphrase and utf8 bytes` · `payload exactly at the limit is accepted` · `oversized pem is rejected before it can be persisted` · `passphrase bytes count toward the limit`. No `@Ignore`, no `Assume.`.

The suite name mentions the manager, but per its own KDoc (`SshKeyManager 本身依赖 AndroidKeyStore, 无法在 JVM 单测构造`) it only exercises pure functions. **The real `SshKeyManager.kt` is still compiled verbatim** (its companion `ALG_*` constants and the `SshKeyManager` receiver types are needed by `SshKeyValidation.kt` / `SshKeyEncoding.kt` / `SshKeyAuth.kt`); it is simply never loaded or instantiated at runtime. The suite does **not** depend on the real Android Keystore, so nothing had to be stopped.

**Stubs (outside the repo, two only):**

- `cn.srv0.sshinjector.domain.usecase.VpnController` — only the log sink `appLog(message, level)` / `appLogThrottled(message, windowMs, level, throttleKey)`, parameter names/order/defaults copied from the real companion object. The real class is the Hilt-managed VPN runtime facade; `SshKeyManager.reportInvalidatedKey` is its only consumer here.
- `cn.srv0.sshinjector.data.remote.ssh.atomicWriteText` / `atomicWriteBytes` (the 2-arg forms used by `SshKeyManager.kt`) — the real implementations live in `JschKnownHosts.kt`, whose compilation drags in `KnownHostsV2Codec`/`KnownHostsMigrator`/`KnownHostsManager` and their Hilt/coroutine closure. Plain `File.writeText`/`writeBytes`; **not exercised** by this suite.

No class under test is stubbed: `SshKeyValidation.kt` is the repo file byte-for-byte.

## Results

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `SshKeyManagerTest` | OK (exit 0, 0 warnings, 0-byte log) | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)`, 0.014 s |

- Production compile: 8 Kotlin files (6 real + 2 stub files) → **13 classes**, exit 0, no diagnostics.
- Test compile: 1 file → **1 class**, exit 0, no diagnostics.
- The run was repeated **4 times** total, all `OK (4 tests)`.
- The runtime classpath contains **no `android.jar` and no JSch** (`classes-test:classes-main:kotlin-stdlib:junit:hamcrest`): a pass proves the suite loads only pure Kotlin/JDK classes, never an Android or JSch class.

**Mutation self-check (optional, in the temp dir only):** two point mutations of `SshKeyValidation.kt` were compiled into separate class dirs and the same compiled test was run against them:

| Mutant | Change | Outcome |
|---|---|---|
| M1 | `MAX_IMPORTED_KEY_SIZE = 64 * 1024` → `64 * 1024 + 1` | KILLED — 2 failures: `oversized pem is rejected before it can be persisted` (`AssertionError: 超限私钥必须在写入前被拒绝`) and `passphrase bytes count toward the limit` (`AssertionError: 口令字节也必须计入落盘载荷上限`) |
| M2 | `importedKeyPayloadSize` drops the passphrase bytes | KILLED — 2 failures: `payload size counts passphrase and utf8 bytes` (`AssertionError: expected:<12> but was:<7>`) and `passphrase bytes count toward the limit` (`AssertionError: 口令字节也必须计入落盘载荷上限`) |

So the green run is not vacuous: the assertions discriminate both the limit boundary and the payload formula.

**Source snapshot (SHA-256, first 16 hex chars):**

| File | SHA-256 prefix |
|---|---|
| `data/remote/ssh/SshKeyManager.kt` (working tree, `M`) | `de2b4dad25a9fa34` |
| `data/remote/ssh/SshKeyValidation.kt` | `9fbc94110c8049be` |
| `data/remote/ssh/AndroidKeyStoreIdentity.kt` | `0b51936974cc8ed0` |
| `data/remote/ssh/SshKeyEncoding.kt` | `e67810fee5672614` |
| `data/remote/ssh/SshKeyAuth.kt` | `74e0e9d6e68b6f8b` |
| `domain/obs/LogLevel.kt` | `ff86c1f65030f949` |
| `data/remote/ssh/SshKeyManagerTest.kt` (test) | `1fab6b5bdc2f996a` |

`SshKeyManagerTest.kt` and `SshKeyValidation.kt` are clean (unmodified from `HEAD`); `SshKeyManager.kt` carries concurrent uncommitted changes (atomic-write call sites).

## Failures

None. 4/4 tests green on every run, so there is no "first failure" to record. (The only failures ever observed were the deliberate mutation runs above, and an early mutant artifact whose renamed file changed the facade class name to `M1_SshKeyValidationKt`; after keeping the file name `SshKeyValidation.kt`, both mutants failed for genuine assertion reasons, as listed.)

## Limitations

- **JVM, not Android**: macOS arm64 on JDK 17.0.20.1. No Robolectric, no instrumentation, no device. `android.jar` is only the API-37 compile stub (methods throw `Stub!` if called); the suite never calls Android framework code.
- **`SshKeyManager` is compiled but never instantiated**: its constructor opens the `AndroidKeyStore`, which does not exist on a JVM; the suite deliberately tests only the pure validation logic. Keystore-backed behaviour (import/load/delete, AES-GCM wrapping) is not covered by this run.
- **Stub fidelity**: `VpnController` mirrors only the log-sink signatures and `atomicWrite*` is a plain write; neither is exercised here, but they cannot detect future drift in the real classes. No production logic under test is stubbed.
- **`-Xfriend-paths`** approximates Gradle's same-module `internal` visibility; it only affects visibility checks, not generated code.
- **No Gradle**: no KSP/Hilt/Room code generation, no resource compilation, no JUnit XML reports, no test filtering, and none of the quality gates (ktlint/detekt/lint/coverage/mutation) ran. This verifies one suite (4 tests), not the rest of the ~950-test suite.
- **Hand-assembled classpath** from the Gradle cache is not the Gradle dependency graph; versions are the cached ones (Kotlin 2.4.20, JSch 2.28.7 match the project pins).
- **Working-tree state**: HEAD `391efd8` + 374 dirty files from concurrent streams at run time. Results describe this checkout only.
- No coverage and no systematic mutation testing: the two mutants above are a spot check, not a mutation score.

## Conclusion

- **`SshKeyManagerTest`: PASS (4/4)**, 4 consecutive green runs, compiled against the real production sources with zero warnings.
- **No real bug found**: the import-payload size gate behaves as asserted at the boundary (exactly at the limit accepted, one byte over rejected before persistence) and counts passphrase + UTF-8 bytes correctly.
