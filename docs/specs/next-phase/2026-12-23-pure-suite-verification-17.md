# Pure suite verification 17: IpPacketParserTest

Stream 252 (security/performance wave), read-only verification stream.
Date: 2026-12-23. Workspace: `/Users/tongtengfei/workspace/sshinjector`.

## Toolchain

Hand-assembled from the local Gradle cache, no Gradle invoked:

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17.0.20.1 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable-2.4.20.jar` (run as `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) |
| Compiler runtime deps | `kotlin-stdlib-2.4.20.jar`, `kotlin-script-runtime-2.4.20.jar`, `kotlinx-coroutines-core-jvm-1.10.2.jar`, `trove4j-1.0.20200330.jar`, `annotations-23.0.0.jar` (all on the compiler's own classpath) |
| Kotlin stdlib (target) | `kotlin-stdlib-2.4.20.jar` |
| Test framework | `junit-4.13.2.jar` + `hamcrest-core-1.3.jar` |

The first compiler launch, with only `kotlin-compiler-embeddable` + `kotlin-stdlib` +
`kotlin-script-runtime`, failed with `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`
(thrown from `CoreApplicationEnvironment.createApplication`). Adding the cached
`kotlinx-coroutines-core-jvm-1.10.2.jar` (plus `trove4j` and `annotations` for good measure)
resolved it; nothing was missing after that.

Compilation output went to a temp directory outside the repo
(`/private/var/folders/mj/.../T/opencode/pure-suite-verify-17/out`); the repository was not modified.

## Suite

- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/IpPacketParserTest.kt`
- Under test: `app/src/main/java/cn/srv0/sshinjector/domain/vpn/IpPacketParser.kt`
- Pure JVM: the production file imports only `java.net.InetAddress`, `java.nio.ByteBuffer`,
  `java.nio.ByteOrder`, `java.util.concurrent.atomic.AtomicLong`; the test uses only JUnit and
  `java.*`. No Android class was needed, so no stubs were written.

Compile command (essence):

```bash
java -cp kotlin-compiler-embeddable-2.4.20.jar:kotlin-stdlib-2.4.20.jar:kotlin-script-runtime-2.4.20.jar:kotlinx-coroutines-core-jvm-1.10.2.jar:trove4j-1.0.20200330.jar:annotations-23.0.0.jar \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect \
  -classpath kotlin-stdlib-2.4.20.jar:junit-4.13.2.jar:hamcrest-core-1.3.jar \
  -d <tmp>/out IpPacketParser.kt IpPacketParserTest.kt
```

Compile result: **success** (exit 0), no warnings, ~7.7 s wall clock.

Run command (essence):

```bash
java -cp <tmp>/out:kotlin-stdlib-2.4.20.jar:junit-4.13.2.jar:hamcrest-core-1.3.jar \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.IpPacketParserTest
```

## Results

- Test count: **28** (matches the expected 28)
- Failures: **0**, errors: **0**, skipped: **0**
- JUnit reported time: **0.086 s**; wall clock for the JVM run: **0.285 s** (JDK 17, macOS/darwin, Apple Silicon)
- JUnit output: `OK (28 tests)`

## Failures

None. No first failure to report.

## Limitations

- The suite was run once on this machine; no repetition or stress run, and no other JDK/architecture was tried.
- The concurrency test (`four threads reusing their own parse targets...`) uses daemon threads with
  bounded waits (10 s latch, 1 s join), so it is timing-sensitive in principle; here it finished with the
  rest of the suite in under 0.1 s.
- This verifies the pure JVM parsing logic only; it says nothing about how `IpPacketParser` is wired
  into the TUN/packet loop on a device.
- Hand-assembled toolchain (embeddable compiler + cached jars) may differ subtly from the Gradle
  build's exact compiler flags, though both use Kotlin 2.4.20 and JDK 17.

## Verdict

**PASS** - all 28 tests green. No real bug found in `IpPacketParser.kt`.
