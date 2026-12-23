# Pure JVM suite verification · stream L155 (`SettingsViewModelTest` / `MemoryColorLevelTest` / `ByteSizeTextTest` / `FormatTimeTest`)

> 2026-12-23 resource-leak wave, read-only verification stream: no Gradle, no source/test/script/CI/AGENTS.md/other-doc
> edits (this file excepted), no git writes. The workspace was compiled as-is; nothing was copied back into the repo.
> Artifacts live outside the repo: `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream-l155-verify`.
> HEAD is `391efd8`; the working tree is dirty (418 uncommitted entries from other streams), so the hashes below are
> the authoritative record of what was verified.

Files under verification and their direct production sources (SHA-256, first 16 hex):

| File | SHA-256 | git status |
|---|---|---|
| `app/src/test/.../ui/screen/settings/SettingsViewModelTest.kt` | `cb594e8b328ee6ed` | modified (uncommitted) |
| `app/src/test/.../ui/screen/dashboard/MemoryColorLevelTest.kt` | `3b9c6d810a446eb5` | clean |
| `app/src/test/.../ui/component/ByteSizeTextTest.kt` | `3e679aacc89370a9` | clean |
| `app/src/test/.../ui/component/FormatTimeTest.kt` | `fe6cead53e4d349a` | clean |
| `app/src/main/.../ui/screen/settings/SettingsViewModel.kt` | `4da7856d767d8949` | modified (uncommitted) |
| `app/src/main/.../ui/screen/dashboard/DashboardColors.kt` (`memoryColorLevel`) | `0aa9c6be7225dd3b` | clean |
| `app/src/main/.../ui/viewmodel/MainViewModel.kt` (`RatioLevel`, `ratioLevel`, `dnsModeLabel`, `nextDnsMode`) | `9e59df6f16887c0d` | modified (uncommitted) |
| `app/src/main/.../ui/component/ByteSizeText.kt` | `ecc9a476084299c6` | clean |
| `app/src/main/.../ui/component/SettingsStatusRow.kt` (`formatTime`) | `9fcbb2f253b3423d` | clean |

## Toolchain

Everything comes from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1/`) and the local Android SDK.
No network access, no Gradle daemon, no `gradlew`.

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Compose compiler plugin | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` (`-Xplugin`) | 2.4.20 |
| Kotlin stdlib | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Coroutines (code under test + tests) | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 / 1.10.1 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mock | `mockito-kotlin` / `mockito-core` / `byte-buddy`(+agent) / `objenesis` | 5.4.0 / 5.12.0 / 1.14.15 / 3.3 |
| Android API stub (compile) | `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` | compileSdk 37 |
| Android API stub (runtime) | AGP's mockable `android.jar` (`~/.gradle/caches/9.5.0/transforms/3588a8f6…/transformed/android.jar`), mirroring `testOptions.unitTests.isReturnDefaultValues = true` | AGP 9.3.1 |
| Dependency classpath | Resolved debug-unit-test graph from `app/build/intermediates/incremental/lintAnalyzeDebugUnitTest/debug-artifact-dependencies.xml`: 95 compile jars / 120 runtime jars (AARs unpacked to `classes.jar`) | — |

The compiler process classpath additionally needs `kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`,
`trove4j 1.0.20200330`, `org.jetbrains:annotations 23.0.0` and `kotlinx-coroutines-core-jvm 1.10.2`.

Compile flags mirror `app/build.gradle.kts`: `-no-stdlib -no-reflect -jvm-target 17 -opt-in=kotlin.RequiresOptIn`;
the test compile adds `-Xfriend-paths=<classes-main>` (Gradle unit tests are a friend module of main, so `internal`
declarations such as `formatBytes`, `memoryColorLevel` and `AppLogHub.resetForTest` stay visible).

**No production class was stubbed.** The only generated symbols are AGP outputs that already exist in this checkout:
`R` (the current debug `R.jar`, newer than every file under `res/`) and `BuildConfig` (the generated
`BuildConfig.java`, compiled with `javac`). The full main source set was compiled for real, so
`SettingsViewModel` and `MainViewModel` were exercised exactly as written, including their transitive types.

## Suites

| Test class | Tests (`@Test`) | Production surface exercised | Dependencies |
|---|---|---|---|
| `cn.srv0.sshinjector.ui.screen.settings.SettingsViewModelTest` | **16** | `SettingsViewModel`: StateFlow mirrors of `SettingsDataStore`, setter delegation, probe-URL accept/reject contract shared with `ProbeUrlValidator` (and parseability by the real `ConnectivityProber.parseEndpoint`), DNS-mode persistence + `ACTION_REBUILD` side effect, DNS-mode cycling/labels, 30s domain-stats poll with the 5s `WhileSubscribed` timeout; also a source-gate assertion over `SettingsSections.kt` | JUnit, coroutines-test, Mockito(kotlin) inline mock maker, real `SettingsDataStore`/`StatsSuggestionStore`/`DomainStatsStore`/`ProbeUrlValidator`/`ConnectivityProber`/`AppLogHub`/`AppMetrics`, `MainDispatcherRule` (`StandardTestDispatcher`, virtual time), mockable `android.jar` + `R.jar` at runtime |
| `cn.srv0.sshinjector.ui.screen.dashboard.MemoryColorLevelTest` | **3** | `DashboardColors.memoryColorLevel` + `MainViewModel.RatioLevel`/`ratioLevel`: MB conversion, GB→MB before comparing (the historical always-green bug), unparsable input never reports BAD | JUnit + Compose 1.12.0 / Material3 1.4.0 (compiled, not invoked) |
| `cn.srv0.sshinjector.ui.component.ByteSizeTextTest` | **4** | `ByteSizeText.formatBytes`/`formatMemorySize` golden tables (default precision, `kbDecimals = 0`) and exact unit boundaries | JUnit only |
| `cn.srv0.sshinjector.ui.component.FormatTimeTest` | **6** | `SettingsStatusRow.formatTime` golden table with fixed UTC + `en-US`, default time zone honoured, zero padding, pre-epoch and `Long.MAX_VALUE` timestamps | JUnit + Compose 1.12.0 / Material3 1.4.0 (compiled, not invoked) |

