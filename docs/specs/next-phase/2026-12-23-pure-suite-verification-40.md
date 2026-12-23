# Pure JVM suite verification · stream 41 (MainViewModelStateTest / MainViewModelNetworkTest)

> 2026-12-23 flow-logic wave, READ-ONLY verification stream: no Gradle, no source/test/script/CI/AGENTS.md edits,
> no git writes. The only file written is this report.
> Artifacts live outside the repo:
> `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream41-verify`.
> Verified snapshot: working tree at HEAD `391efd8` plus 288 uncommitted files from concurrent streams;
> `MainViewModel.kt`, `MainViewModelStateTest.kt` and `MainViewModelNetworkTest.kt` are among the modified files,
> so the on-disk versions were compiled, not `HEAD`.

## Toolchain

No Gradle was started and nothing was downloaded. Every artifact came from the local Gradle cache
(`~/.gradle/caches/modules-2/files-2.1/`), the installed Android SDK, or the last local build's generated files.

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Compose compiler plugin | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` (`-Xplugin`) | 2.4.20 |
| Stdlib | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Coroutines (code under test) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 |
| Coroutines test | `org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm` | 1.10.1 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mockito | `org.mockito.kotlin:mockito-kotlin` → `mockito-core` → `byte-buddy` / `byte-buddy-agent` / `objenesis` | 5.4.0 → 5.12.0 → 1.14.15 / 3.3 |
| Runtime reflection | `org.jetbrains.kotlin:kotlin-reflect` (needed by mockito-kotlin's `mock<T>()`) | 2.3.20 (only version in cache) |
| Android SDK stubs (compile) | `platforms/android-37.0/android.jar` (`sdk.dir` from `local.properties`) | API 37 |
| Android stubs (runtime) | AGP's mockable `android.jar` (`~/.gradle/caches/9.5.0/transforms/3588a8f6…/transformed/android.jar`) | AGP 9.5.0 |
| Generated resources | `R.jar` and `BuildConfig.java` from the last local Gradle build (`app/build/…`, confirmed older than every `res/` file) | debug variant |

Dependency classpath: a Python scan of the cache picks one version per module (project-declared version
when present, otherwise the highest stable version), unpacks `classes.jar` from AARs, and yields **380 entries**.
Compiler-process-only jars (never on the code-under-test classpath): `kotlin-script-runtime 2.4.20`,
`kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `annotations 23.0.0`,
`kotlinx-coroutines-core-jvm 1.10.2`, `kotlin-stdlib 2.4.20`.

Method (three steps, all outside the repo):

1. **Compile production sources**: all **291** `.kt` files under `app/src/main/java` with
   `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-stdlib -no-reflect -nowarn -Xplugin=<compose plugin>`
   against the assembled classpath + `android.jar` + `R.jar` + compiled `BuildConfig` → **exit 0, 1614 classes**.
   **No production code was stubbed, trimmed or replaced.**
2. **Compile tests**: the two target suites plus the shared harness
   (`testing/{MainDispatcherRule,ViewModelTestSupport,TestScopeWait,Wait}.kt`) → **exit 0, 36 classes**,
   with `-Xfriend-paths=<classes-main>` (Gradle's same-module `internal` visibility) and `-jvm-target 17`.
3. **Run**: `java -ea -Djdk.attach.allowAttachSelf=true -cp <classes-test:classes-main:BuildConfig:R.jar:mockable android.jar:cached deps> org.junit.runner.JUnitCore <suite>`,
   cwd = repo root (the source-guard test accepts `src/main/java/…` or `app/src/main/java/…`).

The only runtime substitute is AGP's mockable `android.jar` (the exact jar Gradle unit tests use with
`unitTests.returnDefaultValues = true`): framework methods return defaults instead of throwing `Stub!`.
It is needed because `MainViewModelNetworkTest` constructs a real `VpnNetworkMonitor` (whose
`ConnectivityManager.NetworkCallback` superclass constructor would otherwise throw) and the resource-monitor
coroutine reaches `android.util.Log`. Android types are otherwise only resolved for signatures; the actual
`Context` / `ConnectivityManager` / `Network` objects are Mockito mocks. No hand-written stubs at all.

## Suites

