# Pure suite verification 14: KnownHostsManagerTest

Stream 247 (security/performance wave), read-only verification stream.
Date: 2026-12-23. Workspace: `/Users/tongtengfei/workspace/sshinjector`.

## Toolchain

Hand-assembled from the local Gradle cache, no Gradle invoked:

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable-2.4.20.jar` (run as `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) |
| Compiler runtime deps | `kotlin-stdlib-2.4.20.jar`, `kotlin-script-runtime-2.4.20.jar`, `kotlin-daemon-embeddable-2.4.20.jar`, `kotlinx-coroutines-core-jvm-1.10.1.jar`, `trove4j-1.0.20200330.jar`, `annotations-13.0.jar` |
| Kotlin stdlib (target) | `kotlin-stdlib-2.4.20.jar` |
| Test framework | `junit-4.13.2.jar` + `hamcrest-core-1.3.jar` |
| Mocking | `mockito-core-5.12.0.jar`, `mockito-kotlin-5.4.0.jar`, `byte-buddy-1.14.15.jar`, `byte-buddy-agent-1.14.15.jar` (runtime only), `objenesis-3.3.jar` |
| JSch | `jsch-2.28.7.jar` |
| Coroutines | `kotlinx-coroutines-core-jvm-1.10.1.jar` |
| Inject annotations | `javax.inject-1.jar` |

Two toolchain steps were needed beyond a naive invocation, both recorded here so they are
reproducible:

- The 2.4.20 embeddable compiler itself needs `kotlinx-coroutines-core-jvm` on its own
  classpath (otherwise `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope` before parsing).
- `-jvm-target 17` is required: `mockito-kotlin` is JVM 11 bytecode and the compiler default
  (1.8) fails with `cannot inline bytecode built with JVM target 11 into bytecode that is being
  built with JVM target 1.8`.

Compilation output went to a temp directory outside the repo
(`/private/var/folders/mj/.../T/opencode/kh-verify-14/classes`); the repository was not modified.

## Suite

- `app/src/test/java/cn/srv0/sshinjector/data/remote/ssh/KnownHostsManagerTest.kt`
- Real production sources compiled together (no copies):
  - `data/remote/ssh/JschKnownHosts.kt` (`KnownHostsManager`, atomic write helpers, `StoredFingerprint`, fingerprint helpers)
  - `data/remote/ssh/KnownHostsV2Codec.kt`
  - `data/remote/ssh/KnownHostsHostKeyRepository.kt`
  - `data/remote/ssh/HostKeyTrustCoordinator.kt` and `HostKeyTrustAnswer.kt` (types referenced by the repository)
  - `domain/vpn/HostKeyTrustDecision.kt` (pure trust-decision core)
  - `domain/obs/LogLevel.kt`

Minimal stubs (only for Android/Hilt/heavy transitive classes that cannot run on a plain JVM):

| Stub | Why |
| --- | --- |
| `android.content.Context` | one `open val filesDir` property; the test supplies a `TemporaryFolder` via a Mockito mock |
| `android.util.Log` | static `d/i/w/e` no-ops (the code under test only logs) |
| `dagger.hilt.android.qualifiers.ApplicationContext` | qualifier annotation used on the constructor parameter |
| `cn.srv0.sshinjector.domain.usecase.VpnController` | `object` with no-op `appLog` / `appLogThrottled` matching the companion log sink; the real class pulls in Hilt/Room/VpnService |

Compile command (essence):

```bash
java -cp kotlin-compiler-embeddable-2.4.20.jar:kotlin-stdlib-2.4.20.jar:kotlin-script-runtime-2.4.20.jar:\
kotlin-daemon-embeddable-2.4.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:trove4j-1.0.20200330.jar:annotations-13.0.jar \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 17 \
  -classpath kotlin-stdlib-2.4.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:jsch-2.28.7.jar:junit-4.13.2.jar:\
hamcrest-core-1.3.jar:mockito-core-5.12.0.jar:mockito-kotlin-5.4.0.jar:byte-buddy-1.14.15.jar:objenesis-3.3.jar:javax.inject-1.jar \
  -d <tmp>/classes <7 main sources> KnownHostsManagerTest.kt <4 stubs>
```

Run command (essence):

```bash
java -cp <tmp>/classes:kotlin-stdlib-2.4.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:jsch-2.28.7.jar:\
junit-4.13.2.jar:hamcrest-core-1.3.jar:mockito-core-5.12.0.jar:mockito-kotlin-5.4.0.jar:\
byte-buddy-1.14.15.jar:byte-buddy-agent-1.14.15.jar:objenesis-3.3.jar:javax.inject-1.jar \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.data.remote.ssh.KnownHostsManagerTest
```

## Results

- Compile result: **success** (exit 0, no warnings).
- Test count: **53** (matches the 53 `@Test` methods in the file)
- Failures: **0**, errors: **0**, skipped: **0**
- JUnit reported time: **2.832 s** on the first run (JDK 17, macOS/darwin, Apple Silicon)
- JUnit output: `OK (53 tests)`
- Stability: the suite was executed **4 times** in a row (it contains two multi-threaded cases:
  concurrent atomic byte writes and concurrent saves/reads). All 4 runs: `OK (53 tests)`.
- Only console noise: `OpenJDK 64-Bit Server VM warning: Sharing is only supported for boot loader classes
  because bootstrap classpath has been appended` (Mockito's inline mock maker self-attaches the
  ByteBuddy agent; benign).

## Failures

None. No first failure to report.

## Limitations

- The Android/Hilt stubs are shape-only: `Context` is a Mockito mock backed by a `TemporaryFolder`,
  `Log` discards output, `VpnController` log sinks are no-ops. The test exercises the real file
  format, migration, locking and atomic-write code, but not real Android `Context`/logcat behavior.
- Mockito inline mocking on JDK 17 relies on self-attach (the VM warning above); a JDK with
  `-XX:-EnableDynamicAgentLoading` or a future JDK could change that. No such issue occurred here.
- Hand-assembled toolchain (embeddable compiler + cached jars, `-jvm-target 17`) may differ
  subtly from the Gradle build's exact compiler flags, though both use Kotlin 2.4.20 and JDK 17.
- The two concurrency tests are probabilistic by nature: 4 green runs is evidence, not a proof.
  The macOS/APFS filesystem semantics (e.g. `setWritable(false)` honored for a non-root user,
  `ATOMIC_MOVE` support) are those of this machine, not of an Android device.
- This verifies JVM behavior only; nothing here covers how `KnownHostsManager` is wired into
  Hilt or used from the SSH client on device.

## Verdict

**PASS** - compile clean, all 53 tests green, stable across 4 runs. **No real bug found** in
`JschKnownHosts.kt`, `KnownHostsV2Codec.kt` or `KnownHostsHostKeyRepository.kt`.
