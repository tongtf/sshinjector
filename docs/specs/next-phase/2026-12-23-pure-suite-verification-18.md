# Pure suite verification 18: Socks5HandshakeTest + Socks5TargetConnectorRejectTest

Stream 253 (security/performance wave, slot of stream 251), read-only verification stream.
Date: 2026-12-23. Workspace: `/Users/tongtengfei/workspace/sshinjector`.

## Toolchain

Hand-assembled from the local Gradle cache; no Gradle, no `gradlew`, no network:

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17.0.20.1 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable-2.4.20.jar` (run as `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) |
| Compiler runtime deps | `kotlin-stdlib-2.4.20.jar`, `kotlin-script-runtime-2.4.20.jar`, `kotlin-reflect-2.3.20.jar`, `kotlinx-coroutines-core-jvm-1.10.1.jar`, `trove4j-1.0.20200330.jar`, `annotations-23.0.0.jar` |
| Kotlin stdlib (target) | `kotlin-stdlib-2.4.20.jar` |
| Coroutines | `kotlinx-coroutines-core-jvm-1.10.1.jar` (the version `app/build.gradle.kts` declares) |
| Test framework | `junit-4.13.2.jar` + `hamcrest-core-1.3.jar` |
| Mocking | `mockito-kotlin-5.4.0.jar`, `mockito-core-5.12.0.jar`, `byte-buddy-1.14.15.jar`, `byte-buddy-agent-1.14.15.jar`, `objenesis-3.3.jar` |
| Injection annotations | `javax.inject-1.jar` (`@Inject`/`@Singleton` on `SshIoDispatcher`) |
| Kotlin reflection (runtime) | `kotlin-reflect-2.3.20.jar` (required by mockito-kotlin's `mock<T>()`, see below) |

Two gaps were hit and closed while assembling it:

1. The first compiler launch (embeddable compiler + stdlib + script-runtime) died with
   `java.lang.NoClassDefFoundError: kotlinx/coroutines/CoroutineScope` thrown from
   `org.jetbrains.kotlin.com.intellij.core.CoreApplicationEnvironment.createApplication`.
   Adding the cached `kotlinx-coroutines-core-jvm` jar to the **compiler's own** classpath fixed it.
2. The first JUnit run failed every test in `setUp` with
   `kotlin.jvm.KotlinReflectionNotSupportedError: Kotlin reflection implementation is not found at runtime`
   (`ClassReference.isValue` ← mockito-kotlin `mock<SocketChannel>()`). Adding the cached
   `kotlin-reflect-2.3.20.jar` to the **runtime** classpath fixed it. (That run printed the
   misleading `Tests run: 42, Failures: 78` because each test also failed its `@After`
   `tearDown` after the `@Before` failure.)

After those two additions nothing was missing.

All compilation output and scratch files live outside the repo in
`/private/var/folders/mj/.../T/opencode/socks5-verify-18/`; the repository was not modified.

## Suites

Both suites are real, unmodified test sources:

- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/Socks5HandshakeTest.kt`
- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/Socks5TargetConnectorRejectTest.kt`

Real production sources compiled with them:

- `domain/vpn/Socks5Connection.kt`, `Socks5Handshake.kt`, `Socks5Relay.kt`, `Socks5TargetConnector.kt`
- `domain/vpn/SshIoDispatcher.kt`, `TunnelChannel.kt`, `BackpressureGate.kt`, `VpnNetwork.kt`
- `domain/vpn/tunnel/TunnelConfig.kt`, `TunnelPlugin.kt` (`TargetEof`)
- `domain/obs/LogLevel.kt`, `LogLine.kt`, `AppLogHub.kt`, `AppMetrics.kt`
- `domain/model/DomainModels.kt` (`ServerConfig`)
- test support: `app/src/test/java/cn/srv0/sshinjector/testing/FakeTunnelChannel.kt`, `Wait.kt`

Stubs (all minimal, kept in the temp dir, never in the repo):

| Stub | Why |
| --- | --- |
| `android.util.Log` (no-op object returning 0) | Android framework class. Equivalent to AGP unit tests' mockable `android.jar` with `returnDefaultValues = true` (which this project sets in `app/build.gradle.kts`). |
| `androidx.annotation.StringRes` | Annotation referenced by `DomainModels.kt`; no runtime effect. |
| `cn.srv0.sshinjector.R` (13 `R.string.*` ids) | `DomainModels.kt` references `HealthStep`/`ConnectStage` label resources. Values are irrelevant to these suites. |
| `cn.srv0.sshinjector.domain.usecase.VpnController` | The real class is the Android/Hilt singleton (Context, VpnService, Room, TunnelManager...). Only the two static logging-sink members used by the Socks5 data plane are provided, with the exact production signatures and bodies, delegating to the real `AppLogHub` (so throttling behaviour is faithful). |
| `IS_DEBUG_SOCKS5` one-liner | The real declaration lives at the top of `Socks5ProxyServer.kt`; that file's constructor depends on `DnsInterceptor` (the whole VPN stack), so it is excluded from this reduced compile set. The stub is the same expression: `Log.isLoggable("Socks5Proxy", Log.DEBUG)`. |

Compile command (essence):

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17 java \
  -cp kotlin-compiler-embeddable-2.4.20.jar:kotlin-stdlib-2.4.20.jar:kotlin-script-runtime-2.4.20.jar:kotlin-reflect-2.3.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:trove4j-1.0.20200330.jar:annotations-23.0.0.jar \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -jvm-target 17 \
  -classpath <runtime CP below> -d <tmp>/out <sources above>
```

Run command (essence):

```bash
java -cp <tmp>/out:<runtime CP> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.domain.vpn.Socks5HandshakeTest \
  cn.srv0.sshinjector.domain.vpn.Socks5TargetConnectorRejectTest
```

## Results

| Suite | Compile | Tests | Failures | Errors | Skipped | JUnit time | Result |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `Socks5HandshakeTest` | success (shared invocation) | 36 | 0 | 0 | 0 | 1.285 s | PASS (`OK (36 tests)`) |
| `Socks5TargetConnectorRejectTest` | success (shared invocation) | 6 | 0 | 0 | 0 | 1.494 s | PASS (`OK (6 tests)`) |
| both together | exit 0, no warnings, 62 classes emitted | 42 | 0 | 0 | 0 | 1.574 s | PASS (`OK (42 tests)`) |

Test counts match the source (`@Test` occurrences: 36 + 6 = 42).

## Failures

None in the final configuration. The only failure ever observed was the toolchain gap described
above, in its exact form:

```
kotlin.jvm.KotlinReflectionNotSupportedError: Kotlin reflection implementation is not found at runtime. Make sure you have kotlin-reflect.jar in the classpath
    at kotlin.jvm.internal.ClassReference.error(ClassReference.kt:89)
    at kotlin.jvm.internal.ClassReference.isValue(ClassReference.kt:87)
    at cn.srv0.sshinjector.domain.vpn.Socks5HandshakeTest.setUp(Socks5HandshakeTest.kt:549)
```

(The `:549` line is from mockito-kotlin's inlined `mock` lambda, not from the 518-line test file.)
It disappeared once `kotlin-reflect` was on the runtime classpath.

## Limitations

- Single run on one machine (macOS/darwin, Apple Silicon, JDK 17); no repetition or stress run.
- The two suites are deterministic by design (Mockito fakes, bounded latches), but the
  `Socks5TargetConnectorRejectTest` asynchronous paths rely on 10 s bounded waits; here they
  completed in ~1.5 s.
- The hand-assembled toolchain may differ subtly from the Gradle build's exact compiler flags
  (e.g. warning suppression, `jvm-default` options), though both use Kotlin 2.4.20 and JDK 17.
- `android.util.Log` is a no-op stub, so log output produced by the Socks5 code is not observable
  in this run (the tests do not assert on it).
- The `VpnController` stub covers only the static log sink; any other companion member of the
  real class is out of scope here. This is a compile/run harness property, not a behaviour change
  for the code under test: the Socks5 sources only touch those two members.
- `Socks5ProxyServer.kt` (and therefore `DnsInterceptor`) is not part of the reduced compile set;
  the suites do not need it.

## Verdict

- `Socks5HandshakeTest`: **PASS** (36/36).
- `Socks5TargetConnectorRejectTest`: **PASS** (6/6).
- Real bug found: **none** in the Socks5 production sources covered by these suites.
