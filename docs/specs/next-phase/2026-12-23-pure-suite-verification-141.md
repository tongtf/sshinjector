# Pure JVM suite verification · stream L146 (`Socks5TunnelPluginTest` / `ProxyExitSchemaTest`)

> 2026-12-23 resource-leak wave, read-only verification stream: no Gradle, no gradlew, no git writes;
> nothing in the repository was modified except this report. Artifact directory (outside the repo):
> `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l146-verify`.
> What was compiled is the **current working tree**, not a HEAD copy and not stale `app/build` output:
> HEAD `391efd8`, with uncommitted changes from other concurrent streams. Three files in this
> suite's dependency closure are currently modified:
> `domain/vpn/Socks5Connection.kt`, `domain/vpn/Socks5ProxyServer.kt`, `domain/vpn/Socks5Relay.kt`
> (`git status` at run time). The two test files, `Socks5TunnelPlugin.kt`, `Socks5Handshake.kt`,
> `Socks5TargetConnector.kt`, `ProxyExitSchema.kt` and the exported `5.json` are unmodified vs HEAD.

Tested files and directly relevant production sources (SHA-256, first 16 hex):

| File | SHA-256 |
|---|---|
| `app/src/test/.../data/remote/tunnel/Socks5TunnelPluginTest.kt` | `1dfddbc88013a393` |
| `app/src/test/.../data/local/database/ProxyExitSchemaTest.kt` | `c5c14f973387ad4d` |
| `app/src/main/.../data/remote/tunnel/Socks5TunnelPlugin.kt` | `f16e73e02b029588` |
| `app/src/main/.../domain/vpn/Socks5ProxyServer.kt` | `f407d3f6e0e1dba4` |
| `app/src/main/.../domain/vpn/Socks5Connection.kt` | `3ee5d0af933b8d7e` |
| `app/src/main/.../domain/vpn/Socks5Handshake.kt` | `6f768a9adb9e0924` |
| `app/src/main/.../domain/vpn/Socks5Relay.kt` | `b7ea3301c1f51da4` |
| `app/src/main/.../domain/vpn/Socks5TargetConnector.kt` | `b1762f6eccfe12a9` |
| `app/src/main/.../data/local/database/ProxyExitSchema.kt` | `6eda679567bf721d` |
| `app/schemas/.../AppDatabase/5.json` | `ed3d9ce056b930c6` |

## Toolchain

Everything comes from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1/` and `~/.gradle/caches/9.5.0/transforms/`) plus the local Android SDK; no network, no Gradle process:

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Stdlib / coroutines | `kotlin-stdlib`, `kotlinx-coroutines-core-jvm` | 2.4.20 / 1.10.1 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mocking | `org.mockito.kotlin:mockito-kotlin`, `org.mockito:mockito-core`, `net.bytebuddy:byte-buddy(-agent)`, `org.objenesis:objenesis` | 5.4.0, 5.12.0, 1.14.15, 3.3 |
| SSH / DNS | `com.github.mwiede:jsch`, `dnsjava:dnsjava` | 2.28.7 / 3.6.5 |
| Android API surface | `platforms/android-37.0/android.jar` | compileSdk 37 (type resolution only) |
| Dependency classpath | 136 entries (Gradle cache jars + extracted AAR `classes.jar` + `android.jar`), every entry existence-checked | — |

Compiler process classpath additionally holds `kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `annotations 23.0.0`.

Compiler options mirror `app/build.gradle.kts`: `-no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn` (the host JDK 17 is the JDK, like Gradle; no `-no-jdk`). Test compilation adds `-Xfriend-paths=<main-out>` (Gradle same-module `internal` visibility). No Compose compiler plugin was needed (no `@Composable` in the closure).

**Hand-written stubs (all outside the repo; none replaces production logic under test):**

- `cn.srv0.sshinjector.R` (Kotlin `object`): aapt-generated R is not source; only the 13 `R.string` ids referenced by the closure (`DomainModels.kt` `HealthStep`/`ConnectStage` `labelRes`) are declared as `Int` constants.
- `cn.srv0.sshinjector.domain.usecase.VpnController`: the real class is the Android/Hilt orchestration facade. The stub keeps only what the closure calls: no-op `appLog`/`appLogThrottled` (logs are not asserted), `isNetworkSwitchWindow() = false`, and `isFakeIp`/`fakeIpOrNull` whose byte logic is copied verbatim from `domain/vpn/VpnNetwork.kt`. `isFakeIp`/`fakeIpOrNull` are declared `public` (the real ones are `internal`) because the stub is a separate compilation unit.
- `android.util.Log` (Java): `android.jar`'s bodies are `throw new RuntimeException("Stub!")`; the stub keeps the real constants and makes every method a silent no-op, matching AGP's `unitTests.isReturnDefaultValues = true`. It sits first on both compile and runtime classpath.

Steps (four stages; full script `run.sh` in the artifact directory):

