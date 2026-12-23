# Pure JVM suite verification · stream L144 (`SettingsVpnSettingsStoreTest` / `SettingsLastServerStoreTest` / `ConvertersTest`)

> 2026-12-23 resource-leak wave, read-only verification stream: no Gradle, no source/test/script/CI/AGENTS.md/other-doc
> edits (this file excepted), no git writes. The workspace was compiled as-is; nothing was copied back into the repo.
> Artifacts live outside the repo: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l144-verify`.
> HEAD is `391efd8`; the working tree is dirty (other streams' uncommitted changes), so the hashes below are the
> authoritative record of what was verified.

Files under verification and their direct production sources (SHA-256, first 16 hex):

| File | SHA-256 | git status |
|---|---|---|
| `app/src/test/.../data/local/SettingsVpnSettingsStoreTest.kt` | `7bfa181328934936` | modified (uncommitted) |
| `app/src/test/.../data/local/SettingsLastServerStoreTest.kt` | `feb42f2d6e465605` | modified (uncommitted) |
| `app/src/test/.../data/local/converter/ConvertersTest.kt` | `5fa9558747c94fa1` | clean |
| `app/src/main/.../data/local/SettingsVpnSettingsStore.kt` | `24376edc427b4f9e` | clean |
| `app/src/main/.../data/local/SettingsLastServerStore.kt` | `d9d373b27c6a16e7` | clean |
| `app/src/main/.../data/local/converter/Converters.kt` | `8b1f84837935af91` | clean |
| `app/src/main/.../data/local/preferences/SettingsDataStore.kt` | `e04f3f0832d2dd73` | clean |
| `app/src/main/.../data/local/entity/Entities.kt` (`DnsMode`) | `f1e019171ff91da2` | clean |
| `app/src/main/.../domain/usecase/VpnSettingsStore.kt` | `f319564c4a03b8b9` | clean |
| `app/src/main/.../domain/repository/LastServerStore.kt` | `97195475a4aa0e1b` | clean |
| `app/src/main/.../domain/vpn/DnsTransportPolicy.kt` (`DNS_MODE_REMOTE`) | `168ab2cde68438ae` | clean |

## Toolchain

Everything comes from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1/`) and the local Android SDK.
No network access, no Gradle daemon, no `gradlew`.

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Kotlin stdlib | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Coroutines | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` (matches `app/build.gradle.kts`) | 1.10.1 / 1.10.1 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `mockito-kotlin` / `mockito-core` / `byte-buddy`(+agent) / `objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| Runtime only | `org.jetbrains.kotlin:kotlin-reflect` (only cached version; stdlib is 2.4.20) | 2.3.20 |
| Android API stub | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| Production deps | `datastore{,-core,-preferences,-preferences-core}` classes.jar, `hilt-android` classes.jar (for `@ApplicationContext`), `javax.inject`, `room-common-jvm` (Room annotations), `androidx.annotation` | 1.2.1 / 2.60.1 / 1 / 2.8.4 / 1.9.1 |

The compiler process classpath additionally needs `kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`,
`trove4j 1.0.20200330`, `org.jetbrains:annotations 23.0.0` and `kotlinx-coroutines-core-jvm 1.10.2`.

Compile flags mirror `app/build.gradle.kts`: `-no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn`.
The tests and the production sources are compiled in the same module invocation, so `internal` declarations
(`DNS_MODE_REMOTE`, `SettingsDataStore.KEY_*`) are visible without `-Xfriend-paths`.

**Stub (only one, outside the repo):** `domain/vpn/DnsInterceptor.kt` → a class containing only the nested
`DnsTransport` enum, copied verbatim from `DnsInterceptor.kt:157-162` (`REMOTE/SYSTEM/WHITELIST/DOMAIN_SPLIT`).
`SettingsDataStore.dnsMode` defaults to `DNS_MODE_REMOTE`, declared in the real `DnsTransportPolicy.kt`, which
references `DnsInterceptor.DnsTransport`; the real `DnsInterceptor` drags in the entire data plane
(`VpnController`, `DomainListManager`, dnsjava, …). Same precedent as streams L7/L132. No `Log`, `R` or
`VpnController` stub was needed: none of these suites touches them.

## Suites

| Test class | Tests (`@Test`) | Production surface exercised | Dependencies |
|---|---|---|---|
| `cn.srv0.sshinjector.data.local.SettingsVpnSettingsStoreTest` | **12** | `SettingsVpnSettingsStore` (pure delegation to `SettingsDataStore`): every flow property must be the *same* instance (no extra `map`), same-named getter, write arguments unchanged; `verifyNoMoreInteractions` per test | JUnit, coroutines-test, Mockito(kotlin), real `SettingsDataStore`, real `VpnSettingsStore` |
| `cn.srv0.sshinjector.data.local.SettingsLastServerStoreTest` | **7** | `SettingsLastServerStore`: flow pass-through incl. `null`, later updates not mapped to 0, `clearLastServerId` = one delete call and never `setLastServerId(0)`, boundary longs unchanged | JUnit, coroutines-test, Mockito(kotlin), real `SettingsDataStore`, real `LastServerStore` |
| `cn.srv0.sshinjector.data.local.converter.ConvertersTest` | **5** | `Converters` (Room `@TypeConverter`): date ↔ epoch millis (incl. null), every `DnsMode` round-trips by name, unknown name throws `IllegalArgumentException` | JUnit, real `DnsMode` from `Entities.kt` |

