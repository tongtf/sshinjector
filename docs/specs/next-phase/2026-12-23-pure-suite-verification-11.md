# Pure suite verification 11 (stream 243)

Read-only verification: compile and run three UI/ViewModel suites against the real main sources
without Gradle. Nothing in the repository was modified except this report; all build output lives
outside the repo in `$TMPDIR/opencode/pure-suite-verify-11`.

## Toolchain

| Piece | Version / source |
| --- | --- |
| JDK | 17 (`/opt/homebrew/opt/openjdk@17`, OpenJDK 17.0.20.1) |
| Kotlin compiler | `kotlin-compiler-embeddable-2.4.20.jar` from the Gradle cache, driven directly as `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler` (no Gradle) |
| Compose compiler plugin | `kotlin-compose-compiler-plugin-embeddable-2.4.20.jar` (used only for the main-source compile) |
| Test runner | JUnit 4.13.2 (`org.junit.runner.JUnitCore`) + hamcrest-core 1.3 |
| Mocking | Mockito 5.12.0 (inline mock maker) + mockito-kotlin 5.4.0 (Byte Buddy 1.14.15, Objenesis 3.3) |
| Coroutines | kotlinx-coroutines-core / coroutines-test 1.10.1 |
| Android platform jar (compile) | `android-37.0/android.jar` from the Android command-line tools SDK |
| Android platform jar (runtime) | AGP's mockable `android.jar` (`~/.gradle/caches/9.5.0/transforms/3588a8f6.../transformed/android.jar`, the jar AGP produced for this project's unit tests), mirroring `testOptions.unitTests.isReturnDefaultValues = true` |
| Dependency classpath | Exact resolved debug-unit-test graph from `app/build/intermediates/incremental/lintAnalyzeDebugUnitTest/debug-artifact-dependencies.xml`: 95 compile jars / 120 runtime jars after extracting `classes.jar` from every cached AAR |
| Stubs | `R` regenerated from the cached `R.txt` (2739 symbols) plus the current `res/` tree because the cached `R.jar` predates the 12-23 sources (only `R.string` and `R.drawable` are referenced by main/test code: 851 strings, 118 drawables); `BuildConfig` compiled from the generated source. No Hilt/Android class stubs were needed |
| Working directory | `$TMPDIR/opencode/pure-suite-verify-11` (outside the repo) |

Compilation steps:

1. **Main sources** - all 290 `app/src/main/java/**/*.kt` files compiled fresh against the
   reconstructed classpath: exit 0, **0 errors, 2 warnings** (platform-nullability notes in
   `PacketProcessor.kt`), **1601 class files**. KSP/Hilt/Room code generation was not run; none of
   the generated sources are referenced by the classes exercised here (`R` and `BuildConfig` are
   the only generated symbols, and both were stubbed).
2. **Test sources** - the three suites plus the shared helpers they import
   (`testing/MainDispatcherRule.kt`, `testing/ViewModelTestSupport.kt`, `testing/TestScopeWait.kt`,
   `testing/Wait.kt`) compiled against the fresh main output with `-Xfriend-paths` (Gradle unit
   tests are a friend module of main): exit 0, **0 errors, 0 warnings**, 74 class files.

## Suites

- `SettingsViewModelTest` (`app/src/test/java/cn/srv0/sshinjector/ui/screen/settings/`) - settings
  StateFlow mirrors, setter delegation to `SettingsDataStore`, probe-URL validation/rejection
  contract, DNS-mode side effects (persist + rebuild the running service), DNS-mode cycling and
  labels, and the 30s domain-stats poll with the `WhileSubscribed` timeout.
- `ResourceProfileViewModelTest` (`app/src/test/java/cn/srv0/sshinjector/ui/viewmodel/`) - resource
  tier/quota/cap state, custom connection-cap clamping, category-percent normalization to 100,
  quota reset, app-limit edit actions, installed-app picker (filter/dedupe/sort/single-shot and
  retry-after-failure), and the analysis apply/undo snapshot.
- `KeyManagerViewModelTest` (`app/src/test/java/cn/srv0/sshinjector/ui/screen/keymanager/`) - key
  list mapping and fault tolerance, active-key lifecycle, generate/import/delete action chains
  with success/error channel signals, and delete-all behavior.

## Results table

| Suite | Compile | Tests run | Failures | Skipped | Result |
| --- | --- | --- | --- | --- | --- |
| `SettingsViewModelTest` | PASS | 16 | 0 | 0 | PASS |
| `ResourceProfileViewModelTest` | PASS | 12 | 0 | 0 | PASS |
| `KeyManagerViewModelTest` | PASS | 8 | 0 | 0 | PASS |
| **Total** | PASS | **36** | **0** | **0** | **PASS** |

Each suite was run in its own JVM: `OK (16 tests)`, `OK (12 tests)`, `OK (8 tests)`. The counts
equal the `@Test` annotations in each file (16/12/8); there is no `@Ignore` and no
`Assume.` in any of the three suites, so nothing was silently skipped.

## Failures

None in the final run. Exact first failure: not applicable.

For the record, the first runtime attempt used the raw SDK `android.jar`: `SettingsViewModelTest`
failed 2/16 (`context.startService` never invoked; the caught exception was `Stub!` from the
`Intent(context, Class)` constructor) and `ResourceProfileViewModelTest` failed 2/12
(`NoSuchMethodError: Intent.<init>(String)`). These were environment artifacts of the SDK stub jar
(method bodies throw `RuntimeException("Stub!")` instead of returning defaults), not product
assertions: switching the runtime jar to AGP's mockable `android.jar` made all 36 tests pass.

## Limitations

- **No Gradle**: the dependency classpath is a snapshot of a previous build's resolved unit-test
  graph (lint model XML), not a live `./gradlew` resolution. Every coordinate existed in the cache.
- **No annotation processing**: Hilt, Room and KSP generated sources were not produced. Only
  hand-written classes are exercised, with `R`/`BuildConfig` stubs.
- **`R` is a regenerated stub**: ids are unique and internally consistent but arbitrary; resource
  content itself is never loaded.
- **Mockable android.jar**: framework method bodies return defaults (e.g.
  `Looper.getMainLooper()` is null). `kotlinx-coroutines-android` was excluded from the runtime
  classpath so `Dispatchers.Main` is the `TestDispatcher` installed by `MainDispatcherRule`
  (`Dispatchers.setMain`) - normal JVM unit-test semantics, not device behavior.
- **JVM only**: no device/emulator, no instrumentation, no `connectedDebugAndroidTest`.
- The Compose compiler plugin was needed to compile main sources, but no Compose UI is executed.
- Two suites wait on real `Dispatchers.IO`/`Dispatchers.Default` work through bounded (5s)
  `withTimeout` helpers; they passed, but they are wall-clock-dependent by design.

## Verdict

- `SettingsViewModelTest`: **PASS** (16/16)
- `ResourceProfileViewModelTest`: **PASS** (12/12)
- `KeyManagerViewModelTest`: **PASS** (8/8)
- Real bug found: **none**.
