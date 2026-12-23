# Pure-JVM suite verification · stream 233 (ServerRepository / RoutingRuleEditor / RoutingTableStore)

> 2026-12-23 security/performance wave, read-only verification stream. No Gradle, no network, no git
> writes, no source/test/script/CI edits. The only repository file written is this report.
> Work dir outside the repo:
> `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/verify233`.
> Verified against the working tree of 2026-12-23 (dirty tree, other streams editing concurrently);
> sources were compiled fresh, never reused from `app/build` outputs.

## Toolchain

Everything comes from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1/`) and the
installed Android SDK. No Gradle daemon was started.

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| stdlib under test | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Coroutines | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito:mockito-core` / `org.mockito.kotlin:mockito-kotlin` (byte-buddy 1.14.15, byte-buddy-agent 1.14.15, objenesis 3.3) | 5.12.0 / 5.4.0 |
| Runtime reflection | `org.jetbrains.kotlin:kotlin-reflect` (required by the Mockito/Kotlin machinery) | 2.3.20 |
| Injection annotations | `javax.inject:javax.inject` | 1 |
| Room annotations | `androidx.room:room-common-jvm` | 2.8.4 |
| AndroidX annotations | `androidx.annotation:annotation-jvm` | 1.9.1 |
| DataStore | `datastore`, `datastore-core`, `datastore-preferences`, `datastore-preferences-core` (AAR `classes.jar` extracted) | 1.2.1 |
| Hilt / Dagger | `hilt-android` (AAR `classes.jar`) + `dagger` | 2.60.1 / 2.60.1 |
| Android API | `platforms/android-37.0/android.jar` (SDK at `/opt/homebrew/share/android-commandlinetools`) | compileSdk 37 |
| Resource symbols | `R.jar` from the previous AGP build (`app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar`) | AGP 9.3.1 output |

Extra jars only on the **compiler process** classpath (not on the code under test):
`org.jetbrains:annotations:13.0` (without it the K2 backend crashes with
`NoClassDefFoundError: org/jetbrains/annotations/NotNull` while emitting parameter annotations) and
`kotlinx-coroutines-core-jvm:1.10.1` (the embeddable compiler needs it at startup).

## Suites

The source set was derived by following `cn.srv0.sshinjector.*` imports from the three test files,
then adding the same-package collaborators the tests use without imports (`RoutingTableStore`,
`RoutingRuleEditor`, `RoutingRuleText`, `ExitRuleParser`, `ExitRule`, `ExitRuleText`,
`SimpleRoutingPolicy`, `CidrRoute`, `LogLevel`, `LogLine`, `AppLogHub`, `AppMetrics`).

- **38 real source files** + **2 stubs** = 40 files, compiled in a single `kotlinc` invocation.
- Compile command: `java -cp <compiler jars> org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib
  -nowarn -jvm-target 17 -classpath <libs:android.jar:R.jar> -d out <40 files>`
- **Compile result: exit 0, 381 `.class` files.** (`-jvm-target 17` is required: mockito-kotlin
  inline functions are built with JVM target 11 and cannot be inlined into 1.8 bytecode.)
- Run: `java [-ea] -cp out:<libs>:android.jar:R.jar org.junit.runner.JUnitCore <suite>`
  (`-ea` matches Gradle's default assertion-enabled test JVM; both modes were run.)

## Results table

| Suite | Compile | Tests | Failures | First failure | Repeat runs |
|---|---|---|---|---|---|
| `cn.srv0.sshinjector.domain.usecase.ServerRepositoryTest` | OK | 18 | 0 | none | 3/3 OK, plus 1 `-ea` OK |
| `cn.srv0.sshinjector.domain.vpn.routing.RoutingRuleEditorTest` | OK | 5 | 0 | none | 3/3 OK, plus 1 `-ea` OK |
| `cn.srv0.sshinjector.domain.vpn.routing.RoutingTableStoreTest` | OK | 5 | 0 | none | 3/3 OK, plus 1 `-ea` OK |

Total: 28 tests, 0 failures, 0 errors, 0 skipped. Wall time per suite ≈ 0.6–1.0 s.

## Failures

None. There is no first failure to report: every suite compiled and passed on every run, including
the two concurrency-heavy suites (`concurrent upserts must not lose either rule`,
`reset is serialized after an in flight refresh and is not overwritten`,
`concurrent refreshes publish one complete snapshot, never a mix`).

## Limitations

- **Subset compile, not the full module.** Only the transitive closure of these three suites
  (38 main/test files) was compiled, not all main sources. Type-checking is complete for that
  closure, but cross-cutting breakage elsewhere in the module would not be detected here.
- **Two documented stubs** (the only ones):
  - `domain/vpn/DnsInterceptor.kt` → stub with just `DnsTransport` (the four constants
    `REMOTE/SYSTEM/WHITELIST/DOMAIN_SPLIT`, verbatim copy of the real declaration). Needed because
    `DnsTransportPolicy.kt` references the enum for `DNS_MODE_REMOTE`, and the real DnsInterceptor
    drags in the whole data plane.
  - `domain/usecase/VpnController.kt` → stub class whose companion reproduces, with identical
    signatures and defaults, the two log forwards `appLog` / `appLogThrottled` and delegates to the
    **real** `AppLogHub`. `RoutingTableStore` references them only in its read-failure branch.
  - Neither stub participates in any assertion of these suites; no routing, repository or
    concurrency logic was stubbed.
- **`R.jar` is a previous AGP build artifact**, not regenerated from the current `res/` (no
  `aapt2` step here). It is only needed for the `@StringRes` labels in `DomainModels.kt`, which are
  unrelated to these suites' assertions.
- **`kotlin-reflect` version skew**: the only cached version is 2.3.20 while stdlib is 2.4.20. It was
  required at runtime (Mockito/Kotlin mocking failed without it), and everything ran clean, but the
  exact combination is not the one Gradle resolves.
- **`kotlinx-coroutines-android` was not put on the runtime classpath.** `MainDispatcherRule`
  installs its own `TestDispatcher`; without the Android artifact, `Dispatchers.Main` is never
  backed by a stub `Looper` (which would throw `RuntimeException("Stub!")`).
- **`android.jar` is the stub platform jar** (same as Gradle unit tests use). Any real Android API
  call would throw; these suites only mock Android-backed types (`Context`, DAOs) and never invoke
  them.
- **No Gradle resource processing, KSP or Hilt codegen**, hence the stubs above. No packaging, no
  lint, no detekt.
- Concurrency tests are timing-based; 4 green runs each are evidence, not proof, of absence of
  flakiness.

## Verdict

- `ServerRepositoryTest`: **PASS** (18/18)
- `RoutingRuleEditorTest`: **PASS** (5/5)
- `RoutingTableStoreTest`: **PASS** (5/5)

**Real bug found: none.**