No `@Ignore` and no `Assume.` in any of the three files, so nothing can be silently skipped.

## Results

Two independent compiles, each in one module invocation:

1. **Converters group**: `Converters.kt` + `Entities.kt` + `ConvertersTest.kt` → 6 classes, **exit 0, 0 errors,
   0 warnings**.
2. **Settings group**: `DnsInterceptor` enum slice + `DnsTransportPolicy.kt` + `SettingsDataStore.kt` +
   `VpnSettingsStore.kt` + `LastServerStore.kt` + `SettingsVpnSettingsStore.kt` + `SettingsLastServerStore.kt` +
   the two test files → 226 classes, **exit 0, 0 errors, 0 warnings**.

Runs: `java -Djdk.attach.allowAttachSelf=true -cp <classes:libs:android.jar> org.junit.runner.JUnitCore <class>`
(the flag feeds Mockito 5's inline mock maker, which needs the instrumentation agent; the JVM prints the harmless
`Sharing is only supported for boot loader classes…` warning at attach time). Two rounds, each an independent JVM.

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `ConvertersTest` | OK | 5 | 0 | 0 | 0 | PASS — `OK (5 tests)`, 0.003s / 0.004s, exit 0 |
| `SettingsVpnSettingsStoreTest` | OK | 12 | 0 | 0 | 0 | PASS — `OK (12 tests)`, 0.478s / 0.509s, exit 0 |
| `SettingsLastServerStoreTest` | OK | 7 | 0 | 0 | 0 | PASS — `OK (7 tests)`, 0.492s / 0.613s, exit 0 |
| **Total** | OK | **24** | **0** | **0** | **0** | **PASS** |

Executed counts match the `@Test` counts exactly (5 / 12 / 7 = 24); both rounds agree.

**Mutation self-check** (on copies in the artifact dir, never in the repo; each mutated file recompiled alone
against the already-built classes and prepended to the classpath):

| Mutation | Result |
|---|---|
| `Converters.toDnsMode` → `name?.let { DnsMode.REMOTE }` (silently maps unknown) | `ConvertersTest`: `Tests run: 5, Failures: 2` — first failure: `every dns mode round trips by name`; also `unknown dns mode name fails fast instead of silently mapping` |
| `SettingsVpnSettingsStore.adBlockEnabled` → `settings.autoOptimize` | `SettingsVpnSettingsStoreTest`: `Tests run: 12, Failures: 1` — `adBlockEnabled exposes the exact settings flow` |
| `SettingsLastServerStore.clearLastServerId` → `settings.setLastServerId(0L)` | `SettingsLastServerStoreTest`: `Tests run: 7, Failures: 2` — first failure: `clearLastServerId delegates exactly once`; also `write then read then clear keeps the key semantics` |

## Failures

None. There is no first failure to report: all three suites compiled and passed on every run.

## Limitations

- **JVM only**: macOS + JDK 17, not ART/Android. `android.jar` is the stub platform jar; any real Android API call
  would throw. These suites only use `Context` as a mocked-type reference and never invoke it.
- **`SettingsDataStore` is compiled for real but only mocked at runtime**: the suites verify the delegation
  contract of the two B2 adapters, not DataStore itself (key names, defaults, `edit` atomicity are not executed).
  Its 506-line production body was type-checked, nothing more.
- **`DnsInterceptor` is an enum-only slice**: `DnsTransportPolicy.dnsTransportFor` is compiled but never exercised;
  only the `DNS_MODE_REMOTE` constant used by `SettingsDataStore`'s default matters here.
- **`kotlin-reflect` version skew**: only 2.3.20 is cached while stdlib is 2.4.20; needed at runtime by Mockito's
  inline mock maker. This is a harness compromise, not a production dependency.
- **Dirty working tree**: HEAD `391efd8` plus other streams' uncommitted changes; this report is only accountable
  for the hashes above. Re-run if the files change.
- **No Gradle tasks, no coverage, no ktlint/detekt/lint**: evidence is the `JUnitCore` console summary only.
  The mutation checks are a reliability sanity check, not a full mutation run.
- **Mockito inline agent self-attach** is enabled by `-Djdk.attach.allowAttachSelf=true`; this is a JVM test-harness
  detail (it prints a CDS warning), not a behavior change.

## Conclusion

- `ConvertersTest`: **PASS** (5/5)
- `SettingsVpnSettingsStoreTest`: **PASS** (12/12)
- `SettingsLastServerStoreTest`: **PASS** (7/7)

**24/24 PASS** across two independent runs; one targeted mutation per suite was caught by the corresponding
suite. **No real bug found** within this JVM scope.
