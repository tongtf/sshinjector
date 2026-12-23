# Pure suite verification 164 — `DnsOnResponseTest`

Stream S35 of the OCR-review fix wave (read-only verification). Date: 2026-12-23.

Scope: compile and run `app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsOnResponseTest.kt`
against the real DNS production sources, without Gradle. No source, test, script, CI or other
document was modified; the only repo write is this report. All build output went to
`/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/s35-dnsonresponse.g7PHgO`.

Because the working tree was being edited by other streams while this stream ran, the sources
were **pinned as a snapshot** (copied to the temp dir) after their SHA-256 hashes stayed identical
for 30 s. Every statement below describes that snapshot, not the live tree.

| Snapshot input | SHA-256 |
| --- | --- |
| `domain/vpn/DnsInterceptor.kt` | `5785c65db9accf6f69d118eb378814153b2fff1c7f31beec31252fe2d2389cf2` |
| `domain/vpn/DnsResponseQueue.kt` | `1a3b364c7b993d9f149e13f926d5fe31d58d5c27cf62ea9bbdde794060164dc5` |
| `domain/vpn/DnsSystemResolver.kt` | `a991e316a4b8034b1e8d62b5312e88217230cbc65f5a0f733dd0085fc257f312` |
| `domain/vpn/DnsQueryPipeline.kt` | `0709a18f700686fe731aad0fa397f005908134e180ddef184e074cb8541739e3` |
| `domain/vpn/DnsFakeIp.kt` | `4422da4acceb2e8e9524ed57434225ffcb8a6b3b04cdf9544176c70c0830db83` |
| `domain/vpn/DnsCache.kt` | `293ef7ae04bf788df5e73ba5b7a47244cf3e06edb2387cfe769432e62c12ec8b` |
| `domain/vpn/DnsDiagnostics.kt` | `678c80f62bbe2c4aa9d2f9e3a5d46c160d2f6c74b5cbd2fa0eb06efe71812e87` |
| `domain/vpn/LruStringMap.kt` | `c3ed950d7072d53d8e7adbe67f4f5bfc4c6aa457b496d6e8ea31076748d350cc` |
| `domain/vpn/AdBlocker.kt` | `bc2df45c6a1710cd150e42d4e2cf08ec0f387bd5cacf096c4afd143edac95ec4` |
| `domain/vpn/GfwListMatcher.kt` | `d157e00a2216c93228a7c3329a463c2e3836df3fac828b3333addce6231b8028` |
| `domain/vpn/StageCounters.kt` | `05f3d95ec081febb1db0310c93ed53804817ab33770b7f66ef19ce3a3b272008` |
| `domain/vpn/StageHealthEvaluator.kt` | `6266398fce3addf0f434c0dacd485ccd61c5ee5ba3bd8a32af3dc893a535714f` |
| `domain/model/DomainModels.kt` | `f21a2f0d47e5e26acc7cef4eb7725a026f33750116c229363d847997bd512766` |
| `domain/vpn/VpnNetwork.kt` | `5944ea87e0eefe64bb2ad6cb5f93e1fedc804917c1bb02f329b94ec3e670d913` |
| `domain/obs/AppLogHub.kt` | `789d05c2ccc6b1b9d8d1ae34fdebfeffe5be4a46916940d5d53230508b858ae4` |
| `domain/obs/LogLevel.kt` | `ff86c1f65030f9492a7609d9bca3e9ac09a7d94878e83afd5c43c812dc25071a` |
| `domain/obs/LogLine.kt` | `ae65978780189a0da0c2775f92f7eadb599c6241eb89672356cf347498331437` |
| `domain/obs/AppMetrics.kt` | `ca5846dc14fd3ec1b2d42c83ea438a0c74819fdee4b28e0d2721e62382c67854` |
| `app/src/test/.../DnsOnResponseTest.kt` | `323b59396f8be011659270513a7f042c0af9f52b847dc4060e14d01508045e59` |

The snapshot includes S20's consolidated commit helper: `commitDnsResponse` restores the
original query ID and serializes **before** entering `commitDnsResponseAtomically`
(`DnsSystemResolver.kt:233-234`), i.e. outside `sessionLock`.

## Toolchain

Everything came from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1/`);
no network, no Gradle, no `android.jar`.

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable:2.4.20` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`, `-no-reflect -no-stdlib -jvm-target 17`) |
| Kotlin stdlib | `org.jetbrains.kotlin:kotlin-stdlib:2.4.20` |
| Coroutines | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.10.1` (matches `app/build.gradle.kts`; `pendingResponses` is a `Channel`) |
| Test framework | `junit:junit:4.13.2` + `org.hamcrest:hamcrest-core:1.3` |
| DNS library | `dnsjava:dnsjava:3.6.5` + transitive `org.slf4j:slf4j-api:2.0.17` (no provider on the classpath → NOP logger; the jar is still required, `org.xbill.DNS.Name` fails to initialize without it) |
| Annotations / DI | `androidx.annotation:annotation-jvm:1.9.1`, `javax.inject:javax.inject:1` |
| Compiler-process extras | `kotlinx-coroutines-core-jvm:1.10.1`, `org.jetbrains:annotations:23.0.0` (the embedded compiler needs both on its own classpath) |

Command essence:

