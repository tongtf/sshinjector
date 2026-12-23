# Pure JVM suite verification · stream 217

> 2026-12-23 security/performance wave, READ-ONLY verification stream (filling the slot freed by
> stream 214): no Gradle, no source/test/script/CI/AGENTS.md edits, no git writes. The only file
> written is this report.
> Artifacts live outside the repo:
> `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-verify`.

## Toolchain

No Gradle was started and nothing was downloaded. Every artifact below came from the local Gradle
cache (`~/.gradle/caches/modules-2/files-2.1/`) or the installed Android SDK.

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Stdlib | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Coroutines | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 (same as `app/build.gradle.kts`) |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mocking | `org.mockito:mockito-core` (inline mock maker, Mockito 5 default) + `org.mockito.kotlin:mockito-kotlin` | 5.12.0 / 5.4.0 |
| Mocking backend | `net.bytebuddy:byte-buddy` / `byte-buddy-agent` / `org.objenesis:objenesis` | 1.14.15 / 1.14.15 / 3.3 |
| Injection annotations | `javax.inject:javax.inject` | 1 |
| Android annotations | `androidx.annotation:annotation-jvm` | 1.9.1 |
| Android SDK stubs | `platforms/android-37.0/android.jar` (`sdk.dir` from `local.properties`) | compileSdk 37 |

Compiler-process-only jars (on the `java -cp` of the compiler, never on the code under test's
classpath, so they cannot mask a problem in the code): `kotlinx-coroutines-core-jvm 1.10.1` and
`org.jetbrains:annotations 23.0.0`. The annotations jar is required by the compiler's own
classloader for nullability-annotation codegen; without it every function returning a reference
type crashes with `NoClassDefFoundError: org/jetbrains/annotations/NotNull`.

Compile flags aligned with `app/build.gradle.kts`: `-jvm-target 17`, `-no-stdlib -no-reflect`,
stdlib supplied explicitly via `-classpath`.

## Suites

Each suite was compiled together with its real production sources in one module (required because
the subjects are `internal`), then run with `org.junit.runner.JUnitCore`.

| Suite | Sources under test | Support sources | Dependency surface |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.component.ByteSizeTextTest` | `ui/component/ByteSizeText.kt` (`formatBytes` / `formatMemorySize`) | — | JDK + JUnit |
| `cn.srv0.sshinjector.domain.vpn.PhysicalNetworkSnapshotMapperTest` | `domain/vpn/PhysicalNetworkSnapshotMapper.kt` (`NetworkFacts.toSnapshot`, `physicalNetworkSnapshot`) | `domain/vpn/PhysicalNetworkSelector.kt` (`PhysicalNetworkSnapshot`) | android.jar (`NetworkCapabilities`) + Mockito + JUnit |
| `cn.srv0.sshinjector.domain.vpn.TargetEofClassificationTest` | `domain/vpn/Socks5Connection.kt` (`classifyTargetEof`, `Socks5Connection`, `SocksState`) | `Socks5Handshake.kt`, `Socks5Relay.kt`, `Socks5TargetConnector.kt`, `SshIoDispatcher.kt`, `BackpressureGate.kt`, `TunnelChannel.kt`, `VpnNetwork.kt`, `tunnel/TunnelPlugin.kt` (`TargetEof`), `tunnel/TunnelConfig.kt`, `domain/model/DomainModels.kt`, `domain/obs/LogLevel.kt` | android.jar (`Log`) + coroutines + javax.inject + Mockito + JUnit |

File counts: 2 (A), 3 (B), 16 (C: 12 real main sources + 1 test + 3 stubs). All three compiles:
**exit 0, 0 errors, 0 warnings**, 54 class files in total.

### Stubs (suite C only)

| Stub | Why | Fidelity |
|---|---|---|
| `cn.srv0.sshinjector.R` | AGP-generated resource class; `DomainModels.kt` references 13 `R.string.*` constants | Only those 13 constants; values irrelevant (used as `@StringRes` arguments) |
| `cn.srv0.sshinjector.domain.usecase.VpnController` | Real class is an Android/Hilt orchestrator; the compiled sources only reference its static logging facade | `appLog` / `appLogThrottled` with the real companion signatures. These paths are never invoked by the suites (they live in `handleRead` / handshake / relay code) |
| `cn.srv0.sshinjector.domain.vpn.IS_DEBUG_SOCKS5` | Real definition is `Log.isLoggable(...)` in `Socks5ProxyServer.kt`, which is outside the closure (it pulls the whole proxy-server cluster) | `false` = exactly what `Log.isLoggable` returns in a JVM unit test; debug-log gate only |

Everything else is compiled from the repository verbatim.

## Results table

| Suite | Compile | Tests | Failures | Errors | Skipped | Result | Time |
|---|---|---|---|---|---|---|---|
| `ByteSizeTextTest` | OK | 4 | 0 | 0 | 0 | PASS | 0.015s |
| `PhysicalNetworkSnapshotMapperTest` | OK | 16 | 0 | 0 | 0 | PASS | 0.398s |
| `TargetEofClassificationTest` | OK | 4 | 0 | 0 | 0 | PASS | 0.431s |

Test counts were also checked against the `@Test` annotations (4 + 16 + 4 = 24) and match what
JUnit executed; no `@Ignore`, no dynamic filtering. Each suite was re-run three additional times
after the first run: all green every time (12 runs total, 24 tests each time).

## Failures

None. All three suites report `OK (N tests)` with 0 failures, 0 errors and 0 skipped, so there is
no "first failure" to record.

## Limitations

- **No Gradle**: no KSP/Hilt/Room code generation, no resource compilation, no JUnit XML reports,
  no test filtering, and none of the quality gates (ktlint/detekt/lint/coverage/mutation) ran.
  This verifies 3 suites (24 tests), not the rest of the ~950-test suite.
- **android.jar is the real API-37 stub jar**, not AGP's mockable jar (none is cached on this
  machine). This is safe here: `NetworkCapabilities` is mocked by Mockito's inline mock maker, so
  no `Stub!` method body executes (its static initializer was inspected with `javap` and only
  assigns `CREATOR = null`), and `android.util.Log` is never invoked by these suites.
- **`VpnController` is a stub** (documented above). It only replaces the logging facade; the
  classification logic under test (`classifyTargetEof`) is the real source, unchanged.
- **`IS_DEBUG_SOCKS5` is stubbed to `false`** (documented above); it only gates debug logging in
  code paths these suites never execute.
- **Working-tree state**: verified the current on-disk tree (HEAD `391efd8` plus uncommitted
  changes from concurrent streams - 230 dirty files at run time). Notably
  `PhysicalNetworkSnapshotMapper.kt` and its test have uncommitted edits (the defensive
  `dnsServers.toList()` copy and the extended test), and those exact versions were what this run
  compiled. Results may not match a different checkout.
- **JVM, not Android**: runs on macOS JDK 17. No Robolectric, no instrumentation, no device.
- **No mutation testing**: green means the suites do not fail, not that their assertions are
  maximally sensitive (they are golden-table/truth-table style, so the risk is low).

## Verdict

- `ByteSizeTextTest`: **PASS** (4/4)
- `PhysicalNetworkSnapshotMapperTest`: **PASS** (16/16)
- `TargetEofClassificationTest`: **PASS** (4/4)

Total **24/24 PASS**. No real bug found.
