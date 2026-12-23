# Pure-JVM suite verification · stream 256 (UdpRelayTest / Icmpv6ResponderTest / ConnectivityProberTest)

> 2026-12-23 security/performance wave, read-only verification stream: no Gradle invocation, no changes to
> sources/tests/scripts/CI or other docs (this file only), no git writes.
> All build products live outside the repo:
> `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-verify`.
> Sources were compiled fresh from the working tree (which is dirty because other streams edit concurrently);
> nothing was reused from `app/build` outputs.

## Toolchain

Everything was hand-assembled from the local Gradle cache
(`~/.gradle/caches/modules-2/files-2.1/`); no network access and no Gradle process:

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Code under test stdlib | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` / `net.bytebuddy:byte-buddy` / `org.objenesis:objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| Coroutines | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| DNS | `dnsjava:dnsjava` | 3.6.5 |
| Injection/Hilt annotations | `javax.inject:javax.inject` / Hilt+`dagger` AARs | 1 / 2.60.1 |
| Android API stub | `android-37.0/android.jar` (`/opt/homebrew/share/android-commandlinetools/platforms/`) | compileSdk 37 |

The **compiler process's own** classpath (`java -cp`) additionally needs `kotlin-script-runtime 2.4.20`,
`trove4j`, `kotlin-reflect 2.3.20`, `kotlinx-coroutines-core-jvm 1.10.1` and `org.jetbrains:annotations 13.0`:
without coroutines the compiler dies with `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`, and
without the annotations jar code generation dies with `NoClassDefFoundError: org/jetbrains/annotations/NotNull`.

Compile flags mirror the app's JVM target 17: `-jvm-target 17 -no-stdlib -no-reflect` (the stdlib is passed
explicitly via `-classpath`). The compile/runtime classpath has 463 entries: every cached jar plus
`classes.jar` extracted from the 102 cached AARs, with `kotlin-stdlib 2.4.20` and coroutines `1.10.1` ordered
first so those versions win over older cached copies. `android.jar` is only needed where a framework type is
referenced (`android.content.Context` in the real `DomainListManager`/`SettingsDataStore`; the `Icmpv6Responder`
compile needs none because the `Log` stub covers its only Android import), and the `Log` stub always precedes it
on the classpath. Invocation shape:

```
java -cp <compiler-cp> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -no-reflect -jvm-target 17 \
  -cp <stub-classes>:<cached deps>:<android.jar> -d <out> <sources...>
java -cp <out>:<stub-classes>:<cached deps>:<android.jar> org.junit.runner.JUnitCore <test class>
```

## Suites

