# Pure JVM suite verification · stream S39 (`SshIoDispatcherTest`, `DomainStatsStoreTest`)

> 2026-12-23 OCR-review fix wave, READ-ONLY verification stream: no Gradle, no edits to source/tests/scripts/CI/AGENTS.md/other docs, no git writes. The only file written is this report.
> Artifacts live outside the repo: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-168`.
> What was compiled is the **current working-tree state** of the sources and tests (HEAD `24d0287` plus uncommitted work from concurrent streams), not a copy of `HEAD` and not stale `app/build` output.

## Toolchain

No Gradle was started and nothing was downloaded. Every artifact came from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1/`), and versions match the project pins in `app/build.gradle.kts` (`kotlinx-coroutines-android:1.10.1`, `kotlinx-coroutines-test:1.10.1`, `junit:junit:4.13.2`).

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17/bin/java`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Stdlib (code under test) | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Coroutines | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 (project pin) |
| Coroutines test | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` | 1.10.1 (project pin) |
| DI annotations | `javax.inject:javax.inject` | 1 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

Compiler-process-only jars (on the compiler's `java -cp`, never on the code under test's runtime classpath): `kotlin-stdlib 2.4.20`, `kotlin-script-runtime 2.4.20`, `kotlinx-coroutines-core-jvm 1.10.1`, `org.jetbrains:annotations 23.0.0`.

Compile flags aligned with `app/build.gradle.kts`: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`. The test compiles add `-Xfriend-paths=<classes-main>` (same-module visibility for `internal` declarations, as Gradle gives the test source set).

Method: compile the production sources to `main/`, compile the test to `test/`, then `java -cp <test:main:stdlib:coroutines[:coroutines-test]:inject:junit:hamcrest> org.junit.runner.JUnitCore <suite>`.

## Suites

| Suite | Sources under test (verbatim) | Stubs | Dependency surface |
|---|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.SshIoDispatcherTest` | `domain/vpn/SshIoDispatcher.kt` + its log dependencies `domain/obs/{AppLogHub,AppMetrics,LogLevel,LogLine}.kt` | `domain/usecase/VpnController.kt` — log-facade stub: a `class VpnController` whose companion reproduces only `appLog(message, level)` and `appLogThrottled(message, windowMs, level, throttleKey)` with the real signatures, forwarding to the real `AppLogHub`. The real class is a 557-line Android-dependent orchestrator that is not otherwise reachable from `SshIoDispatcher`. | Kotlin stdlib + coroutines-core + `javax.inject` + JUnit |
| `cn.srv0.sshinjector.domain.vpn.DomainStatsStoreTest` | `domain/vpn/DomainStatsStore.kt` | none | Kotlin stdlib + coroutines-core + coroutines-test + `javax.inject` + JUnit |

Class-file counts: `SshIoDispatcherTest` 14 main (incl. the 2 stub classes) + 11 test; `DomainStatsStoreTest` 7 main + 5 test. All four compiles finished with **exit 0 and no diagnostics** (all compile logs are 0 bytes).

`DomainStatsStoreTest` must run with cwd = repo root: two tests (`the diagnostic counters are reset and incremented under the gate`, `clear empties the map and the pending flag inside the gate block`) read `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DomainStatsStore.kt` from disk; the helper accepts cwd = repo root or `app/` and fails loudly otherwise.

## Results

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `SshIoDispatcherTest` | OK (exit 0, 0 warnings) | 12 | 0 | 0 | 0 | PASS — `OK (12 tests)` |
| `DomainStatsStoreTest` | OK (exit 0, 0 warnings) | 33 | 0 | 0 | 0 | PASS — `OK (33 tests)` |

- `DomainStatsStoreTest` count matches the expected **33** and was checked against the `@Test` annotations in the file (33); no `@Ignore`, no `Assume.`.
- `SshIoDispatcherTest` has **12** tests, not the expected 11: at HEAD `24d0287` the file has 11 `@Test`, and this wave's uncommitted work added one (`overflow runs both workers concurrently before the queue fills`, the OCR #29 core=0 regression case). The current working tree is what was verified, so the recorded count is 12.
- Each suite ran **3 times**, all green. `SshIoDispatcherTest`: 0.211 s on the first run (repeats also `OK (12 tests)`). `DomainStatsStoreTest`: 0.13 s on the first run (repeats also `OK (33 tests)`).
- All waits in both suites are latch-based with bounded timeouts, so the runs are not timing-gambling passes; the concurrency tests (`pool grows to cover 40 concurrent blocking readers`, `concurrent recordClose does not lose updates`, the clear/sweep epoch tests) all completed well inside their bounds.

## Failures

None. Both suites report `OK (...)` with 0 failures, 0 errors and 0 skipped, so there is no "first failure" to record.

## Limitations

- **JVM, not Android**: macOS on JDK 17.0.20.1. No Robolectric, no instrumentation, no device.
- **`VpnController` is a stub**, not the real class: only the two log facades used by `SshIoDispatcher.kt` are reproduced (same signatures, forwarding to the real `AppLogHub`). The stub is documented in the Suites table; no other production member of `VpnController` is exercised, but nothing else is reachable from these suites anyway.
- **`-Xfriend-paths`** approximates Gradle's same-module `internal` visibility; it only affects visibility checks, not generated code.
- **No Gradle**: no JUnit XML reports, no test filtering, and none of the quality gates (ktlint/detekt/lint/coverage/mutation) ran. This verifies two suites (45 tests), not the rest of the ~950-test suite.
- **Hand-assembled classpath** from the Gradle cache is not the Gradle dependency graph; versions here are the cached ones, which match the project pins.
- **Working-tree state**: HEAD `24d0287` plus uncommitted files from concurrent streams at run time (`SshIoDispatcher.kt`, `SshIoDispatcherTest.kt`, `DomainStatsStore.kt`, `DomainStatsStoreTest.kt` are all modified); results describe this checkout only.
- The saturation tests really create `MAX_THREADS` (176) worker threads per pool, so a thread-starved machine could in principle time them out; here they passed three times in a fraction of a second.
- No mutation testing: green means the suites do not fail, not that their assertions are maximally sensitive.

## Verdict

- `SshIoDispatcherTest`: **PASS** (12/12)
- `DomainStatsStoreTest`: **PASS** (33/33)

**No real bug found**: both suites are green against the current production sources, with no assertion failure, exception or skip.
