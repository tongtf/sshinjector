# Pure suite verification 161 · stream S32 (`AdBlockSettingsViewModelTest`)

> 2026-12-23 flow-logic wave, read-only verification stream: no Gradle, no source/test/script/CI/other-doc
> changes (this file is the only write), no git writes. All build artifacts live outside the repo in
> `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-161`
> (`build.sh`, `deps-all.txt`, `deps.txt`, `fresh-sources.txt`, `logs/compile-fresh.log`, `logs/run-junit.log`).
> Source snapshot = the workspace at execution time, HEAD `24d0287` plus in-flight edits from concurrent
> streams (both the ViewModel and its test are modified relative to HEAD).

## Toolchain

Every piece comes from the local Gradle cache, the previous Gradle build output, or the installed
Android SDK; nothing was downloaded and Gradle was not started:

| Piece | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Stdlib under test | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Coroutines | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 (as in `app/build.gradle.kts`) |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mocking | `org.mockito.kotlin:mockito-kotlin` / `org.mockito:mockito-core` (inline mock maker) + byte-buddy 1.14.15 + objenesis 3.3 | 5.4.0 / 5.12.0 |
| Android API (compile) | `platforms/android-37.0/android.jar` | compileSdk 37 |
| Android API (runtime) | AGP's mockable `android.jar` (`~/.gradle/caches/9.5.0/transforms/3588a8f6…/transformed/android.jar`), mirroring `testOptions.unitTests.isReturnDefaultValues = true` | last build |
| Dependency classpath | 135 jars re-derived from the current unit-test lint model `app/build/intermediates/unit_test_lint_model/debug/generateDebugUnitTestLintModel/debug-artifact-libraries.xml` (17:56; every coordinate exists, set identical to the earlier stream-42 snapshot) | last build |
| Generated classes | `R.jar` (`app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar`, 12-23 14:05) | last build |
| Collaborator classes | previous Gradle main-source output (`app/build/intermediates/classes/debug/transformDebugClassesWithAsm/dirs`, 12-23 16:43) | last build |

Extra jars needed only by the compiler process itself (not on the classpath of the code under test):
`kotlin-script-runtime 2.4.20`, `kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`,
`org.jetbrains:annotations 23.0.0`, `kotlinx-coroutines-core-jvm 1.10.1`.

Compile flags aligned with `app/build.gradle.kts`: `-no-stdlib -no-reflect -jvm-target 17
-opt-in=kotlin.RequiresOptIn -Xfriend-paths=<last-build-main-classes>` (the last flag reproduces the
Gradle unit-test friend-module visibility, needed because the test calls `internal`
`AppLogHub.resetForTest`).

`kotlinx-coroutines-android` was deliberately excluded from the classpath: with a JVM `android.jar`
its `Dispatchers.Main` factory cannot initialize, and `MainDispatcherRule` installs the
`StandardTestDispatcher` via `Dispatchers.setMain`. No production class was stubbed or trimmed; the
only hand-written stand-in is a no-op `android.util.Log` (same signatures as the framework class,
placed before `android.jar` at runtime).

Steps (two-phase within one compile call + one run):

1. Fresh compile of exactly three files from the current workspace: `AdBlockSettingsViewModel.kt`
   (the production file under test), `testing/MainDispatcherRule.kt` and
   `AdBlockSettingsViewModelTest.kt` → `classes-fresh`: **exit 0, empty compile log (0 errors,
   0 warnings), 73 class files**.
2. `java -cp <Log-stub:classes-fresh:last-build-main:stdlib:deps:mockable-android.jar:R.jar>
   org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.screen.settings.AdBlockSettingsViewModelTest`.

## Suite

| Test class | Production source under test (current workspace text) | Dependency surface |
|---|---|---|
| `cn.srv0.sshinjector.ui.screen.settings.AdBlockSettingsViewModelTest` | `ui/screen/settings/AdBlockSettingsViewModel.kt` (fresh-compiled; sha256 prefix `9a79929c8903e187`) | JUnit + coroutines-test + Mockito(kotlin); `SettingsDataStore` and `AdBlockManager` mocked (final Kotlin classes via the inline mock maker), real singletons (`AppLogHub`, `AppMetrics`), real `VpnController.appLogThrottled` log sink, infrastructure `MainDispatcherRule` (`StandardTestDispatcher`, virtual time) |