| Suite | Subject under test (verbatim sources) | Dependency surface |
|---|---|---|
| `cn.srv0.sshinjector.ui.viewmodel.MainViewModelStateTest` (8 tests) | `MainViewModel.applyVpnStateToUi` / `resetPeakRate` (`MainViewModel.kt`, `MainViewModelSession.kt`), real `StatusDisplay.build`, real model types | JUnit + coroutines-test + Mockito(kotlin); mock `Context`/`VpnController`/`ServerRepository`/`ServerDeleter`/`SettingsDataStore`; harness `MainDispatcherRule` |
| `cn.srv0.sshinjector.ui.viewmodel.MainViewModelNetworkTest` (6 tests) | `MainViewModel` init + network refresh (`MainViewModel.kt`, `MainViewModelNetwork.kt`, `MainViewModelSession.kt`), real `VpnNetworkMonitor` callback, real `NetworkReconnectPolicy`/`PhysicalNetworkSelector` | JUnit + coroutines-test + Mockito(kotlin); mock `Context`/`ConnectivityManager`/`Network`/`VpnController`/`ServerRepository`/`SettingsDataStore`; real `AppLogHub`/`AppMetrics`; harness `MainDispatcherRule`, `awaitMainQueueUntil`, `cancelAndDrain` |

Both files have no `@Ignore`, no `Assume.`, no `runCatching`-swallowed assertions.

## Results table

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `MainViewModelStateTest` | OK (exit 0) | 8 | 0 | 0 | 0 | **PASS** — `OK (8 tests)`, 1.462s |
| `MainViewModelNetworkTest` | OK (exit 0) | 6 | 0 | 0 | 0 | **PASS** — `OK (6 tests)`, 3.193s |
| Both in one JVM (`JUnitCore` with both class names) | — | 14 | 0 | 0 | 0 | **PASS** — `OK (14 tests)` |

Test counts match the `@Test` annotations (8 + 6). After the environment fix below, each suite was green in
5 runs (4 standalone + 1 combined): no flake observed. The Mockito inline mock maker's
`Sharing is only supported for boot loader classes` line is a JVM self-attach notice, not a failure.

## Failures

None in the final configuration, so there is no "first failure" of a suite to record.

Honest record of two harness-level failures on the way there (neither is a product defect):

1. **First `MainViewModelNetworkTest` run: 5 of 6 failed** with
   `NoClassDefFoundError: cn/srv0/sshinjector/BuildConfig` at `MainViewModelSession.kt:250`
   (`startResourceMonitoring` reads `BuildConfig.DEBUG`). The generated `BuildConfig` class was on the
   compile classpath but not yet on my runtime classpath; adding the compiled `BuildConfig` directory made
   all 6 pass. Gradle always supplies it, so this is purely my hand-assembled classpath.
2. **First combined invocation: `Tests run: 1, Failures: 1`** because I passed `"SuiteA,SuiteB"` as a single
   `JUnitCore` argument (JUnit treats it as one class name). Re-invoked with the two class names as separate
   arguments: `OK (14 tests)`.

## Limitations

- **No Gradle**: no KSP/Hilt/Room code generation, no resource compilation, no JUnit XML, no test filtering,
  and none of the quality gates (ktlint/detekt/lint/coverage/mutation) ran. This verifies 2 suites (14 tests),
  not the rest of the ~950-test suite.
- **JVM, not Android**: runs on macOS JDK 17.0.20.1 with AGP's mockable `android.jar`; no Robolectric, no
  instrumentation, no device. Android framework behavior is default-valued, and the suites only use Android
  types through Mockito mocks anyway.
- **Hand-assembled dependency graph**: one version per module from the cache (project-declared versions all
  hit), not Gradle's exact resolved graph. Notably `kotlin-reflect` is 2.3.20 while the stdlib is 2.4.20
  (only 2.3.20 is cached); everything ran clean, but this is not byte-identical to CI.
- **Generated inputs**: `R.jar` and `BuildConfig` come from the last local build. `R.jar` was confirmed newer
  than every file under `app/src/main/res`, but a concurrent stream could still change resources later.
- **Working-tree state**: 288 uncommitted files at run time; `MainViewModel.kt` and both suites are modified.
  Results may not match another checkout.
- **Timing-sensitive suite, limited evidence**: `MainViewModelNetworkTest` depends on real `Dispatchers.IO`
  work and virtual time; 5 green runs say "no observed flake", not "no race".
- **Source-guard test depends on cwd**: it was only exercised from the repo root.

## Verdict

- `MainViewModelStateTest`: **PASS** (8/8).
- `MainViewModelNetworkTest`: **PASS** (6/6).
- **No real bug found** in this stream: both suites are green against the current production sources,
  with no assertion failures and no exceptions once the runtime classpath was complete.
