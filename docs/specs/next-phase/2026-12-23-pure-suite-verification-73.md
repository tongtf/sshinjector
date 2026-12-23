# Pure suite verification 73 — `DnsInterceptorTest`

Stream L54 of the resource-leak wave (read-only verification). Date: 2026-12-23.

Scope: compile and run `app/src/test/java/cn/srv0/sshinjector/DnsInterceptorTest.kt`
against the real DNS production sources, without Gradle.

## Toolchain

Everything came from the local Gradle cache; no Gradle, no network, no repo writes
(all output went to `$TMPDIR/opencode/L54-verify`).

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17.0.20.1 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable:2.4.20` (invoked as `K2JVMCompiler`, JVM backend, `-jvm-target 17`) |
| Kotlin stdlib | `kotlin-stdlib:2.4.20` |
| Coroutines | `kotlinx-coroutines-core-jvm:1.10.1` (the suite uses `runBlocking` / `withTimeout`; `coroutines-test` is not required and was not put on this run's classpath) |
| Test framework | `junit:4.13.2` + `hamcrest-core:1.3` |
| DNS library | `dnsjava:dnsjava:3.6.5` + transitive `org.slf4j:slf4j-api:2.0.17` (no provider → NOP logger, but the jar is required or `org.xbill.DNS.Name` fails to initialize) |
| Annotations / DI | `androidx.annotation:annotation-jvm:1.9.1`, `javax.inject:javax.inject:1` |
| Compiler runtime extras | `kotlinx-coroutines-core-jvm:1.10.1`, `org.jetbrains:annotations:23.0.0` (needed on the embedded compiler's own classpath) |

## Suite

All sources were compiled in one `kotlinc` invocation (same module, so `internal`
members and the `*ForTest()` hooks are visible, exactly as in the app module).

Production (real):
- `domain/vpn/DnsInterceptor.kt`, `DnsResponseQueue.kt`, `DnsSystemResolver.kt`,
  `DnsQueryPipeline.kt`, `DnsFakeIp.kt`, `DnsCache.kt`, `DnsDiagnostics.kt`
- `domain/vpn/LruStringMap.kt` (map storage), `AdBlocker.kt` + `GfwListMatcher.kt`
  (the suite injects a matcher), `StageCounters.kt` + `StageHealthEvaluator.kt`
  (`sendErrorResponse` counts via `StageCounters.onDnsError()`), `VpnNetwork.kt`
  (`TUN_IP` and the fake-IP predicate)
- `domain/model/DomainModels.kt` (`HealthStep`, key type of `StageHealthEvaluator`)
- `domain/obs/AppLogHub.kt`, `LogLevel.kt`, `LogLine.kt`, `AppMetrics.kt`

Stubs (documented, kept outside the repo in the temp dir):
- `android.util.Log` — object with `d/i/w/e` `(tag, msg)` and `(tag, msg, Throwable)`
  overloads that print.
- `VpnController` — `object VpnController` in package `cn.srv0.sshinjector.domain.usecase`
  with only the three companion members the DNS sources use, each mirroring the real body:
  `appLog(message, level)` / `appLogThrottled(message, windowMs, level, throttleKey)`
  forward to `AppLogHub` (where `AppMetrics` counts), `isFakeIp(ip)` delegates to
  `VpnNetwork.isFakeIp`. The real class pulls in Android/Hilt/Room and the data plane.
- `DomainListManager` — `class DomainListManager` in `cn.srv0.sshinjector.data.local`
  with only `fun matches(host: String): Boolean = false`. The real class is
  `@Singleton @Inject(Context, SettingsDataStore)`; `DnsInterceptor` only calls
  `domainListManager?.matches(name)` and the field stays null here.
- `cn.srv0.sshinjector.R` — generated resource class, not source. Minimal
  `object R { object string { … } }` with the 13 ids `DomainModels.kt` references;
  nothing in this suite renders labels.

Test:
- `app/src/test/java/cn/srv0/sshinjector/DnsInterceptorTest.kt`

## Results

Compile: **success**, one invocation, exit 0, no warnings, 67 `.class` files.
Run via `org.junit.runner.JUnitCore cn.srv0.sshinjector.DnsInterceptorTest`:

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
| --- | --- | --- | --- | --- | --- | --- |
| `DnsInterceptorTest` | success | 27 | 0 | 0 | 0 | **PASS** (`OK (27 tests)`, JUnit time 0.293s) |

- Test count matches the source: 27 `@Test` annotations, 27 executed.
- Stability: 3 consecutive runs, all `OK (27 tests)` (0.293s / 0.421s / 0.469s).
  The 32-thread `concurrentAllocDoesNotIssueDuplicateFakeIp` case uses daemon threads
  and bounded 30s latches; all completed well inside the bounds.

## Failures

None. No first failure to report.

## Limitations

- Only the files listed above were compiled. `VpnController`, `DomainListManager`,
  `android.util.Log` and `R` are stubs, so this run says nothing about those classes'
  own behaviour; it verifies the DNS sources only.
- No Android runtime: `Log` prints to stdout, there is no device/emulator, no TUN and
  no real network. Socket-based paths (`sendDnsOverProtectedSocket`, `resolveLocally`
  with a real upstream) are only exercised up to their guards; the suite's
  `resolveLocally` case asserts the TUN-IP upstream is rejected before any socket is built.
- No Gradle means no ktlint/detekt/lint gates and no JaCoCo coverage; this is a
  compile-and-execute check only.
- Kotlin 2.4.20, coroutines 1.10.1, dnsjava 3.6.5 and JUnit 4.13.2 match the project's
  declared versions, but the exact dependency graph was not resolved by Gradle, so a
  mismatch elsewhere in the module would not be caught here.
- The suite shares process-level state by design (`dnsSessionGeneration`, the
  companion-level `pendingResponses` channel, `AppMetrics`), so results depend on the
  runner's test order as in the real build; 3 green runs cover the observed orders but
  are not an exhaustive proof.
- The `W/DnsInterceptor: REMOTE 假IP: 池耗尽, 已重建全部假 IP 映射` lines come from the
  `resetAllFakeIpsForTest()` / exhaustion hooks (they share `resetAllFakeIpsLocked()`),
  not from real exhaustion; the `E/…processDnsQuery failed: end of input` line is the
  malformed-packet case the suite asserts on.
- Concurrency coverage is bounded smoke evidence (daemon threads, bounded latches,
  3 green runs), not a proof of absence of deadlocks.

## Verdict

- `DnsInterceptorTest` (27 tests): **PASS**.
- Real bug found: **none** in `DnsInterceptor` / `DnsResponseQueue` / `DnsSystemResolver` /
  `DnsQueryPipeline` / `DnsFakeIp` / `DnsCache` / `DnsDiagnostics` by this suite.
