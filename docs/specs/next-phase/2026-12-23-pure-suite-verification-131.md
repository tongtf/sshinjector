# Pure suite verification 131 — `TcpBypassTest` + `TcpLockWaitDiagnosticsTest` + `PacketProcessorDispatchTest` + `PacketProcessorParseTargetTest`

Stream L134 of the resource-leak wave (read-only verification). Date: 2026-12-23.
HEAD at verification time: `391efd8` (workspace carried many concurrent uncommitted edits from other streams; the
compiled snapshot is described by the hashes at the end of this report).

Scope: compile and run, without Gradle:

- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpBypassTest.kt`
- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpLockWaitDiagnosticsTest.kt`
- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/PacketProcessorDispatchTest.kt`
- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/PacketProcessorParseTargetTest.kt`

against the real production sources of the working tree. Recipe reused:
`2026-12-23-pure-suite-verification-19.md` / `-84.md` (whole non-UI production closure + real `VpnController`).
All output went to `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l134-verify`;
nothing was written into the repository except this report.

## Toolchain

Everything came from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1/` and
`~/.gradle/caches/9.5.0/transforms/`); no Gradle, no network.

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17 (`/opt/homebrew/opt/openjdk@17`, 17.0.20.1) |
| Kotlin compiler | `kotlin-compiler-embeddable:2.4.20` (invoked as `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`, JVM backend, `-jvm-target 17`) |
| Kotlin stdlib | `kotlin-stdlib:2.4.20` |
| Coroutines | `kotlinx-coroutines-core-jvm:1.10.1` (matches `app/build.gradle.kts`) |
| Test framework | `junit:4.13.2` + `hamcrest-core:1.3` |
| Mock | `mockito-core:5.12.0`, `mockito-kotlin:5.4.0` |
| Mock runtime | `byte-buddy:1.14.15`, `byte-buddy-agent:1.14.15`, `objenesis:3.3` |
| Mock reflection support | `kotlin-reflect:2.3.20` (highest cached version; no 2.4.20) |
| Android API surface | SDK `platforms/android-37.0/android.jar` (compileSdk 37) |
| Other production deps | `jsch:2.28.7` · `javax.inject:1` · `annotation-jvm:1.9.1` · `dnsjava:3.6.5` + `slf4j-api:2.0.17` · `dagger:2.60.1` · `hilt-core`/`hilt-android:2.60.1` · `room-runtime`/`room-common:2.8.4` · `sqlite`/`sqlite-framework:2.6.2` · `datastore*:1.2.1` (AAR classes from the AGP transforms) |

The compiler process classpath additionally contained `kotlin-script-runtime:2.4.20`, `kotlin-daemon-embeddable:2.4.20`,
`trove4j:1.0.20200330`, `org.jetbrains:annotations:23.0.0` and coroutines 1.10.1 (only for the compiler process, not for
the code under test).

Compile flags match `app/build.gradle.kts`: `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`.
The test compilation added `-Xfriend-paths=<classes-main>`, the local equivalent of Gradle's same-module test
visibility for `internal` declarations (`TcpStateMachine`, `TcpConnection`, `LockWaits`,
`PacketProcessor.parseTargetThreadLocalForTest`, `TcpStateMachine.forwardToSocks`/`writeTcpPayloadToTun`/
`resetSessionCounters`/`diagnostics` are all `internal` extensions).

## Suites

Compilation closure (all workspace files, verbatim):

- **Production**: the whole non-UI closure, **202** `.kt` files = `app/src/main/java` minus `ui/**` and the five
  UI/`SshVpnService`-dependent assembly files (`SshInjectorApplication.kt`, `vpn/SshVpnService.kt`,
  `vpn/VpnNotificationController.kt`, `vpn/VpnObservers.kt`, `vpn/BootReceiver.kt`). This is the same closure the
  earlier streams used; it contains the full dependency chain of the four suites:
  `PacketProcessor` → `TcpStateMachine` (+ `TcpUplink`/`TcpDownlink`/`TcpDiagnostics`/`TcpConnection`/
  `TcpPacketBuilder`/`TcpHandshake`/`TcpFakeIpLease`) → `Socks5ProxyServer` (+ `Socks5Connection`/`Socks5Handshake`/
  `Socks5Relay`/`Socks5TargetConnector`) → `DnsInterceptor` (+ `DnsFakeIp`/`DnsCache`/…) → `VpnController`
  (+ `VpnTunIo`/`VpnPacketRouting`/`VpnSessionLifecycle`/…) → data layer, plus `IpPacketParser`, `CidrRoute`,
  `UdpRelay`, `Icmpv6Responder`, `StageCounters`, `AppLogHub`/`AppMetrics`.
- **Test helpers** (`app/src/test/java/cn/srv0/sshinjector/testing/`): `Wait.kt` (`awaitValue`),
  `TcpStateMachineFixture.kt` (real `TcpStateMachine` + real `SshIoDispatcher` + `FakeTunSink`/`DomainStatsStore`,
  `TunnelManager` as a Mockito mock), `FakeTunSink.kt`.
- **Suites**: the four files listed in the scope.

Stubs (kept outside the repo, only generated-code / Android-framework replacements; no production logic replaced):

- `android.util.Log` — hand-written Java no-op/printing stand-in (`d/i/w/e/v/wtf/isLoggable/getStackTraceString/println`
  with and without `Throwable`), because `android.jar`'s methods throw `RuntimeException("Stub!")` and the data plane
  logs on many paths.
- `cn.srv0.sshinjector.R` — AGP resource output is not source; generated from the 24 `R.string.*` ids actually
  referenced by the compiled sources.
- `cn.srv0.sshinjector.BuildConfig` — `DEBUG = false`, `APPLICATION_ID` (only `StrictModeReporter` reads it).

`VpnController` is **real**, not a stub: `TcpBypassTest` calls its `computeShouldBypassTcp`, and the fixture's
`TcpStateMachine` logs through the real companion sink.

Notable dependencies the suites exercise: Mockito (mock `TunnelManager`, `PacketProcessor`), real loopback sockets
(`ServerSocket` + `SocketChannel` in `TcpLockWaitDiagnosticsTest`; a real refused connect in `TcpBypassTest`),
`java.nio` buffers, daemon threads with bounded latches/joins.

## Results

| Step | Exit | Output |
| --- | --- | --- |
| Production compile | **0** | **981** `.class`, **2 warnings** (`PacketProcessor.kt:157` and `:183`, both `Java type mismatch: inferred type is 'IpPacketParser.ParsedPacket?', but 'IpPacketParser.ParsedPacket' was expected` — pre-existing) |
| Test compile | **0** | **20** `.class`, **1 warning** (`PacketProcessorParseTargetTest.kt:82`: `after.protocol` on a nullable receiver — pre-existing in the test source) |
| Run (`JUnitCore`, `-ea`) | | |

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
| --- | --- | --- | --- | --- | --- | --- |
| `TcpBypassTest` | success | 2 | 0 | 0 | 0 | **PASS** (`OK (2 tests)`) |
| `TcpLockWaitDiagnosticsTest` | success | 11 | 0 | 0 | 0 | **PASS** (`OK (11 tests)`) |
| `PacketProcessorDispatchTest` | success | 5 | 0 | 0 | 0 | **PASS** (`OK (5 tests)`) |
| `PacketProcessorParseTargetTest` | success | 2 | 0 | 0 | 0 | **PASS** (`OK (2 tests)`) |
| Combined run (20 tests) | success | 20 | 0 | 0 | 0 | **PASS** (`OK (20 tests)`, 1.33s) |

- Test counts match the sources: `@Test` annotations 2 / 11 / 5 / 2 (grep count), executed 2 / 11 / 5 / 2.
  No `@Ignore`, no `Assume.`, no dynamic filtering in any of the four files.
- Stability: 3 consecutive runs of each suite, all green, exit 0:
  `TcpBypassTest` 0.527s / 0.865s / 0.510s · `TcpLockWaitDiagnosticsTest` 0.727s / 1.109s / 0.565s ·
  `PacketProcessorDispatchTest` 1.151s / 1.146s / 0.887s · `PacketProcessorParseTargetTest` 1.153s / 0.511s / 0.640s.
  The latch/thread-based cases (`TcpLockWaitDiagnosticsTest`) and the socket cases (`TcpBypassTest`) all completed
  their bounded waits.
- Expected noise in the run output (not failures): `W/PacketProcessor: bypass connect failed for conn 1: Connection refused`
  (the bypass path really dials `127.0.0.1:9` and is refused; the test asserts `protect` was called and the tunnel
  plugin was never consulted), `W/PacketProcessor: flow window exhausted conn=1 win=0<<0 inflight=1000 ack=4000 seq=5000`
  (the zero-window case of `TcpLockWaitDiagnosticsTest`), `W/PacketProcessor: DnsInterceptor not set, DNS packet ignored`
  (the DNS-port case of `PacketProcessorDispatchTest`), and the Mockito agent-attach VM warning
  (`Sharing is only supported for boot loader classes`) on JDK 17.

## Failures

None. All four suites: 0 failures, 0 errors, 0 skipped, so there is no first failure to report.
No assembly-time failure occurred in this stream: the first main compile invocation already resolved every
production dependency (the only adjustment was using the AGP `-api` transform jars alongside the `-runtime` jars
for the datastore AARs, because the Kotlin metadata of `datastore-preferences-core` lives only in the `-api` variant).

## Limitations

- **JVM behaviour only**: JDK 17 on macOS (arm64), not an Android runtime. `android.jar` is a compile-time stub
  for API 37; un-stubbed Android methods would throw `Stub!` if called (none was, `android.util.Log` is the only
  Android class on the executed paths and it is stubbed).
- **Not a full module compile**: the UI layer and the five UI-dependent assembly files were not compiled, and no
  other test suite was run. The 202 production files and the test helpers are the current workspace sources, not
  `HEAD` copies or old `app/build` output.
- `-Xfriend-paths` approximates Gradle's same-module `internal` visibility; it is not the real Gradle module setup.
- `android.util.Log` is a stand-in, so log output is printed rather than routed through Android's logging;
  none of the four suites asserts log content.
- Mockito 5.12 runs with inline mock making that self-attaches its agent on JDK 17 (VM warning only, no
  `-javaagent`); no Robolectric, no instrumentation, no Hilt graph.
- No coverage, no mutation testing, no ktlint/detekt/lint gates; no JUnit XML because Gradle was not used
  (`JUnitCore` console summary only).
- **Workspace was concurrently modified by other streams**: the compiled snapshot is the state at the hashes below.
  All relevant source mtimes (latest: `TcpStateMachine.kt` 17:14:32) precede the production compile (finished 17:22:32),
  so the run matches these hashes; a later edit elsewhere would require a rerun.
- Concurrency coverage is bounded smoke evidence (daemon threads, 5s latches, 3 green runs), not a proof of
  absence of deadlocks.

Input hashes (SHA-256, final snapshot):

| File | SHA-256 |
| --- | --- |
| `domain/vpn/TcpBypassTest.kt` | `b070f178d3ce8688b5af8d1f2ae176acd3796dcb6091bb47b23b58cc2284e326` |
| `domain/vpn/TcpLockWaitDiagnosticsTest.kt` | `096c8fe80f06b20e7386b4248f353732967b3a7279816f87851221867ccf5b25` |
| `domain/vpn/PacketProcessorDispatchTest.kt` | `2027789d2a0c633491b8602791e347b9d2702563e840855a4dbb666d923ff4d6` |
| `domain/vpn/PacketProcessorParseTargetTest.kt` | `d390aa4c1e52e3fe54263321af64486921ba04374fd0717df120f7c4114a6f7e` |
| `testing/TcpStateMachineFixture.kt` | `52b1214239c124018b6a2b1de993050bf6e24a44188e398f8b459c85011dd09c` |
| `testing/FakeTunSink.kt` | `74f7d4c4fbf9c80f3cfa56309f6a46b23c0a944b2534ebc70dfda16902edf26e` |
| `testing/Wait.kt` | `1e813c05406ad9a54546960c563c78d4a2dd601f220b5b2e4d8e617c796b33a1` |
| `domain/vpn/TcpStateMachine.kt` | `e5455e3f08a9fc3c7d14730aa7d31cabd9304e21424ae3a5aaf705403ac6aa2c` |
| `domain/vpn/TcpUplink.kt` | `1032e79ef9a28b48161b3754ec96a558e241e93695edd7bec3f983c9594f2448` |
| `domain/vpn/TcpDownlink.kt` | `5c6cddef8f50576b6741cc6f463b67a8cffea398dd959608d5d93d25049e81e5` |
| `domain/vpn/TcpDiagnostics.kt` | `35488f0914d4c5d7a4d051cc87697adece4f9b46a3dc50a56a51abfd5e54f8c3` |
| `domain/vpn/PacketProcessor.kt` | `7a50fed7c0d72930910ba9bd823b430584725278d5574b43342422c2bbaa9d4b` |
| `domain/vpn/IpPacketParser.kt` | `d5655eae3c9cf0e98d7f7162eb7cc65b098fdf80fcfa73445f5b6089b5a323e0` |
| `domain/usecase/VpnController.kt` | `c2148a5d043010575bb38a05e1c7dc32b3bb7828bd34416d9845e977648652bb` |

## Verdict

- `TcpBypassTest` (2 tests): **PASS**.
- `TcpLockWaitDiagnosticsTest` (11 tests): **PASS**.
- `PacketProcessorDispatchTest` (5 tests): **PASS**.
- `PacketProcessorParseTargetTest` (2 tests): **PASS**.
- Real bug found: **none**. The bypass policy matrix / no-tunnel-on-bypass invariant, the lock-wait
  diagnostics (contention recorded, peaks only rise, session reset zeroes everything, `LockWaits` unit
  selection), the `PacketProcessor` dispatch semantics (IPv6 switch, truncated headers, non-DNS UDP counted as
  handled, DNS port without interceptor rejected but not counted as QUIC drop, short TCP segment rejected before
  the connection table) and the `parseTarget` `ThreadLocal` isolation contract all hold under the current sources.
