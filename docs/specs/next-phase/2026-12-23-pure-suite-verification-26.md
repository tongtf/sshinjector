# Pure suite verification 26: DomainStatsStoreTest + AppUsageStoreTest + RoomAppUsagePersistenceTest

Stream 18 (flow-logic wave), read-only verification stream.
Date: 2026-12-23. Workspace: `/Users/tongtengfei/workspace/sshinjector`.

## Toolchain

Hand-assembled from the local Gradle cache; no Gradle, no `gradlew`, no network:

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17.0.20.1 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable-2.4.20.jar` (run as `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) |
| Compiler runtime deps | `kotlin-stdlib-2.4.20.jar`, `kotlin-script-runtime-2.4.20.jar`, `kotlin-reflect-2.3.20.jar`, `kotlinx-coroutines-core-jvm-1.10.1.jar`, `trove4j-1.0.20200330.jar`, `annotations-23.0.0.jar` |
| Kotlin stdlib (target) | `kotlin-stdlib-2.4.20.jar` |
| Coroutines | `kotlinx-coroutines-core-jvm-1.10.1.jar` |
| Coroutines test | `kotlinx-coroutines-test-jvm-1.10.1.jar` (for `runTest` / `StandardTestDispatcher` / `advanceUntilIdle`) |
| Test framework | `junit-4.13.2.jar` + `hamcrest-core-1.3.jar` |
| Injection annotations | `javax.inject-1.jar` (`@Inject`/`@Singleton`) |
| Room annotations | `room-common-jvm-2.8.4.jar` (the real annotation jar, same version as the build) |
| AndroidX annotations | `annotation-jvm-1.9.1.jar` (pulled in by the Room annotations) |

**No stubs were needed.** Unlike streams that had to stub `android.util.Log`, `R` or
`VpnController`, the eight production files in this compile set never touch the Android
framework at runtime: the only Android-facing types are Room annotations, and the real
`room-common-jvm` jar supplies them (annotations have no runtime effect for these tests).
There is no mockable `android.jar` on the classpath and no `returnDefaultValues` equivalent.

Compile command (essence):

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@17 java \
  -cp kotlin-compiler-embeddable-2.4.20.jar:kotlin-stdlib-2.4.20.jar:kotlin-script-runtime-2.4.20.jar:kotlin-reflect-2.3.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:trove4j-1.0.20200330.jar:annotations-23.0.0.jar \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -jvm-target 17 \
  -classpath <runtime CP below> -d <tmp>/out <sources below>
```

Runtime classpath: `kotlin-stdlib-2.4.20.jar`, `kotlinx-coroutines-core-jvm-1.10.1.jar`,
`kotlinx-coroutines-test-jvm-1.10.1.jar`, `junit-4.13.2.jar`, `hamcrest-core-1.3.jar`,
`javax.inject-1.jar`, `room-common-jvm-2.8.4.jar`, `annotation-jvm-1.9.1.jar`.

Run command (essence):

```bash
java -cp <tmp>/out:<runtime CP> org.junit.runner.JUnitCore \
  cn.srv0.sshinjector.domain.vpn.DomainStatsStoreTest \
  cn.srv0.sshinjector.domain.vpn.AppUsageStoreTest \
  cn.srv0.sshinjector.data.local.RoomAppUsagePersistenceTest
```

All compilation output and scratch files live outside the repo in
`/private/var/folders/mj/.../T/opencode/verify-26/`; the repository was not modified.

## Suites

The three suites are real, unmodified test sources:

- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/DomainStatsStoreTest.kt`
- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/AppUsageStoreTest.kt`
- `app/src/test/java/cn/srv0/sshinjector/data/local/RoomAppUsagePersistenceTest.kt`

Real production sources compiled with them:

- `domain/vpn/DomainStatsStore.kt` (`CloseKind`, `DomainStatSnapshot`)
- `domain/vpn/AppUsageStore.kt`, `AppUsagePersistence.kt` (`AppUsageDelta` / `AppUsageDailyRow` / `TrimOutcome` / `AppLimitOverride`), `ResourceLimits.kt`
- `domain/model/ResourceProfile.kt` (`AppCategory`, `ProfileLimits`, `CategoryQuota`, `ResourceTier`)
- `data/local/RoomAppUsagePersistence.kt`, `data/local/dao/AppUsageDao.kt` (+ `AppUsageTrimResult`), `data/local/entity/AppUsageEntities.kt`

Compilation succeeded on the first attempt (one shared invocation, 103 class files emitted).
The only compiler diagnostic is one warning in a **test** source:

```
AppUsageStoreTest.kt:212:43: warning: the corresponding parameter in the supertype
'AppUsagePersistence' is named 'rows'. This may cause problems when calling this
function with named arguments.
        override suspend fun upsertLimits(overrides: List<AppLimitOverride>) = Unit
```

(No production-source warnings.)

## Results

| Suite | Compile | Tests | Failures | Errors | Skipped | JUnit time | Result |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `DomainStatsStoreTest` | success (shared invocation) | 29 | 0 | 0 | 0 | 0.328 s | PASS (`OK (29 tests)`) |
| `AppUsageStoreTest` | success (shared invocation) | 29 | 0 | 0 | 0 | 0.369 s | PASS (`OK (29 tests)`) |
| `RoomAppUsagePersistenceTest` | success (shared invocation) | 14 | 0 | 0 | 0 | 0.074 s | PASS (`OK (14 tests)`) |
| all three together | exit 0 | 72 | 0 | 0 | 0 | 0.454 s | PASS (`OK (72 tests)`) |

Test counts match the source (`@Test` occurrences: 29 + 29 + 14 = 72).
The combined run was repeated three more times: `OK (72 tests)` every time
(0.328 / 0.329 / 0.359 s), so the two concurrency tests
(`DomainStatsStoreTest.concurrent recordClose does not lose updates`,
`AppUsageStoreTest.concurrent recordClose and limit writes lose no updates`)
were stable across four runs.

## Failures

None. No test failed in any run, so there is no first failure to report.

## Limitations

- Single machine (macOS/darwin, Apple Silicon, JDK 17), four runs total; no stress or repetition campaign.
- The hand-assembled toolchain may differ subtly from the Gradle build's exact compiler flags, though both use Kotlin 2.4.20 and JDK 17.
- `RoomAppUsagePersistenceTest` only locks the port ↔ DAO/entity mapping and delegation; real Room code generation, SQL accumulation semantics and SQLite behaviour are explicitly out of scope (verified by instrumented regression in the project, not here).
- The Room annotations are the real ones but only used at compile time; no Room processor runs, so no generated DAO implementation exists (the suites use hand-written fakes, as designed).
- `AppUsageStoreTest` reads the wall clock (`LocalDate.now()`), so it assumes the machine date is inside the retention window; it passed on 2026-12-23.
- No Android runtime behaviour is exercised (none of these sources touch it).
- The working tree was being modified by other concurrent streams, so the compiled production sources are the working-tree state at run time (2026-12-23), not necessarily `HEAD`.

## Verdict

- `DomainStatsStoreTest`: **PASS** (29/29).
- `AppUsageStoreTest`: **PASS** (29/29).
- `RoomAppUsagePersistenceTest`: **PASS** (14/14).
- Real bug found: **none** in the production sources covered by these suites.