| Test class | Production sources compiled from the repo | Dependency surface |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.Icmpv6ResponderTest` (5 cases) | 4 files: `Icmpv6Responder.kt`, `TunSink.kt`, `VpnNetwork.kt`, `ChecksumCalculator.kt` | `testing/FakeTunSink.kt`, JUnit |
| `cn.srv0.sshinjector.domain.vpn.UdpRelayTest` (4 cases) | 23 files: `UdpRelay.kt`; the `DnsInterceptor` family (`DnsInterceptor`, `DnsCache`, `DnsDiagnostics`, `DnsFakeIp`, `DnsQueryPipeline`, `DnsResponseQueue`, `DnsSystemResolver`, `DnsTransportPolicy`); `LruStringMap`, `GfwListMatcher`, `DomainSuffixSet`, `AdBlocker`, `StageCounters`, `StageHealthEvaluator`, `PacketWriter`, `ChecksumCalculator`, `VpnNetwork`, `LogLevel`, `DomainModels`, `DomainListManager`, `SettingsDataStore`, `RemoteListFetcher` | dnsjava, coroutines, javax.inject, JUnit |
| `cn.srv0.sshinjector.domain.vpn.ConnectivityProberTest` (18 cases) | 34 files: `ConnectivityProber.kt`, `TunnelChannel.kt` (`SshChannelFactory`, `TargetEof`), `SshIoDispatcher.kt`, `DomainModels.kt`, `LogLevel.kt`, `ResourceProfile.kt`, `ResourceLimits.kt`, `ConnectionBudget.kt`, `BackpressureGate.kt`, `tunnel/TunnelPlugin.kt`, `tunnel/TunnelConfig.kt`, the 8-file `DnsInterceptor` family, `Socks5ProxyServer`/`Socks5Connection`/`Socks5Handshake`/`Socks5Relay`/`Socks5TargetConnector`, `VpnNetwork.kt`, `DomainListManager.kt`, `SettingsDataStore.kt`, `RemoteListFetcher.kt` | `testing/FakeTunnelChannel.kt`, `testing/Wait.kt`, mockito-kotlin, coroutines, JUnit |

Stubs used (all outside the classes under test):

- **`android.util.Log`** (explicitly allowed): a desktop implementation of
  `v/d/i/w/e/wtf/isLoggable/getStackTraceString`; the framework's `android.jar` methods are
  `throw new RuntimeException("Stub!")` on the JVM. Placed first on the classpath so it shadows the framework class.
- **`cn.srv0.sshinjector.domain.usecase.VpnController`**: the real class is a Hilt singleton over the whole
  application graph (Context, Room, DataStore, `TunnelManager`, `PacketProcessor`…). The three suites only reach
  it through static logging plus the pure `isFakeIp` predicate, so a minimal stub keeps the real companion
  signatures (`appLog`, `appLogThrottled` as no-ops) and delegates `isFakeIp` to the real `VpnNetwork`.
- **`cn.srv0.sshinjector.R`**: AGP-generated resource IDs do not exist without Gradle; the 13 `R.string.*`
  names referenced by `DomainModels` (`HealthStep`/`ConnectStage` labels) are generated as placeholder `0` values.
- No other stubs. `DomainListManager`, `SettingsDataStore` and `RemoteListFetcher` are the real sources
  (compiled against `android.jar`) in the final runs.

## Results table

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `Icmpv6ResponderTest` | OK | 5 | 0 | 0 | 0 | PASS (`OK (5 tests)`, 0.009 s) |
| `UdpRelayTest` | OK | 4 | 0 | 0 | 0 | PASS (`OK (4 tests)`, 0.089 s) |
| `ConnectivityProberTest` | OK | 18 | 0 | 0 | 0 | PASS (`OK (18 tests)`, 4.683 s) |
| **Total** | OK | **27** | 0 | 0 | 0 | PASS |

Case counts match the `@Test` annotations exactly (5 / 4 / 18); none of the three files contains `@Ignore`
or `Assume`, so nothing was silently skipped. `ConnectivityProberTest` was additionally green in an earlier
variant that stubbed `DomainListManager` (18 tests, 2.166 s), so its loopback-socket/timing behavior is stable
across runs, not a one-off.

## Failures

None. All three suites finished with 0 failures, 0 errors and 0 skipped tests, so there is no "first failure"
to report.

## Limitations

- **JVM behavior only**, not an Android runtime: JDK 17.0.20.1 on macOS. `android.jar` is only the API 37
  compile stub; any Android class touched at runtime beyond the `Log` stub would surface as a `Stub!` exception
  (none did).
- **`VpnController` is stubbed**, so its real behavior (log throttling, network-switch window, session
  bookkeeping) is not exercised here. It is a transitive Hilt singleton for these suites, never the subject.
- **`R` is generated**, so resource identity/values are not verified.
- The classpath is a **cache superset**, not the exact Gradle-resolved configuration; version selection is by
  classpath ordering, not by dependency resolution. No test showed version-sensitive behavior.
- **`ConnectivityProberTest` uses real loopback sockets and background threads** (bounded waits by design);
  it is inherently timing-sensitive under machine load even though it passed every run here.
- Hilt/KSP generated code is absent (these sources do not reference any of it), and Gradle-specific semantics
  (AGP test runner, `returnDefaultValues`, JaCoCo, Compose plugin, resource processing) are not reproduced;
  tests were executed directly through `org.junit.runner.JUnitCore`.

## Verdict

- `UdpRelayTest`: **PASS**
- `Icmpv6ResponderTest`: **PASS**
- `ConnectivityProberTest`: **PASS**

No real bug was found in the production code covered by these three suites.