No `@Ignore` and no `Assume.` in any of the four files, so nothing can be silently skipped.

## Results

Two compiles:

1. **Main sources**: all 292 `app/src/main/java/**/*.kt` files against the 95-jar compile classpath +
   `android.jar` + `R.jar` + `BuildConfig` → **exit 0, 0 errors, 2 warnings** (platform-nullability notes in
   `PacketProcessor.kt`), **1636 class files**.
2. **Test sources**: `testing/MainDispatcherRule.kt` + the four suites against the runtime graph + `android.jar` +
   `classes-main` + `R.jar` → **exit 0, 0 errors, 0 warnings**, **30 class files**.

Runs: `java -Djdk.attach.allowAttachSelf=true -cp <runtime-minus-coroutines-android:mockable android.jar:R.jar:classes-main:classes-test> org.junit.runner.JUnitCore <class>`,
executed from the repository root (the `SettingsViewModelTest` source gate resolves `app/src/main/java/...` from
`user.dir`). Each suite ran in its own JVM, twice.

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `SettingsViewModelTest` | OK | 16 | 0 | 0 | 0 | PASS — `OK (16 tests)`, 1.409s / 0.762s(†), exit 0 |
| `MemoryColorLevelTest` | OK | 3 | 0 | 0 | 0 | PASS — `OK (3 tests)`, 0.007s, exit 0 |
| `ByteSizeTextTest` | OK | 4 | 0 | 0 | 0 | PASS — `OK (4 tests)`, 0.015s, exit 0 |
| `FormatTimeTest` | OK | 6 | 0 | 0 | 0 | PASS — `OK (6 tests)`, 0.020s, exit 0 |
| **Total** | OK | **29** | **0** | **0** | **0** | **PASS** |

(† The 0.762s figure belongs to the first JVM, which failed one test for a harness reason described below; the
green run took 1.409s.)

Executed counts match the `@Test` counts exactly (16 / 3 / 4 / 6 = 29); both rounds agree.

## Failures

None in the final runs. There is no first failure to report.

For the record, the first runtime attempt of `SettingsViewModelTest` failed 1/16:
`dns mode cycling wraps and labels resolve through the context` →
`java.lang.NoClassDefFoundError: cn/srv0/sshinjector/R$string` at `SettingsViewModelTest.kt:414`.
`R.jar` was on the compile classpath but had been left off the runtime classpath; adding it made all 16 pass.
This was a harness classpath omission, not a product assertion.

## Limitations

- **JVM only**: macOS + JDK 17, not ART/Android. `android.jar` is the stub platform jar; at runtime AGP's mockable
  jar returns defaults instead of throwing `Stub!`. No Robolectric, no instrumentation, no device.
- **No Gradle**: no KSP/Hilt/Room code generation and none of the quality gates (ktlint/detekt/lint/coverage/mutation).
  This verifies 4 suites (29 tests), not the rest of the ~950-test suite.
- **Compose is compiled but never executed**: `DashboardColors.kt` and `SettingsStatusRow.kt` need the Compose
  compiler plugin and Compose/Material3 AARs to compile; only their pure functions (`memoryColorLevel`, `formatTime`)
  are invoked.
- **Mockable `android.jar`**: framework method bodies return defaults (e.g. `Looper.getMainLooper()` is null).
  `kotlinx-coroutines-android` was excluded from the runtime classpath so `Dispatchers.Main` is the
  `TestDispatcher` installed by `MainDispatcherRule` — normal JVM unit-test semantics, not device behavior.
- **`R`/`BuildConfig` are AGP-generated, not hand-written**: `R.jar` is the current debug output and `BuildConfig`
  the generated Java file; resource content is never loaded, ids only need to exist.
- **Dirty working tree**: HEAD `391efd8` plus other streams' uncommitted changes (418 entries). Notably
  `SettingsViewModelTest.kt`, `SettingsViewModel.kt` and `MainViewModel.kt` are modified; the hashes above are what
  was compiled. Results may not match a different checkout.
- **Mockito inline agent self-attach** is enabled by `-Djdk.attach.allowAttachSelf=true`; the JVM prints the
  harmless CDS "Sharing is only supported for boot loader classes" warning.
- **No mutation testing**: green means the suites do not fail, not that every assertion is maximally sensitive.

## Conclusion

- `SettingsViewModelTest`: **PASS** (16/16)
- `MemoryColorLevelTest`: **PASS** (3/3)
- `ByteSizeTextTest`: **PASS** (4/4)
- `FormatTimeTest`: **PASS** (6/6)

**29/29 PASS** across two independent runs. **No real bug found** within this JVM scope.
