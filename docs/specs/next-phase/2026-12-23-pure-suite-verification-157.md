# Pure JVM suite verification · stream S27 (`LogRedactionTest`)

> 2026-12-23 OCR-review fix wave, READ-ONLY verification stream: no Gradle, no edits to source/tests/scripts/CI/AGENTS.md/other docs, no git writes. The only file written is this report.
> Artifacts live outside the repo: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-157`.
> What was compiled is the **current working-tree state** of the source and test (HEAD `24d0287` plus uncommitted work from concurrent streams), not a copy of `HEAD` and not stale `app/build` output.

## Toolchain

No Gradle was started and nothing was downloaded. Every artifact came from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1/`).

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17/bin/java`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Stdlib (code under test) | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

Compiler-process-only jars (on the compiler's `java -cp`, never on the code under test's runtime classpath): `kotlin-stdlib 2.4.20` (the embeddable compiler itself fails to start without it: `NoClassDefFoundError: kotlin/jvm/internal/markers/KMappedMarker`), `kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.2`, `org.jetbrains:annotations 23.0.0`.

Compile flags aligned with `app/build.gradle.kts`: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`. The test compile adds `-Xfriend-paths=<classes-main>` (same-module visibility for `internal` declarations, as Gradle gives the test source set).

**No Android stubs needed**: `LogRedaction.kt` imports nothing from Android (`android.jar` was not on any classpath), and the test only uses `org.junit.*` + `kotlin.random.Random`.

Method: compile `LogRedaction.kt` to `main/`, compile `LogRedactionTest.kt` to `test/`, then `java -cp <test:main:stdlib:junit:hamcrest> org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.screen.settings.LogRedactionTest`.

## Suite

| Suite | Sources under test (verbatim) | Stubs | Dependency surface |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.screen.settings.LogRedactionTest` (44) | `ui/screen/settings/LogRedaction.kt` | none | Kotlin stdlib + JUnit |

Class-file counts: 1 main (`LogRedactionKt`) + 3 test (the class plus the two private nested classes `Ipv6Adjacency` / `Splice`). Both compiles finished with **exit 0 and no diagnostics** (both compile logs are 0 bytes).

## Results

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `LogRedactionTest` | OK (exit 0, 0 warnings) | 44 | 0 | 0 | 0 | PASS — `OK (44 tests)` |

- The count matches the expected **44** after the S15 fix and was independently checked against the `@Test` annotations in the test file (44); no `@Ignore`, no `Assume.`.
- Ran **3 times** (initial + 2 repeats), all green: 1.031 s / 0.906 s / 0.936 s.
- Covers the current working tree, including the regression cases for the two earlier defects (`long dotted label runs are scanned without a stack overflow`, `adjacent scheme relative tokens are idempotent`) and the deterministic 1000-round property fuzz.

## Failures

None. The suite reports `OK (44 tests)` with 0 failures, 0 errors and 0 skipped, so there is no "first failure" to record.

## Limitations

- **JVM, not Android**: macOS on JDK 17.0.20.1. No Robolectric, no instrumentation, no device. This is adequate here because the source under test is a pure regex/text function with no Android dependency.
- **`-Xfriend-paths`** approximates Gradle's same-module `internal` visibility; it only affects visibility checks, not generated code.
- **No Gradle**: no JUnit XML reports, no test filtering, and none of the quality gates (ktlint/detekt/lint/coverage/mutation) ran. This verifies one suite (44 tests), not the rest of the ~950-test suite.
- **Hand-assembled classpath** from the Gradle cache is not the Gradle dependency graph; versions here are the cached ones (Kotlin 2.4.20 matches the project pin).
- **Working-tree state**: HEAD `24d0287` + 51 dirty files from concurrent streams at run time; results describe this checkout only.
- The adversarial cases carry wall-clock guards (5 s per input); a very slow machine could in principle flip them, though the whole suite finished in ~1 s here.
- No mutation testing: green means the suite does not fail, not that its assertions are maximally sensitive.

## Verdict

- `LogRedactionTest`: **PASS** (44/44)

**No real bug found**: the suite is green against the current production source, with no assertion failure, exception or skip.
