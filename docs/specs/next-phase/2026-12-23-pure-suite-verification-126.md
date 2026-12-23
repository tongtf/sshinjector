# Pure-JVM suite verification · stream L129 (`DnsCacheTest` / `LruStringMapTest` / `LruStringMapRemoveByValueTest`)

> 2026-12-23 resource-leak wave, read-only verification stream: no Gradle, no
> `gradlew`, no changes to sources/tests/scripts/CI or other docs (this file only), no git writes.
> All build products live outside the repo:
> `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l129-verify`
> (`build-run.sh`, `src-main/`, `src-test/`, `stub-src/`, `out-main/`, `out-test/`, `logs/`).
> The sources compiled are the **working-tree state**, not `HEAD`: repository HEAD is `391efd8`
> and the tree was dirty at snapshot time (388 uncommitted paths from concurrent streams;
> `DnsInterceptor.kt`, `DnsCache.kt`, `DnsFakeIp.kt` and `DnsCacheTest.kt` are among the modified
> files). This report is only responsible for the hashes below.

## Toolchain

Everything is hand-assembled from the local Gradle cache
(`~/.gradle/caches/modules-2/files-2.1/`); no network, no Gradle daemon:

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Code-under-test stdlib | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Coroutines | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` (project declares coroutines 1.10.1) | 1.10.1 |
| DNS library | `dnsjava:dnsjava` + `org.slf4j:slf4j-api` (no provider → NOP logger) | 3.6.5 / 2.0.17 |
| DI annotations | `javax.inject:javax.inject` | 1 |
| AndroidX annotation | `androidx.annotation:annotation-jvm` (`@VisibleForTesting` in `DnsFakeIp.kt`) | 1.9.1 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |

The compiler **process** classpath additionally carries `kotlin-script-runtime 2.4.20`,
`org.jetbrains:annotations 23.0.0` and the coroutines jar (the embedded compiler needs them;
missing stdlib fails with `NoClassDefFoundError`). Those jars do not go on the code-under-test
classpath.

Compile flags, aligned with `app/build.gradle.kts`:
`-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect`.
The test compile additionally uses `-Xfriend-paths=<out-main>` because these suites touch
`internal` declarations (`LruStringMap` itself, `DnsInterceptor.CACHE_TAG_*`,
`seedRealIpMappingForTest`, `dnsCache`/`dnsCacheCapacity`, …) exactly as the app's
`testDebugUnitTest` does within the module.

Source snapshot (SHA-256, first 16 hex):

| File | SHA-256 |
|---|---|
| `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsInterceptor.kt` | `ff9e91b1a18bfb7a` |
| `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsCache.kt` | `293ef7ae04bf788d` |
| `app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsFakeIp.kt` | `4422da4acceb2e8e` |
| `app/src/main/java/cn/srv0/sshinjector/domain/vpn/LruStringMap.kt` | `c3ed950d7072d53d` |
| `app/src/main/java/cn/srv0/sshinjector/domain/vpn/AdBlocker.kt` | `bc2df45c6a1710cd` |
| `app/src/main/java/cn/srv0/sshinjector/domain/vpn/GfwListMatcher.kt` | `d157e00a2216c932` |
| `app/src/main/java/cn/srv0/sshinjector/domain/obs/LogLevel.kt` | `ff86c1f65030f949` |
| `app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsCacheTest.kt` | `f1f180969b8bd672` |
| `app/src/test/java/cn/srv0/sshinjector/domain/vpn/LruStringMapTest.kt` | `804b091c2d557a18` |
| `app/src/test/java/cn/srv0/sshinjector/domain/vpn/LruStringMapRemoveByValueTest.kt` | `98229644108b64e5` |

## Suites

Production sources (real, verbatim working-tree files): `DnsInterceptor.kt`, `DnsCache.kt`,
`DnsFakeIp.kt`, `LruStringMap.kt`, `AdBlocker.kt`, `GfwListMatcher.kt`, `LogLevel.kt`.
They compile to **27 classes** (main + stub), exit 0, **0 errors, 0 warnings**.

Minimal stubs (kept outside the repo, in `stub-src/`):

| Stub | Why | Content |
|---|---|---|
| `android.util.Log` | `DnsInterceptor`/`DnsFakeIp`/`AdBlocker` log through it | print-only object with `d/i/w/e` `(tag, msg)` and `(tag, msg, Throwable)` overloads |
| `cn.srv0.sshinjector.domain.usecase.VpnController` | the app-log sink; the real class pulls in Android, Hilt, Room and the whole data plane | `object VpnController` with only `appLog(message, level)` and `appLogThrottled(message, windowMs, level, throttleKey)` (same parameter names/defaults as the real companion functions), printing to stdout |
| `cn.srv0.sshinjector.data.local.DomainListManager` | `DnsInterceptor.domainListManager` field type | `class DomainListManager { fun matches(host: String) = false }`; the field stays `null` in these suites |

No `R` stub was needed (nothing in the closure references resources).

Tests (3 files → 3 classes, exit 0, 0 warnings):

| Test class | Production source exercised | Dependency face |
|---|---|---|
| `cn.srv0.sshinjector.domain.vpn.DnsCacheTest` (23 cases) | `DnsCache.kt` (`DnsResponseCache`, `dnsCacheKey`, `cacheEntryKey`, `cachePolicyTag`, `cacheDns`, `trimCachesForMemoryPressure`) on real `DnsInterceptor` instances | JUnit4, dnsjava (`Name`/`Record`/`Type`/`DClass`), coroutines `Channel` (field init) |
| `cn.srv0.sshinjector.domain.vpn.LruStringMapTest` (5 cases) | `LruStringMap.kt` | JUnit4 |
| `cn.srv0.sshinjector.domain.vpn.LruStringMapRemoveByValueTest` (7 cases) | `LruStringMap.kt` (`removeByValue` + LRU interaction, two-arg `remove` race hook) | JUnit4 |

No mocks, no Android runtime, no network, no sleeps. `DnsCacheTest` builds real
`DnsInterceptor` instances (each schedules the shared 30 s daemon housekeeping task, which never
fires inside a sub-second test); its two concurrency cases use daemon threads with bounded
`CountDownLatch.await(30s)`.

## Results table

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `DnsCacheTest` | OK (exit 0, 0 warnings) | 23 | 0 | 0 | 0 | PASS — `OK (23 tests)` (0.129 s) |
| `LruStringMapTest` | OK (exit 0, 0 warnings) | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)` (0.016 s) |
| `LruStringMapRemoveByValueTest` | OK (exit 0, 0 warnings) | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)` (0.013 s) |
| **Combined run** (`JUnitCore` with all three) | OK | **35** | 0 | 0 | 0 | `OK (35 tests)` |

- Test counts are from `@Test` annotations (23 + 5 + 7 = 35) and match the executed counts exactly;
  no `@Ignore`, no `Assume.`, no filtering.
- The combined run was executed **5 times**: all green, JUnit time 0.143 s / 0.177 s / 0.189 s /
  0.182 s / 0.208 s. The two bounded concurrency cases in `DnsCacheTest`
  (`concurrent put and get never exceed capacity nor corrupt the cache`,
  `concurrent put and keys snapshot never exceeds capacity nor throws`) did not flake.
- Each suite was also run alone (table above).
- Expected noise only: `SLF4J(W): No SLF4J providers were found` (dnsjava's slf4j-api has no
  provider on this classpath) and `D/DnsInterceptor: DNS transport mode set to: …` from
  `setTransportMode`.

## Failures

None. 35 cases, 0 failures, 0 errors, 0 skipped, so there is no "first failure".

## Limitations

- **JVM behaviour only**: JDK 17.0.20.1 on macOS (arm64), not an Android runtime. `Log` is a
  print-only stub and no Android framework method is loaded.
- **Not a full-module compile**: only the closure listed above was compiled. Nothing is said about
  other sources or suites, and nothing about `VpnController`, `DomainListManager` or
  `android.util.Log` themselves (they are stubs).
- The working tree was dirty when compiled (HEAD `391efd8` + uncommitted changes from concurrent
  streams); `DnsInterceptor.kt`, `DnsCache.kt`, `DnsFakeIp.kt` and `DnsCacheTest.kt` differ from
  `HEAD`. The result describes the hashes in the table above, not `HEAD`.
- No Gradle: no ktlint/detekt/lint gates, no JaCoCo coverage, no JUnit XML report (only
  `JUnitCore` console summary). Dependency versions come from the cache, not from Gradle's
  resolved graph.
- The 30 s housekeeping task is only implicitly exercised: every `DnsInterceptor` instance
  schedules one on the process-wide daemon `dns-cleanup` scheduler and these suites never call
  `close()`, but the task cannot fire in a sub-second test and the `CleanupTask` holds only a
  `WeakReference` to its owner, so it neither blocks JVM exit nor strongly retains instances.
- Concurrency coverage (2 cases, 5 green runs) is bounded smoke evidence, not a proof of absence
  of deadlocks.

## Verdict

- `DnsCacheTest`: **PASS (23/23)**
- `LruStringMapTest`: **PASS (5/5)**
- `LruStringMapRemoveByValueTest`: **PASS (7/7)**
- Combined: **PASS (35/35)**, 5/5 runs green.
- Real bug found: **none**. The LRU eviction order, expired-first purge, exact capacity trim,
  snapshot semantics, strict `expireAt < now` boundary, policy-tag/key construction and the
  `removeByValue` two-arg-remove race guard all behave as the suites assert; no assertion failure,
  no exception, no skip.
