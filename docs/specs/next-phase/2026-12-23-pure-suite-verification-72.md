# Pure-JVM suite verification · stream L53 (`Socks5ConnectWindowTest`)

> 2026-12-23 resource-leak wave, READ-ONLY verification stream: no Gradle invocation, no
> source/test/script/CI/AGENTS.md edits (this file only), no git writes.
> Artifacts live outside the repo: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-L53`
> (`build-run.sh`, `logs/compile-stub.log`, `logs/compile-main.log`, `logs/compile-test.log`,
> `logs/run-junit-{1..5}.log`, `logs/run-verbose.log`).
> The sources are the **working tree at execution time**, HEAD `391efd8` (dirty: concurrent streams
> have uncommitted edits). Of the files this suite compiles, `Socks5Connection.kt`, `Socks5Relay.kt`,
> `SshIoDispatcher.kt`, the DNS family (`DnsInterceptor`/`DnsCache`/`DnsDiagnostics`/`DnsFakeIp`/
> `DnsQueryPipeline`/`DnsResponseQueue`/`DnsSystemResolver`), `testing/FakeTunnelChannel.kt`,
> `testing/Wait.kt` and `Socks5ConnectWindowTest.kt` are modified ` M`; `Socks5ProxyServer.kt`,
> `Socks5Handshake.kt`, `Socks5TargetConnector.kt` and the remaining support files are clean.
> Nothing was linked from `app/build` outputs.

## Toolchain

Everything was hand-assembled from the local Gradle cache
(`~/.gradle/caches/modules-2/files-2.1/` and the AGP transform cache) and the installed Android SDK;
no network access and no Gradle process:

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Code-under-test stdlib | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mocking | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` (inline mock maker) | 5.12.0 / 5.4.0 |
| Mocking backend | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| Runtime reflection | `org.jetbrains.kotlin:kotlin-reflect` (required by mockito-kotlin's reified `mock<T>()`) | 2.3.20 |
| Coroutines | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (project pin) | 1.10.1 |
| DNS wire format | `dnsjava:dnsjava` | 3.6.5 |
| Injection / AndroidX annotations | `javax.inject:javax.inject` / `androidx.annotation:annotation-jvm` | 1 / 1.9.1 |
| Android API stub | `platforms/android-37.0/android.jar` | compileSdk 37 |
| AndroidX AAR classes | 104 `classes.jar` extracted by the AGP transform cache (DataStore, Hilt annotation, …) | cached set |

Compiler-process classpath only (`java -cp`): `kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`,
`trove4j 1.0.20200330`, `org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`,
`kotlin-reflect 2.3.20`.

Compile flags mirror the app: `-jvm-target 17 -no-stdlib -no-reflect -opt-in=kotlin.RequiresOptIn`;
the test pass adds `-Xfriend-paths=<main-out>` (the suite reads `internal` members:
`Socks5ProxyServer.relayTrafficStats`, `RelayTrafficStats.connectingBytesRead`/`relayingReads`).

**Hand-written stubs (all outside the repo; no class under test is stubbed):**

| Stub | Why |
|---|---|
| `android.util.Log` (Java, compiled to `stub-out`, first on the classpath) | `android.jar` method bodies are `throw new RuntimeException("Stub!")` on the JVM; the executed paths really call `Log.d/w/e`. No-op implementation. |
| `cn.srv0.sshinjector.domain.usecase.VpnController` | The real class is the Hilt/Android orchestrator. The compiled closure only reaches the companion logging surface; the stub keeps the real `appLog`/`appLogThrottled` signatures as no-ops and implements `isFakeIp`/`fakeIpOrNull` exactly like the real companion (delegating to the real `VpnNetwork`). |
| `cn.srv0.sshinjector.R` | AGP-generated resource ids do not exist without Gradle; the 13 `R.string.*` names referenced by `DomainModels` are generated as `0` (used only as `@StringRes` arguments). |

Everything else is the repository source verbatim, including `DomainListManager`, `SettingsDataStore`,
`RemoteListFetcher` and the full `DnsInterceptor` family (they are compiled but not exercised by this
suite beyond construction and type references).

## Suite

| Test class | Production sources under test | Dependency surface |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.Socks5ConnectWindowTest` (1 case) | `Socks5ProxyServer.kt` + `Socks5Connection.kt` + `Socks5Handshake.kt` (the `Connecting`-window discipline: `suspendLocalRead()` on entering `Connecting`, `onTargetConnected` flipping to `Relaying` and resuming reads **before** the success reply), with `Socks5Relay.kt`/`Socks5TargetConnector.kt` | `testing/FakeTunnelChannel.kt` (gated `connect()`), `testing/Wait.kt` (`awaitUntil`), mockito-kotlin (`mock<SshChannelFactory>()`), coroutines `runBlocking`, real `DnsInterceptor()` + real `SshIoDispatcher()`, loopback sockets, JUnit4 |

The single case is named `uplink sent while the tunnel is still connecting is forwarded once ready`.
It is deterministic: the fake channel's `connect()` is pinned by a latch, so "still Connecting" is an
observable state; a second probe connection forces the single-threaded selector loop through at least
one full turn; all waits are bounded (10 s / 15 s / 5 s latches and `awaitUntil` deadlines, no sleeps).

## Results

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `Socks5ConnectWindowTest` | OK (all passes exit 0, zero diagnostics) | 1 | 0 | 0 | 0 | PASS — `OK (1 test)`, 6 runs |

- Stub pass: `javac` exit 0, 1 class. Main pass: 33 real production files + 2 Kotlin stubs,
  exit 0, 314 class files, empty log. Test pass: `FakeTunnelChannel.kt`, `Wait.kt`,
  `Socks5ConnectWindowTest.kt`, exit 0, 11 class files, empty log.
- Test count from `grep @Test` = **1**, equal to the JUnit executed count; the file has no `@Ignore`
  and no `Assume.`.
- Six independent runs, all `OK (1 test)`: 1.148 s / 1.659 s / 1.669 s / 0.851 s / 0.781 s, plus one
  `-verbose:class` run (1.257 s). No flake observed.
- `-verbose:class` origin check: `Socks5ProxyServer`, `Socks5Connection` and `Socks5RelayKt` load from
  the freshly compiled `main-out`; `Socks5ConnectWindowTest` and `FakeTunnelChannel` from `test-out`;
  `android.util.Log` from `stub-out` (not `android.jar`).
- Each run prints the harmless JVM line `Sharing is only supported for boot loader classes because
  bootstrap classpath has been appended` (Mockito inline mock maker self-attaching on JDK 17), no failure.

## Failures

None. 1 test, 0 failures, 0 errors, 0 skipped, so there is no "first failure" to record.

## Limitations

- **JVM, not Android**: macOS JDK 17.0.20.1, no Robolectric, no device. `android.jar` is the API-37
  compile stub; `android.util.Log` is the only framework class replaced at runtime. Real Android
  socket/selector behaviour is only approximated by the JVM's loopback NIO implementation.
- **`VpnController` is a stub**: its logging/throttling/session bookkeeping is not exercised. The
  suite only needs the static log sink (and `isFakeIp`, which delegates to real `VpnNetwork`).
- **`R` is generated**: resource identity/values are not verified; it only satisfies `@StringRes`
  arguments in `DomainModels`.
- **The classpath is a cache superset, not a Gradle-resolved graph**: exact versions are pinned first
  for the artifacts that matter (stdlib 2.4.20, coroutines 1.10.1, dnsjava 3.6.5, JUnit, Mockito),
  then 104 AAR `classes.jar` from the transform cache are appended for AndroidX/Hilt types.
  `kotlin-reflect` is 2.3.20 (the only cached version), used solely by mockito-kotlin's `mock<T>()`.
- **One test only**: this proves the `Connecting`-window invariant on this machine, not the whole
  ~950-test suite; no coverage, mutation testing, ktlint/detekt/lint gates, or JUnit XML reports.
- **Concurrency test**: it relies on real threads, a real selector and bounded latches; it is stable
  in six runs here, but a heavily loaded CI runner could still change the timing. The waits are all
  bounded by design, so a slow machine fails with an assertion rather than hanging.
- **Working-tree snapshot**: concurrent streams are editing the tree; results describe the exact
  files compiled at this moment (HEAD `391efd8` + uncommitted changes).

## Verdict

- `Socks5ConnectWindowTest`: **PASS (1/1)**, six runs green, no skipped tests.
- **No real bug found**: the current `Socks5Connection`/`Socks5Handshake`/`Socks5ProxyServer` code
  keeps the `Connecting`-window discipline (no uplink read into the connection buffer while
  connecting; bytes are forwarded after the tunnel is ready; at least one relaying read) under the
  suite's assertions.
