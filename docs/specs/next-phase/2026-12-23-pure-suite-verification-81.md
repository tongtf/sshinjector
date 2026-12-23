# Pure JVM suite verification · stream L63 (`AesGcmCipherTest` / `SshKeyValidationTest` / `LogRedactionTest` / `ProbeUrlValidatorTest`)

> 2026-12-23 resource-leak wave, READ-ONLY verification stream: no Gradle, no edits to source/tests/scripts/CI/AGENTS.md/other docs, no git writes. The only file written is this report.
> Artifacts live outside the repo: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-81`.
> What was compiled is the **current working-tree state** of the sources and tests (HEAD `391efd8` plus concurrent uncommitted work), not a copy of `HEAD` and not stale `app/build` output.

## Toolchain

No Gradle was started and nothing was downloaded. Every artifact came from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1/`) or the installed Android SDK.

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17/bin/java`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Stdlib (code under test) | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| JSch (compile-only, for `AndroidKeyStoreIdentity.kt`) | `com.github.mwiede:jsch` | 2.28.7 |
| Android API stubs (compile-only) | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |

Compiler-process-only jars (on the compiler's `java -cp`, never on the code under test's classpath, so they cannot mask a problem in the code): `kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.2`, `org.jetbrains:annotations 23.0.0`.

Compile flags aligned with `app/build.gradle.kts`: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`. Test compiles add `-Xfriend-paths=<classes-main>` (same-module visibility for `internal` declarations, as Gradle gives the test source set).

**Minimal stub (outside the repo, one only):** `data.remote.ssh.SshKeyManager` with just the companion `ALG_*` constants (`P256=0`, `RSA4096=1`, `P384=2`, `Ed25519=3`) copied verbatim from the real `SshKeyManager.kt`. The real class is an Android Keystore / Hilt / JSch component, and `SshKeyValidationTest` only reads those constants. No other class was stubbed: `android.jar` supplies the Android framework types at compile time, and it is **not** on the runtime classpath of suite 2, so no Android class is ever loaded.

Method per suite: compile production sources (+ documented stub) to `main/`, compile the single test class to `test/`, then `java -cp <test:main:stdlib:junit:hamcrest[:jsch]> org.junit.runner.JUnitCore <FQCN>`.

## Suites

| Suite | Sources under test (verbatim) | Stubs | Dependency surface |
|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.AesGcmCipherTest` (8) | `data/remote/ssh/AesGcmCipher.kt` | none | JDK only (`javax.crypto`, `java.util.Base64`) + JUnit |
| `cn.srv0.sshinjector.data.remote.ssh.SshKeyValidationTest` (16) | `data/remote/ssh/SshKeyValidation.kt`, `data/remote/ssh/AndroidKeyStoreIdentity.kt` (for the real `ECDSA_P384_MIN_BITS = 320`) | `SshKeyManager` (companion constants only) | JDK + `android.jar` (compile only) + JSch + JUnit |
| `cn.srv0.sshinjector.ui.screen.settings.LogRedactionTest` (42) | `ui/screen/settings/LogRedaction.kt` | none | Kotlin stdlib + JUnit |
| `cn.srv0.sshinjector.domain.vpn.ProbeUrlValidatorTest` (24) | `domain/vpn/ProbeUrlValidator.kt` | none | JDK only (`java.net.URI`) + JUnit |

Class-file counts: suite 1 = 2 main + 2 test; suite 2 = 6 main + 2 test; suite 3 = 1 main + 3 test; suite 4 = 1 main + 1 test. Every compile finished with **exit 0 and no diagnostics** (all compile logs are 0 bytes).

## Results table

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `AesGcmCipherTest` | OK (exit 0, 0 warnings) | 8 | 0 | 0 | 0 | PASS — `OK (8 tests)` |
| `SshKeyValidationTest` | OK (exit 0, 0 warnings) | 16 | 0 | 0 | 0 | PASS — `OK (16 tests)` |
| `LogRedactionTest` | OK (exit 0, 0 warnings) | 42 | 0 | 0 | 0 | PASS — `OK (42 tests)` |
| `ProbeUrlValidatorTest` | OK (exit 0, 0 warnings) | 24 | 0 | 0 | 0 | PASS — `OK (24 tests)` |

Total **90/90 tests pass**. Test counts were independently checked against the `@Test` annotations in the four test files (8 + 16 + 42 + 24 = 90) and match what JUnit executed; no `@Ignore`, no `Assume.`.

Each suite was run **4 times** (initial + 3 repeats), all green: `AesGcmCipherTest` 0.077–0.146 s, `SshKeyValidationTest` 0.457–0.640 s, `LogRedactionTest` 1.534–1.788 s, `ProbeUrlValidatorTest` 0.020–0.030 s.

## Failures

None. Every suite reports `OK (N tests)` with 0 failures, 0 errors and 0 skipped, so there is no "first failure" to record.

## Limitations

- **JVM, not Android**: macOS on JDK 17.0.20.1. No Robolectric, no instrumentation, no device. `android.jar` is only the API-37 compile stub; suite 2 never executes Android framework code (the Android classes in `AndroidKeyStoreIdentity.kt` are compiled but never loaded or invoked by the test).
- **Stub fidelity**: the `SshKeyManager` constants were copied from the real source but the stub cannot detect future drift in that transitive class. No production logic under test is stubbed.
- **`-Xfriend-paths`** approximates Gradle's same-module `internal` visibility; it only affects visibility checks, not generated code.
- **No Gradle**: no KSP/Hilt/Room code generation, no resource compilation, no JUnit XML reports, no test filtering, and none of the quality gates (ktlint/detekt/lint/coverage/mutation) ran. This verifies 4 suites (90 tests), not the rest of the ~950-test suite.
- **Hand-assembled classpath** from the Gradle cache is not the Gradle dependency graph; versions here are the cached ones (JSch 2.28.7 and Kotlin 2.4.20 match the project pin).
- **Working-tree state**: HEAD `391efd8` + 341 dirty files from concurrent streams at run time; `ProbeUrlValidator.kt`, `LogRedaction.kt` and their tests are untracked new files. Results describe this checkout only.
- `LogRedactionTest` has wall-clock guards (5 s per adversarial input); a very slow machine could in principle flip them, though the whole suite finished in < 2 s here.
- No mutation testing: green means the suites do not fail, not that their assertions are maximally sensitive.

## Verdict

- `AesGcmCipherTest`: **PASS** (8/8)
- `SshKeyValidationTest`: **PASS** (16/16)
- `LogRedactionTest`: **PASS** (42/42)
- `ProbeUrlValidatorTest`: **PASS** (24/24)

**No real bug found**: all four suites are green against the current production sources, with no assertion failure, exception or skip.