Coverage (per the suite's own sections): initial store mirroring; blank/failed initial load and the
blank-save protection; rule save trimming and `null` persistence; reset-to-default; refresh-interval
clamping; remote URL save+refresh (no URL validation); remote state/text mirroring; search counting,
case-insensitive matching and the 200-line preview cap; no ViewModel-side de-duplication; write
failures contained as `saveFailed` + one throttled WARNING, cleared by the next success; warning
throttling per 10s window; cancellation rethrown and not reported as a failure; and completion order
never overriding start order (the `writeSequence` start ticket, two directions).

The suite contains exactly **26** `@Test` methods (counted in the source, matching the expected
count), no `@Ignore`, no `Assume.`, no dynamic filtering; JUnit executed 26.

## Results

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `AdBlockSettingsViewModelTest` | OK (exit 0, 0 diagnostics) | 26 | 0 | 0 | 0 | PASS — `OK (26 tests)` |

Three independent runs, all identical: `OK (26 tests)` in 0.703s, 0.84s and 0.794s (virtual time; the
0.7–0.8s is JVM/Mockito startup, not test waiting). The JDK one-liner about shared classes with an
appended bootstrap classpath is a JVM note, not a failure.

Extra discriminating-power check (not part of the required run, no repo writes): the suite was
re-run with the **last Gradle build's** `AdBlockSettingsViewModel` (16:43, which `javap` shows has no
`writeSequence` field) placed ahead of the fresh classes. Exactly the two section-8 ticket tests
failed (`Tests run: 26, Failures: 2`), and nothing else did — so the suite genuinely exercises the
current workspace code, and the ticket tests have real judgment power rather than passing vacuously.

## Failures

None in the required configuration. 0 failures / 0 errors / 0 skipped, so there is no "first failure".
(In the negative control described above the first failure was
`slow failing earlier write cannot flag failure after a fast successful later write`, which is the
expected outcome against the pre-ticket implementation.)

## Limitations

- **Hybrid build**: only the three files above were freshly compiled from the workspace. Every
  collaborator (`SettingsDataStore`, `AdBlockManager`/`AdBlockRemoteState`, `AppLogHub`, `AppMetrics`,
  `LogLevel`, `VpnController` and the AndroidX/Hilt/Room surface behind them) was linked from the
  last Gradle build output (16:43) instead of being recompiled. Their source mtimes all predate that
  build (SettingsDataStore 12-05, AdBlockManager 12-09, AppLogHub 12-23 11:38, AppMetrics 12-22,
  VpnController 12-23 15:53), but this was not byte-verified; if any of them changed after 16:43 the
  run would not see it. The ViewModel is the owned file and is current.
- **Concurrent workspace snapshot**: results describe the working tree at execution time (HEAD
  `24d0287` + in-flight edits by other streams), not a commit. Snapshot hashes (sha256 prefix):
  `AdBlockSettingsViewModel 9a79929c8903e187` / `AdBlockSettingsViewModelTest 2733e72934544a19` /
  `MainDispatcherRule 6b7e185b8b9c334e`. A different checkout may differ.
- **No Gradle**: the classpath is a snapshot of a previous build's resolved unit-test graph, not a
  live resolution. No KSP/Hilt/Room code generation ran; `R` is the cached `R.jar` from the last
  build, not regenerated from the current `res/` tree.
- **JVM, not Android**: macOS JDK 17.0.20.1, no Robolectric, no device. The mockable `android.jar`
  returns defaults, `android.util.Log` is a no-op stub, and `kotlinx-coroutines-android` is absent so
  `Dispatchers.Main` is the test dispatcher installed by `MainDispatcherRule` — normal JVM unit-test
  semantics, not device behavior.
- **Mocked boundary**: `SettingsDataStore` and `AdBlockManager` are Mockito mocks, so their real
  DataStore/IO behavior is out of scope; the run verifies the ViewModel's logic against the mocked
  contract.
- Timings are wall clock; the suite itself runs on virtual time (`StandardTestDispatcher`), and the
  three identical runs suggest no timing flakiness.
- No coverage, mutation testing, ktlint/detekt/lint gates were run, and this says nothing about the
  rest of the repository's tests.

## Verdict

- `AdBlockSettingsViewModelTest`: **PASS** (26/26, three runs identical; negative control fails exactly the two ticket tests as expected).
- Real bug found: **none**.