1. **Stubs** → `stub-out/` + `stub-java/` (6 classes, exit 0).
2. **Production compile** → `main-out/` (**115 source files, 634 classes**, exit 0; only 2 warnings, both pre-existing in `PacketProcessor.kt:157/183` "Java type mismatch" and unrelated to these suites).
3. **Test compile** → `test-out/` (**2 test files, 31 classes**, exit 0, zero warnings).
4. **Run** with cwd `app/` (required: `ProxyExitSchemaTest` opens `schemas/.../5.json` relative to the module dir, exactly like Gradle's unit-test working dir):
   `java -ea -XX:+EnableDynamicAgentLoading -cp <stub-java:stub-out:main-out:test-out:deps> org.junit.runner.JUnitCore <both test classes>`.

The 115-file production closure is the transitive source closure of the two tests: the SOCKS5 server (`Socks5ProxyServer`/`Connection`/`Handshake`/`Relay`/`TargetConnector`), `Socks5TunnelPlugin`, the SSH client surface (`JschSshClient` + helpers), DNS, TCP state machine, budget/resource classes, and their model/entity dependencies.

## Suites

| Test class | Cases | Production under test | Dependency surface |
|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.tunnel.Socks5TunnelPluginTest` | **6** | `Socks5TunnelPlugin`: connect starts a **real** `Socks5ProxyServer` listener on port 0 + publishes fresh RFC 1929 credentials; disconnect zeroes port/credentials and is idempotent; SSH pool failure ⇒ `Result.failure` and pool reclaimed; P1-13 disconnect-during-start reclaims the late listener and fails the connect with `closed while starting`; cancellation is rethrown (not folded into failure); `isHealthy` follows both port and SSH pool | Mockito-kotlin (inline mock of final `JschSshClient`), coroutines (`runBlocking`/`withTimeout`), real `SshIoDispatcher`/`DnsInterceptor`/`ConnectionBudgetHolder`/`ResourceLimits`, real loopback `ServerSocketChannel`, JUnit4 |
| `cn.srv0.sshinjector.data.local.database.ProxyExitSchemaTest` | **2** | `ProxyExitSchema.CREATE_TABLE` / `INDEX_NAME` / `INDEX_SERVER_ID` must substring-match the exported Room schema `app/schemas/.../5.json` (the only CI-able guard against hand-written 4→5 migration drift) | JUnit4 + `java.io.File` only |

Case counts are the `@Test` annotations (6 + 2); JUnit actually executed exactly them. Neither file has `@Ignore`, `Assume.`, or dynamic filtering.

## Results table

| Suite | Compile | Cases | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `Socks5TunnelPluginTest` | OK (exit 0) | 6 | 0 | 0 | 0 | **PASS** — `OK (6 tests)`, 0.808s / 0.927s / 0.934s across 3 runs |
| `ProxyExitSchemaTest` | OK (exit 0) | 2 | 0 | 0 | 0 | **PASS** — `OK (2 tests)`, 0.018s |
| **Combined single run** (`JUnitCore` loading both) | OK | **8** | 0 | 0 | 0 | **PASS** — `OK (8 tests)`, 1.206s |

`Socks5TunnelPluginTest` was repeated three times because it drives real sockets and a mocked pool; it was green every time (no flake observed).

## Failures

**0 failures, 0 errors, 0 skipped**, so there is no first failure to report. The only non-zero exits during setup were compile iterations while growing the source closure (missing sibling files such as `Socks5Relay.kt`), which were resolved by adding those real files; the final production, test and runtime stages all exit 0.

## Limitations

- **JVM, not Android**: macOS arm64 JDK 17.0.20.1, no Robolectric, no device. `android.jar` is only the API-37 type surface; the one Android class actually executed (`android.util.Log`) is stubbed as a no-op. Any other Android framework call on the exercised path would surface as a `Stub!` exception (none did).
- **Stub boundary**: `VpnController` is a stub (log sink + 3 pure predicates, none asserted by these suites) and `R` declares only 13 ids. These do not replace any logic under test, but the real `VpnController` orchestration is out of scope here.
- **Closure compile, not the whole module**: 115 production files were compiled; unrelated UI/Hilt/Room-generated code was not. `ProxyExitSchemaTest` is the only consumer of `ProxyExitSchema`, so its file is fully covered.
- **Working tree is dirty** (concurrent streams): conclusions describe the tree at compile time (hashes above); re-run after further edits.
- **Mockito inline mock maker** was used with `-XX:+EnableDynamicAgentLoading` (Mockito 5.12 default on JDK 17); Gradle's exact test JVM args may differ, though the mock behaviour is the same.
- No coverage, no mutation testing, no ktlint/detekt/lint gates, and no Gradle `testDebugUnitTest`: only `JUnitCore` console summaries. Does not speak for any other suite in the repository.

## Conclusion

- `Socks5TunnelPluginTest`: **PASS (6/6)** (3 consecutive runs).
- `ProxyExitSchemaTest`: **PASS (2/2)**.
- Combined: **PASS (8/8)**.
- **No real bug found**: the plugin's start/stop, failure-reclaim, close-during-start, cancellation and health semantics all hold, and the 4→5 migration DDL/indices match the exported Room schema byte-for-byte; no assertion failed, no exception, no skip.
