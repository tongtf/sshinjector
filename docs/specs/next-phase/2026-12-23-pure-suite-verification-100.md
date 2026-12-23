# Pure suite verification 100 — `DnsOnResponseTest` + `DnsResponseQueueTest`

Stream L94 of the resource-leak wave (read-only verification). Date: 2026-12-23.

Scope: compile and run
`app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsOnResponseTest.kt` and
`app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsResponseQueueTest.kt`
against the real DNS production sources as they stand in the working tree
(`DnsInterceptor` changed again: process-wide shared cleanup scheduler + weakly-referenced
`CleanupTask`), without Gradle. Recipe reused: `2026-12-23-pure-suite-verification-25.md`.

## Toolchain

Everything came from the local Gradle cache; no Gradle, no network, no repo writes
(all output went to `$TMPDIR/opencode/l94-dns-verify`).

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable:2.4.20` (invoked as `K2JVMCompiler`, JVM backend, `-jvm-target 17`) |
| Kotlin stdlib | `kotlin-stdlib:2.4.20` |
| Coroutines | `kotlinx-coroutines-core-jvm:1.10.1` + `kotlinx-coroutines-test-jvm:1.10.1` (matches `app/build.gradle.kts`) |
| Test framework | `junit:4.13.2` + `hamcrest-core:1.3` |
| DNS library | `dnsjava:dnsjava:3.6.5` + transitive `org.slf4j:slf4j-api:2.0.17` (no provider → NOP logger, but the jar is required: `org.xbill.DNS.Name` fails to initialize without it) |
| Annotations / DI | `androidx.annotation:annotation-jvm:1.9.1`, `javax.inject:javax.inject:1` |
| Compiler runtime extras | `kotlinx-coroutines-core-jvm:1.10.1`, `org.jetbrains:annotations:23.0.0` (the 2.4.20 embedded compiler needs both on its own classpath) |

## Suites

All sources below were compiled together in one `kotlinc` invocation (same module, so
`internal` members such as `pendingResponses`, `sessionLock`, `dnsSessionGeneration`,
`cleanupFutureForTest()` and the `*ForTest()` hooks are visible, exactly as in the app module).

Production (real, working-tree versions):
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsInterceptor.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsResponseQueue.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsSystemResolver.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsQueryPipeline.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsFakeIp.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsCache.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsDiagnostics.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/LruStringMap.kt` (map storage of `DnsInterceptor`)
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/AdBlocker.kt` + `GfwListMatcher.kt` (referenced by `DnsInterceptor.adBlocker`)
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/StageCounters.kt` + `StageHealthEvaluator.kt` (`StageCounters.snapshot()` returns `StageSignals`; `DnsOnResponseTest` asserts `dnsErrors`)
- `app/src/main/java/cn/srv0/sshinjector/domain/model/DomainModels.kt` (`HealthStep` is the key type of `StageHealthEvaluator`; also references 13 `R.string` ids)
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/VpnNetwork.kt` (fake-IP predicate used by the `VpnController.isFakeIp` stub)
- `app/src/main/java/cn/srv0/sshinjector/domain/obs/AppLogHub.kt`, `LogLevel.kt`, `LogLine.kt`, `AppMetrics.kt`

Stubs (documented in the recipe, kept outside the repo in the temp dir):
- `android.util.Log` — object with `d/i/w/e` `(tag, msg)` and `(tag, msg, Throwable)` overloads that print.
- `VpnController` — `object VpnController` in package `cn.srv0.sshinjector.domain.usecase` with only the
  three members the DNS sources use, each mirroring the real body:
  `appLog(message, level)` and `appLogThrottled(message, windowMs, level, throttleKey)` forward to
  `AppLogHub` (where `AppMetrics` counts), `isFakeIp(ip)` delegates to `VpnNetwork.isFakeIp`.
  The real `VpnController` pulls in Android/Hilt/Room and the whole data plane.
- `DomainListManager` — `class DomainListManager` in package `cn.srv0.sshinjector.data.local` with only
  `fun matches(host: String): Boolean = false`. The real class is `@Singleton @Inject(Context, SettingsDataStore)`;
  `DnsInterceptor` only calls `domainListManager?.matches(name)` and the field stays null in these suites.
- `cn.srv0.sshinjector.R` — generated resource class, not source. A minimal `object R { object string { … } }`
  with the 13 string ids `DomainModels.kt` references; nothing in these suites renders labels.

Test:
- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsOnResponseTest.kt`
- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsResponseQueueTest.kt`

## Results

Compile: **success**, one invocation, exit 0, no warnings, **71** `.class` files
(one more than the earlier recipe's 70: `DnsInterceptor$CleanupTask` is a new nested class).
Run via `org.junit.runner.JUnitCore`:

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
| --- | --- | --- | --- | --- | --- | --- |
| `DnsOnResponseTest` | success | 24 | 0 | 0 | 0 | **PASS** (`OK (24 tests)`, JUnit time 0.186s) |
| `DnsResponseQueueTest` | success | 18 | 0 | 0 | 0 | **PASS** (`OK (18 tests)`, JUnit time 0.655s) |

- Test counts match the source: `@Test` annotations 24 and 18, executed 24 and 18.
- Stability: 3 consecutive runs of each suite, all green —
  `DnsOnResponseTest` 0.128s / 0.205s / 0.163s, `DnsResponseQueueTest` 0.628s / 0.642s / 0.572s
  (the latter has latch-based concurrency cases; all bounded waits completed).

## Failures

None. No first failure to report.

## Limitations

- Only the files listed above were compiled. `VpnController`, `DomainListManager`, `android.util.Log` and `R`
  are stubs, so this run says nothing about those classes' own behaviour; it verifies the DNS sources only.
- No Android runtime: `Log` prints to stdout, there is no device/emulator, no TUN and no real network.
- No Gradle means no ktlint/detekt/lint gates and no JaCoCo coverage; this is a compile-and-execute check only.
- Kotlin 2.4.20, coroutines 1.10.1, dnsjava 3.6.5 and JUnit 4.13.2 match the project's declared versions, but the
  exact dependency graph was not resolved by Gradle, so a mismatch elsewhere in the module would not be caught here.
- The new cleanup design is only implicitly exercised: both suites create many `DnsInterceptor` instances
  without calling `close()`, yet nothing runs the 30s task within a sub-second test, and the shared
  `dns-cleanup` scheduler is a daemon thread holding only a `WeakReference` per instance (so it neither
  blocks JVM exit nor strongly retains the instances). The scheduler's own cancel/self-removal semantics
  are covered by `DnsInterceptorSchedulerTest`, which is outside this stream's scope.
- Expected noise in the output, not failures: the `W/DnsInterceptor: REMOTE 假IP: 池耗尽, …` line comes from
  the `resetAllFakeIpsForTest()` hook (it shares `resetAllFakeIpsLocked()` with the exhaustion path), and the
  `E/DnsInterceptor: [7200] onDnsResponse 解析失败: end of input` stack trace is the malformed-packet case
  the suite asserts on.
- Concurrency coverage is bounded smoke evidence (daemon threads, bounded latches, 3 green runs), not a proof of
  absence of deadlocks.

## Verdict

- `DnsOnResponseTest` (24 tests): **PASS**.
- `DnsResponseQueueTest` (18 tests): **PASS**.
- Real bug found: **none** in `DnsInterceptor` / `DnsResponseQueue` / `DnsSystemResolver` / `DnsQueryPipeline` /
  `DnsFakeIp` / `DnsCache` / `DnsDiagnostics` by these suites, including the shared-cleanup-scheduler /
  weak-`CleanupTask` change (no regression observed).
