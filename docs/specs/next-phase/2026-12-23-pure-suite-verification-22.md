# Pure suite verification 22 — `AppUsageStoreTest` + `LruStringMapTest`

Stream 267 (security/performance wave, read-only verification). Date: 2026-12-23.

Scope: compile and run
`app/src/test/java/cn/srv0/sshinjector/domain/vpn/AppUsageStoreTest.kt` and
`app/src/test/java/cn/srv0/sshinjector/domain/vpn/LruStringMapTest.kt`
against the real production sources, without Gradle.

## Toolchain

Everything came from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1`);
no Gradle, no network, no repo writes (all output went to a temp dir under
`$TMPDIR/opencode`).

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17.0.20.1 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable:2.4.20` (invoked as `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) |
| Kotlin stdlib | `kotlin-stdlib:2.4.20` |
| Coroutines | `kotlinx-coroutines-core-jvm:1.10.1` (matches `app/build.gradle.kts`) |
| Room annotations | `androidx.room:room-common-jvm:2.8.4` (`@Dao`/`@Query`/`@Upsert`/`@Entity`/`@ColumnInfo`/`@Index`/`@PrimaryKey` only) |
| javax.inject | `javax.inject:javax.inject:1` (`@Inject`/`@Singleton`) |
| Test framework | `junit:4.13.2` + `hamcrest-core:1.3` |
| Compiler runtime extras | `kotlinx-coroutines-core-jvm:1.10.1`, `org.jetbrains:annotations:13.0`, `kotlin-script-runtime:2.4.20`, `kotlin-daemon-embeddable:2.4.20`, `trove4j:1.0.20200330` (the embedded 2.4.20 compiler needs all of these on its own classpath) |

## Suites

Production sources compiled (8 files):

- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/AppUsageStore.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/LruStringMap.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/AppUsagePersistence.kt` (port + `AppUsageDelta`/`AppUsageDailyRow`/`AppLimitOverride`)
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/ResourceLimits.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/model/ResourceProfile.kt` (`AppCategory`, `CategoryQuota`, `ProfileLimits`, `ResourceTier`; transitive dependency of the two above)
- `app/src/main/java/cn/srv0/sshinjector/data/local/RoomAppUsagePersistence.kt`
- `app/src/main/java/cn/srv0/sshinjector/data/local/dao/AppUsageDao.kt`
- `app/src/main/java/cn/srv0/sshinjector/data/local/entity/AppUsageEntities.kt`

Test sources (2):

- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/AppUsageStoreTest.kt`
- `app/src/test/java/cn/srv0/sshinjector/domain/vpn/LruStringMapTest.kt`

Stubs: **none needed**. All `javax.inject` and Room annotations resolved from real cached
jars, and no Android/Hilt class is reached from this subset (no `android.util.Log` usage,
no `Context`, no Room runtime). Nothing was stubbed or replaced.

Compilation was done in two steps, like the app module's own main/test split: production
sources first (8 files, exit 0, silent, 39 class files), then the tests against them with
`-Xfriend-paths=<main classes>` so that `internal LruStringMap` stays visible to the test
source across the compilation boundary (Gradle passes the same friend path for test
compilations). Test compile: exit 0 with one warning only —
`AppUsageStoreTest.kt:179` `FakePersistence.upsertLimits(overrides: …)` renames the
supertype parameter `rows` (harmless, only affects named-argument calls).

## Results

| Suite | Compile | Tests executed | Failures | Errors | Skipped | Run exit |
| --- | --- | --- | --- | --- | --- | --- |
| `AppUsageStoreTest` | OK | 25 (25 `@Test` in source) | 0 | 0 | 0 | 0 |
| `LruStringMapTest` | OK | 5 (5 `@Test` in source) | 0 | 0 | 0 | 0 |

Executed via `org.junit.runner.JUnitCore`, each suite in its own JVM.
Test counts match the source exactly (no ignored or silently skipped cases).

Stability: each suite ran 6 times in total (initial run + 5 repeats), all
`OK (25 tests)` / `OK (5 tests)`. The repeats matter because
`LruStringMapTest` depends on `System.nanoTime()` ordering and one
`AppUsageStoreTest` case is concurrent (8 coroutines x 100 `recordClose`).

## Failures

None. No first failure to report.

## Limitations

- Only the 8 production files listed above were compiled. The real Room-generated DAO
  implementation and Hilt wiring were not exercised; `AppUsageDao` is present only as the
  annotation-bearing interface, and the tests use their own `FakeDao`/`FakePersistence`.
  So this run validates `AppUsageStore`'s merge/retention/flush semantics against its port,
  not the SQL semantics of the `@Query` strings (that needs an Android/Room runtime).
- `AppUsageStoreTest` pokes private fields (`lastRetentionDay`, `trimBacklog`) via reflection.
  That works on JDK 17 (unnamed module) and behaves the same on Android, but Android was not
  part of this run.
- No Android runtime: these sources are pure JVM (`java.time`, `ConcurrentHashMap`,
  kotlinx-coroutines), so nothing Android-specific was verified.
- No Gradle means no ktlint/detekt/lint gates and no JaCoCo coverage; this is a
  compile-and-execute check only.
- Compiler (2.4.20), coroutines (1.10.1) and JUnit (4.13.2) versions match what the project
  resolves, but the exact dependency graph was not resolved by Gradle, so a version mismatch
  elsewhere in the module would not be caught here.

## Verdict

- `AppUsageStoreTest`: **PASS** (25/25 tests green against the real `AppUsageStore`,
  `ResourceLimits`, `RoomAppUsagePersistence` and entity/DAO sources).
- `LruStringMapTest`: **PASS** (5/5 tests green against the real `LruStringMap`).
- **No real bug found** in `AppUsageStore` or `LruStringMap` by these suites.
