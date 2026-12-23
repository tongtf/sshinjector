# Pure suite verification 51: VpnNetworkMonitorStateTest

Stream L14 (resource-leak wave, read-only verification stream).
Date: 2026-12-23. Workspace: `/Users/tongtengfei/workspace/sshinjector`.

## Toolchain

Hand-assembled from the local Gradle cache, no Gradle invoked:

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable-2.4.20.jar` (run as `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) |
| Compiler runtime deps | `kotlin-stdlib-2.4.20.jar`, `kotlin-script-runtime-2.4.20.jar`, `kotlin-daemon-embeddable-2.4.20.jar`, `kotlinx-coroutines-core-jvm-1.10.1.jar`, `trove4j-1.0.20200330.jar`, `annotations-13.0.jar` |
| Kotlin stdlib (target) | `kotlin-stdlib-2.4.20.jar` |
| Coroutines | `kotlinx-coroutines-core-jvm-1.10.1.jar` |
| Test framework | `junit-4.13.2.jar` + `hamcrest-core-1.3.jar` |
| Mocking | `mockito-core-5.12.0.jar`, `mockito-kotlin-5.4.0.jar`, `byte-buddy-1.14.15.jar`, `byte-buddy-agent-1.14.15.jar` (runtime only), `objenesis-3.3.jar` |
| AndroidX annotation | `annotation-jvm-1.9.1.jar` (real jar: `@VisibleForTesting`, `@StringRes`) |
| Generated `R` class | `app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar` (real generated artifact, needed by `DomainModels.kt`) |

`-jvm-target 17` is required (mockito-kotlin is JVM 11 bytecode; the compiler default 1.8 fails to
inline it).

Compilation output went to a temp directory outside the repo
(`/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/l14-verify/classes`);
the repository was not modified. `android.net.Network.networkHandle` was checked against
`platforms/android-37.0/android.jar` with `javap` (public `getNetworkHandle()`), so the stub
accessor mirrors the real API shape.

## Suite

- `app/src/test/java/cn/srv0/sshinjector/vpn/VpnNetworkMonitorStateTest.kt` (9 `@Test` methods)
- Real production sources compiled together (no copies):
  - `vpn/VpnNetworkMonitor.kt` (class under test)
  - `domain/vpn/NetworkReconnectPolicy.kt`, `domain/vpn/NetworkSwitchDecider.kt` (decision core)
  - `domain/vpn/PhysicalNetworkSelector.kt`, `domain/vpn/PhysicalNetworkSnapshotMapper.kt`
  - `domain/obs/AppLogHub.kt`, `AppMetrics.kt`, `LogLevel.kt`, `LogLine.kt` (log/metrics hubs reset by the test)
  - `domain/model/DomainModels.kt` (`VpnState`, `ConnectionStats`, `HealthStep`, ...)

Minimal stubs (only for Android/app classes that cannot run on a plain JVM):

| Stub | Why |
| --- | --- |
| `android.content.Context` | one generic `getSystemService(Class<T>)`; the test supplies a Mockito mock |
| `android.net.ConnectivityManager` (+ nested `NetworkCallback`) | `activeNetwork` / `allNetworks` / `getNetworkCapabilities` / register / unregister; production subclasses `NetworkCallback` |
| `android.net.Network` | `networkHandle` accessor only |
| `android.net.NetworkCapabilities` | `hasCapability` / `hasTransport` + the five constants used (same numeric values as the platform) |
| `android.net.NetworkRequest` | `Builder` chain only (reached by `defaultNetworkRequest()`, never in this test) |
| `android.util.Log` | static `d` / `e` no-ops |
| `cn.srv0.sshinjector.domain.usecase.VpnController` | `open class` with `isVpnRunning()` (mocked by the test) + companion `appLog` / `appLogThrottled` forwarders and the 20s network-switch window mirroring the real companion; the real class pulls in Hilt/Room/VpnService |

Compile command (essence):

```bash
java -cp kotlin-compiler-embeddable-2.4.20.jar:kotlin-stdlib-2.4.20.jar:kotlin-script-runtime-2.4.20.jar:\
kotlin-daemon-embeddable-2.4.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:trove4j-1.0.20200330.jar:annotations-13.0.jar \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 \
  -classpath kotlin-stdlib-2.4.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:junit-4.13.2.jar:\
hamcrest-core-1.3.jar:mockito-core-5.12.0.jar:mockito-kotlin-5.4.0.jar:byte-buddy-1.14.15.jar:\
objenesis-3.3.jar:annotation-jvm-1.9.1.jar:R.jar \
  -d <tmp>/classes <9 main sources> VpnNetworkMonitorStateTest.kt <7 stubs>
```

Run command (essence):

```bash
java -cp <tmp>/classes:kotlin-stdlib-2.4.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:junit-4.13.2.jar:\
hamcrest-core-1.3.jar:mockito-core-5.12.0.jar:mockito-kotlin-5.4.0.jar:byte-buddy-1.14.15.jar:\
byte-buddy-agent-1.14.15.jar:objenesis-3.3.jar:annotation-jvm-1.9.1.jar:R.jar \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.vpn.VpnNetworkMonitorStateTest
```

## Results

- Compile result: **success** (exit 0, no warnings).
- Test count: **9** (matches the 9 `@Test` methods in the file)
- Failures: **0**, errors: **0**, skipped: **0**
- JUnit reported time: **0.665 s** on the first run (JDK 17, macOS/darwin, Apple Silicon)
- JUnit output: `OK (9 tests)`
- Stability: the suite was executed **4 times** in a row. All 4 runs: `OK (9 tests)`.
- Only console noise: `OpenJDK 64-Bit Server VM warning: Sharing is only supported for boot loader classes
  because bootstrap classpath has been appended` (Mockito's inline mock maker self-attaches the
  ByteBuddy agent; benign).

## Failures

None. No first failure to report.

## Limitations

- The Android stubs are shape-only: `Context`, `ConnectivityManager`, `Network`,
  `NetworkCapabilities` and `NetworkRequest` are Mockito mocks whose interactions are stubbed by
  the test itself. This verifies `VpnNetworkMonitor`'s wiring logic (gate-before-dedupe,
  callback-supplied capabilities, first-VALIDATED-only, revision publishing, register seeding,
  unregister retention), not how the real framework delivers callbacks on a device.
- `VpnController` is a stub: only the log forwarders and the 20s switch window are mirrored;
  `isVpnRunning()` is a no-op default (the test's mock returns false). Its real session/state
  machine is not exercised.
- `DomainModels.kt` was compiled against a generated `R.jar` from a previous debug build; a stale
  R would only matter if a referenced string id had disappeared.
- Mockito inline mocking on JDK 17 relies on self-attach (the VM warning above); a JDK with
  `-XX:-EnableDynamicAgentLoading` or a future JDK could change that. No such issue occurred here.
- Hand-assembled toolchain (embeddable compiler + cached jars, `-jvm-target 17`) may differ subtly
  from the Gradle build's exact compiler flags, though both use Kotlin 2.4.20 and JDK 17.
- `physicalNetworkState` is process-level companion state; the test resets it per case and asserts
  relative revisions. Running test classes in parallel in one JVM would share it.

## Verdict

**PASS** - compile clean, all 9 tests green, stable across 4 runs. **No real bug found** in
`VpnNetworkMonitor.kt` or its pure collaborators (`NetworkReconnectPolicy`, `NetworkSwitchDecider`,
`PhysicalNetworkSelector`).