```bash
JAVA=/opt/homebrew/opt/openjdk@17/bin/java
"$JAVA" -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-reflect -no-stdlib -jvm-target 17 -classpath <stdlib:coroutines:dnsjava:slf4j:junit:hamcrest:annotation-jvm:javax.inject> \
  -d out <18 production files> <4 stubs> DnsOnResponseTest.kt
"$JAVA" -cp out:<same classpath> org.junit.runner.JUnitCore cn.srv0.sshinjector.domain.vpn.DnsOnResponseTest
```

Everything was compiled in **one invocation** (one module), so `internal` members
(`pendingResponses`, `sessionLock`, `dnsSessionGeneration`, the `*ForTest()` hooks) are visible
exactly as in the app module; no `-Xfriend-paths` approximation was needed.

## Suite

Production (real, compiled from the snapshot): `DnsInterceptor.kt`, `DnsResponseQueue.kt`,
`DnsSystemResolver.kt`, `DnsQueryPipeline.kt`, `DnsFakeIp.kt`, `DnsCache.kt`, `DnsDiagnostics.kt`,
`LruStringMap.kt`, `AdBlocker.kt`, `GfwListMatcher.kt`, `StageCounters.kt`,
`StageHealthEvaluator.kt`, `DomainModels.kt`, `VpnNetwork.kt`, `AppLogHub.kt`, `LogLevel.kt`,
`LogLine.kt`, `AppMetrics.kt`.

Stubs (documented, kept outside the repo in the temp dir; only what the DNS sources touch):
- `android.util.Log` — object with `d/i/w/e` `(tag, msg)` and `(tag, msg, Throwable)` overloads that print.
- `VpnController` (`domain.usecase`) — `object` with only `appLog`, `appLogThrottled` (both forwarding
  to `AppLogHub`, which is where `AppMetrics` counts) and `isFakeIp` (delegating to
  `VpnNetwork.isFakeIp`), each mirroring the real body. The real class pulls in Android/Hilt/Room
  and the whole data plane.
- `DomainListManager` (`data.local`) — `class` with `fun matches(host: String): Boolean = false`;
  the field stays null in this suite.
- `cn.srv0.sshinjector.R` — generated resource class; a minimal `object R { object string { … } }`
  with the 13 string ids `DomainModels.kt` references.

Test: `app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsOnResponseTest.kt` — `@Test`
annotations in the snapshot = **27** (no `@Ignore`, no `Assume.`), covering malformed-response
terminal handling, header (QR/ID) and QUESTION cross-validation, A/AAAA/TXT success caching with
the direct tag, duplicate delivery, the offer-side cross-session gate, the no-default-generation
structural guard, `commitDnsResponse` (generation recheck, lock-free serialization, queue-full
semantics), fake-IP commits and cached-response commits.

## Results

| Stage | Result |
| --- | --- |
| Compile | **success**, exit 0, no warnings, 58 `.class` files |
| Run 1 | **`OK (27 tests)`**, JUnit time 0.173 s, exit 0 |
| Run 2 | **`OK (27 tests)`**, JUnit time 0.157 s, exit 0 |
| Run 3 | **`OK (27 tests)`**, JUnit time 0.120 s, exit 0 |

Tests 27 / failures 0 / errors 0 / skipped 0; executed count equals the 27 `@Test` annotations.
The suite is deterministic (no sleeps, no latches, no `runTest`) and all three runs were identical.

Notable passing assertions tied to the S20 change: `commit restores the original query id and
keeps the wire bytes identical` overrides `Message.toWire()` and asserts
`Thread.holdsLock(dns.sessionLock) == false` during serialization, plus byte-identical wire
output and the restored client ID.

## Failures

**None.** 0 failures, 0 errors, 0 skipped, so there is no first failure to report.

For completeness: one intermediate compile during setup failed with transient
`unresolved label return@submit` / syntax errors in `DnsSystemResolver.kt`. That was the live
tree being read mid-edit by another stream (the file changed under this stream), not a suite
finding; the pinned snapshot compiles cleanly and passes.

## Limitations

- Only the files listed above were compiled. `VpnController`, `DomainListManager`,
  `android.util.Log` and `R` are stubs, so this run says nothing about those classes' behaviour;
  it verifies the DNS sources only.
- No Android runtime: `Log` prints to stdout; no device/emulator, no TUN, no real network.
- No Gradle means no ktlint/detekt/lint gates and no JaCoCo coverage; this is a
  compile-and-execute check only. The exact dependency graph was not resolved by Gradle, so a
  version mismatch elsewhere in the module would not be caught here.
- The working tree is dirty and concurrently edited (HEAD `24d0287`); the conclusion applies to
  the snapshot hashes above. If those files change again, the run must be repeated.
- Log lines in the output are expected: `W/DnsInterceptor: REMOTE 假IP: 池耗尽, 已重建全部假 IP 映射`
  comes from the `resetAllFakeIpsForTest()` hook (it shares `resetAllFakeIpsLocked()` with the
  exhaustion path), not real exhaustion; `E/DnsInterceptor: [7200] onDnsResponse 解析失败: end of input`
  is the malformed-packet case the suite asserts on.
- 3 green runs of a deterministic suite is strong but not a proof against future regressions;
  no mutation self-check was requested or performed for this stream.

## Verdict

- `DnsOnResponseTest` (27 tests): **PASS**, 3/3 consecutive runs green; compile clean.
- Real bug found: **none** in the DNS sources (`DnsInterceptor` / `DnsResponseQueue` /
  `DnsSystemResolver` / `DnsQueryPipeline` / `DnsFakeIp` / `DnsCache` / `DnsDiagnostics`) by
  this suite.
