# Pure suite verification 57: DomainStatsStoreTest

Stream L28 (resource-leak wave), read-only verification stream.
Date: 2026-12-23. Workspace: `/Users/tongtengfei/workspace/sshinjector`.

## Toolchain

Hand-assembled from the local Gradle cache; no Gradle, no `gradlew`, no network:

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17.0.20.1 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable-2.4.20.jar` (run as `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) |
| Compiler runtime deps | `kotlin-stdlib-2.4.20.jar`, `kotlin-script-runtime-2.4.20.jar`, `kotlin-reflect-2.3.20.jar`, `kotlinx-coroutines-core-jvm-1.10.1.jar`, `trove4j-1.0.20200330.jar`, `annotations-23.0.0.jar` |
| Kotlin stdlib (target) | `kotlin-stdlib-2.4.20.jar` |
| Coroutines | `kotlinx-coroutines-core-jvm-1.10.1.jar` |
| Coroutines test | `kotlinx-coroutines-test-jvm-1.10.1.jar` (for `runTest` / `StandardTestDispatcher` / `advanceUntilIdle`) |
| Test framework | `junit-4.13.2.jar` + `hamcrest-core-1.3.jar` |
| Injection annotations | `javax.inject-1.jar` (`@Inject`/`@Singleton` on `DomainStatsStore`) |

**No Android stubs were needed.** `DomainStatsStore.kt` is pure JVM: its only
dependencies are `kotlinx.coroutines` and `javax.inject`; it never touches the Android
framework or `android.util.Log`. The test adds only JUnit and coroutines-test
(the `ManualDispatcher` in the test is a hand-written `CoroutineDispatcher`).

Compile command (essence):

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17 java \
  -cp kotlin-compiler-embeddable-2.4.20.jar:kotlin-stdlib-2.4.20.jar:kotlin-script-runtime-2.4.20.jar:kotlin-reflect-2.3.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:trove4j-1.0.20200330.jar:annotations-23.0.0.jar \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -jvm-target 17 \
  -classpath <runtime CP below> -d <tmp>/out <sources below>
```

Runtime classpath: `kotlin-stdlib-2.4.20.jar`, `kotlinx-coroutines-core-jvm-1.10.1.jar`,
`kotlinx-coroutines-test-jvm-1.10.1.jar`, `junit-4.13.2.jar`, `hamcrest-core-1.3.jar`,
`javax.inject-1.jar`.

Run command (essence):

```bash
java -cp <tmp>/out:<runtime CP> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.domain.vpn.DomainStatsStoreTest
```

All compilation output and scratch files live outside the repo in
`/private/var/folders/mj/.../T/opencode/verify-57/`; the repository was not modified.

## Suite

One real, unmodified test source:

- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/DomainStatsStoreTest.kt` (30 `@Test` methods)

Real production source compiled with it:

- `domain/vpn/DomainStatsStore.kt` (`DomainStatsStore`, `CloseKind`, `DomainStatSnapshot`)

Compilation succeeded on the first attempt: 12 class files emitted, **zero compiler
diagnostics** (the compile log is empty — no warnings in production or test sources).

The suite covers aggregation semantics (`recordClose` accumulation, `firstSeenAt` kept,
`INTERNAL_FAILURE`-only failure counting), `attachRealIp` pair-replacement and
`realIpTotal` truncation visibility, `attachAppUid` slot/dedupe/overflow accounting,
snapshot copy semantics, `clear()` resetting size/trimmed/overflow counters, the
"trim never on the hot path" discipline (`recordClose` only sets a flag), the
30s `maybeTrim` gate, hard-overflow bypass, the shared process-level trim scope
(the newest case: `default stores share one process-level trim scope while an injected
scope is kept`), single-flight coalescing and follow-up re-arming, cancellation
restoring the gate/in-flight marker, the `clear()` ↔ in-flight-sweep session-epoch
protocol (3 cases), and an 8-thread × 200-close concurrency case that must lose no updates.

## Results

| Suite | Compile | Tests | Failures | Errors | Skipped | JUnit time | Result |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `DomainStatsStoreTest` | success (12 class files, no diagnostics) | 30 | 0 | 0 | 0 | 0.158 s | PASS (`OK (30 tests)`) |

Test count matches the source (30 `@Test` occurrences = 30 executed).
The run was repeated three more times: `OK (30 tests)` every time, so the concurrency
case (`concurrent recordClose does not lose updates`) and the dispatcher-driven trim
cases were stable across four runs.

## Failures

None. No test failed in any run, so there is no first failure to report.

## Limitations

- Single machine (macOS/darwin, Apple Silicon, JDK 17), four runs total; no stress or repetition campaign.
- The hand-assembled toolchain may differ subtly from the Gradle build's exact compiler flags, though both use Kotlin 2.4.20 and JDK 17.
- No Android runtime behaviour is exercised (this source does not touch it).
- The working tree may be modified by other concurrent streams, so the compiled sources are the working-tree state at run time (2026-12-23), not necessarily `HEAD`.

## Verdict

- `DomainStatsStoreTest`: **PASS** (30/30).
- Real bug found: **none** in `DomainStatsStore.kt`.
