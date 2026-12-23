# Pure suite verification 82 — `DnsInterceptorSchedulerTest`

Stream L66 of the resource-leak wave (read-only verification). Date: 2026-12-23.

Scope: compile and run
`app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsInterceptorSchedulerTest.kt`
against the real `DnsInterceptor.kt` (shared `dns-cleanup` scheduler, weak-reference
`CleanupTask`, `runHousekeeping`, `close`) and its DNS collaborators, without Gradle.

## Toolchain

Everything came from the local Gradle cache; no Gradle, no network, no repo writes
(all output went to `$TMPDIR/opencode/L66-verify`).

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17.0.20.1+0 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable:2.4.20` (`K2JVMCompiler`, `-jvm-target 17`) |
| Kotlin stdlib | `kotlin-stdlib:2.4.20` |
| Coroutines | `kotlinx-coroutines-core-jvm:1.10.1` (declared version in `app/build.gradle.kts`) |
| Test framework | `junit:4.13.2` + `hamcrest-core:1.3` |
| DNS library | `dnsjava:3.6.5` + transitive `org.slf4j:slf4j-api:2.0.17` (no provider → NOP logger; the jar is still required because `org.xbill.DNS.Name` initializes slf4j) |
| Annotations / DI | `androidx.annotation:annotation-jvm:1.9.1`, `javax.inject:javax.inject:1` |
| Compiler runtime extras | `kotlin-script-runtime:2.4.20`, `kotlin-daemon-embeddable:2.4.20`, `trove4j:1.0.20200330`, `org.jetbrains:annotations:23.0.0` (only on the embedded compiler's own classpath) |

No `android.jar` is needed: the only Android surfaces in this closure are
`android.util.Log` (stubbed) and `androidx.annotation.VisibleForTesting` (real jar).

## Suite

All sources below were compiled together in one `kotlinc` invocation (same module, so
`internal` members such as `cleanupTaskForTest()` / `cleanupFutureForTest()`,
`DnsInterceptor.CleanupTask`, `pendingQueries`, `dnsCache`, `pendingFakeIpRelease`,
`fakeIpCounter` and `runHousekeeping` are visible exactly as in the app module).

Production (real):
- `domain/vpn/DnsInterceptor.kt` (the object under test: `sharedCleanupScheduler`,
  `CleanupTask`, `runHousekeeping`, `close`)
- `domain/vpn/DnsResponseQueue.kt`, `DnsSystemResolver.kt`, `DnsQueryPipeline.kt`,
  `DnsFakeIp.kt` (`sweepPendingFakeIpRelease`, `resetFakeIpCounters`,
  `seedRealIpMappingForTest`), `DnsCache.kt` (`DnsResponseCache.removeExpired`),
  `DnsDiagnostics.kt`
- `domain/vpn/LruStringMap.kt` (mapping-table storage), `AdBlocker.kt` +
  `GfwListMatcher.kt` (referenced by `DnsInterceptor.adBlocker`), `StageCounters.kt` +
  `StageHealthEvaluator.kt`, `VpnNetwork.kt`
- `domain/model/DomainModels.kt` (`HealthStep` key type)
- `domain/obs/AppLogHub.kt`, `LogLevel.kt`, `LogLine.kt`, `AppMetrics.kt`

Stubs (documented, kept outside the repo in the temp dir):
- `android.util.Log` — object with `d/i/w/e` `(tag, msg)` and `(tag, msg, Throwable)`
  overloads that print; equivalent to Gradle's `isReturnDefaultValues=true`. This suite
  asserts nothing about logcat output.
- `VpnController` (`domain.usecase`) — `object` with only the surface the DNS sources
  use: `appLog` / `appLogThrottled` forwarding to `AppLogHub` (same as production) and
  `isFakeIp` delegating to `VpnNetwork.isFakeIp`. The real class pulls in Android/Hilt/
  Room and the whole data plane.
- `DomainListManager` (`data.local`) — `class` with only
  `fun matches(host: String): Boolean = false`; the field stays null in this suite.
- `cn.srv0.sshinjector.R` — generated resource class, not source; minimal
  `object R { object string { … } }` with the 13 ids `DomainModels.kt` references.

Test:
- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsInterceptorSchedulerTest.kt`
  (192 lines, 6 `@Test`, no `@Ignore`, no `Assume.`)

## Results

Compile: **success**, one invocation, exit 0, no warnings, **56** `.class` files
(2026-12-23 16:30). Run via
`org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.DnsInterceptorSchedulerTest`:

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
| --- | --- | --- | --- | --- | --- | --- |
| `DnsInterceptorSchedulerTest` | success | 6 | 0 | 0 | 0 | **PASS** (`OK (6 tests)`) |

- Test count matches the source: 6 `@Test` annotations, 6 executed.
- Stability: 3 consecutive runs, all `OK (6 tests)` (0.103s / 0.050s / 0.105s).
- Thread hygiene: the suite closes every instance it creates in `@After`
  (`close()` cancels the per-instance future; `removeOnCancelPolicy` removes it from the
  shared queue), and the two fake-scheduler cases use a private `dns-cleanup-test`
  executor that is `shutdownNow()`-ed. The single shared `dns-cleanup` daemon thread is
  process-lifetime by design (`sharedCleanupScheduler` is deliberately never shut down),
  so it remains after the suite but does not keep the JVM alive: the JUnit process
  exited normally with status 0 after every run.

## Failures

None. No first failure to report.

## Limitations

- Only the files listed above were compiled. `VpnController`, `DomainListManager`,
  `android.util.Log` and `R` are stubs, so this run says nothing about those classes'
  own behaviour; it verifies the DNS sources only.
- No Android runtime: `Log` prints to stdout, there is no device/emulator, no TUN and no
  real network.
- No Gradle means no ktlint/detekt/lint gates and no JaCoCo coverage; this is a
  compile-and-execute check only.
- Kotlin 2.4.20, coroutines 1.10.1, dnsjava 3.6.5 and JUnit 4.13.2 match the project's
  declared versions, but the exact dependency graph was not resolved by Gradle, so a
  mismatch elsewhere in the module would not be caught here.
- The working tree is being edited concurrently by other streams; this report locks the
  snapshot compiled at 16:30 (`DnsInterceptor.kt` 16:20, `DnsInterceptorSchedulerTest.kt`
  16:25, both modified/untracked in git at that moment).
- The scheduler-lifecycle assertions are deterministic by design (thread count, direct
  task-body invocation with a fixed clock, future cancellation state, structural field
  inspection), but they cover only what the suite asserts; they are not a proof that no
  other housekeeping path can leak.

## Verdict

- `DnsInterceptorSchedulerTest` (6 tests): **PASS** (3/3 runs).
- Real bug found: **none** in `DnsInterceptor`'s shared-scheduler / `CleanupTask` /
  `runHousekeeping` / `close` behaviour; no assertion failure, no exception, no leftover
  per-instance scheduled task.
