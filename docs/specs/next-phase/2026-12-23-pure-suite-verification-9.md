# Pure JVM suite verification · stream 238

> 2026-12-23 security/performance wave, READ-ONLY verification stream (filling the slot freed by
> stream 217): no Gradle, no source/test/script/CI/AGENTS.md edits, no git writes. The only file
> written is this report.
> Artifacts live outside the repo:
> `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/stream238-verify`.

## Toolchain

No Gradle was started and nothing was downloaded. Every artifact below came from the local Gradle
cache (`~/.gradle/caches/modules-2/files-2.1/`) or the installed Android SDK.

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Compose compiler plugin | `org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable` (`-Xplugin`) | 2.4.20 |
| Stdlib | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Coroutines (code under test) | `org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm` | 1.10.1 (same as `app/build.gradle.kts`) |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Android SDK stubs | `platforms/android-37.0/android.jar` (`sdk.dir` from `local.properties`) | compileSdk 37 |
| Jetpack Compose | `runtime`, `runtime-annotation`, `runtime-saveable`, `ui`, `ui-graphics`, `ui-unit`, `ui-text`, `ui-geometry`, `ui-util`, `foundation`, `foundation-layout` (classes.jar extracted from the AARs) | 1.12.0 |
| Material 3 | `androidx.compose.material3:material3` (classes.jar from the AAR) | 1.4.0 |
| Lifecycle | `lifecycle-viewmodel` + `lifecycle-viewmodel-ktx` (`ViewModel`/`viewModelScope`) | 2.9.4 |
| Hilt annotations | `com.google.dagger:hilt-android` (`@HiltViewModel`, `@ApplicationContext`) | 2.60.1 |
| Injection annotations | `javax.inject:javax.inject` | 1 |
| JSch | `com.github.mwiede:jsch` (for the real `AndroidKeyStoreIdentity.kt`) | 2.28.7 |

Compiler-process-only jars (on the `java -cp` of the compiler, never on the code under test's
classpath, so they cannot mask a problem in the code): `kotlin-script-runtime 2.4.20`,
`kotlinx-coroutines-core-jvm 1.10.2`, `org.jetbrains:annotations 23.0.0`. Without the first two the
compiler fails with `NoClassDefFoundError: kotlinx/coroutines/CoroutineScope`; without annotations
it fails with `NoClassDefFoundError: org/jetbrains/annotations/NotNull`.

Compile flags aligned with `app/build.gradle.kts`: `-jvm-target 17`, `-no-stdlib -no-reflect`
(stdlib supplied explicitly via `-classpath`). Test compiles add
`-Xfriend-paths=<classes-main>`, the equivalent of Gradle's same-module test visibility for
`internal` declarations. The two production files that contain `@Composable` code
(`AppIconCache.kt`, `SettingsStatusRow.kt`) are compiled with `-Xplugin=<compose compiler plugin>`:
the Compose AARs are already plugin-transformed bytecode, so without the plugin the Kotlin
backend crashes while inlining `CompositionLocal.getCurrent()`.

Method per suite: compile production sources (+ documented stubs) to `classes-main`, compile the
single test class to `classes-test`, then
`java -cp <stdlib:junit:hamcrest:deps:classes-main:classes-test> org.junit.runner.JUnitCore <suite>`.
Each suite was run 4 times (initial + 3 repeats); every run was green.

## Suites

| Suite | Sources under test (verbatim) | Stubs | Dependency surface |
|---|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.SshKeyValidationTest` | `data/remote/ssh/SshKeyValidation.kt`, `data/remote/ssh/AndroidKeyStoreIdentity.kt` (for the real `ECDSA_P384_MIN_BITS = 320`) | `SshKeyManager` (companion `ALG_*` constants only) | JDK + android.jar + JSch + JUnit |
| `cn.srv0.sshinjector.ui.screen.whitelist.AppIconCacheKeyTest` | `ui/screen/whitelist/AppIconCache.kt`, `ui/component/SingleFlightLruCache.kt` | none | Compose 1.12.0 + coroutines + android.jar + JUnit |
| `cn.srv0.sshinjector.ui.viewmodel.DurationFormatTest` | `ui/viewmodel/MainViewModel.kt`, `domain/obs/LogLevel.kt`, `ui/viewmodel/ConnectingStatus.kt`, `ui/component/ByteSizeText.kt` | 14 (listed below) | android.jar + coroutines + lifecycle-viewmodel + Hilt annotations + javax.inject + JUnit |
| `cn.srv0.sshinjector.ui.component.FormatTimeTest` | `ui/component/SettingsStatusRow.kt` | none | Compose 1.12.0 / Material3 1.4.0 + android.jar + JUnit |

Class-file counts: suite 1 = 6 main + 2 test, suite 2 = 9 main + 1 test, suite 3 = 48 main + 1
test, suite 4 = 1 main + 1 test. Every compile finished with **exit 0 and no diagnostics**.

### Stubs

| Stub | Needed by | Why | Fidelity |
|---|---|---|---|
| `data.remote.ssh.SshKeyManager` | suite 1 | Real class is an Android Keystore/Hilt/JSch component; the test only reads its `ALG_*` companion constants | Constants copied verbatim (`P256=0`, `RSA4096=1`, `P384=2`, `Ed25519=3`); no other member |
| `cn.srv0.sshinjector.R` | suite 3 | AGP-generated resource class; `MainViewModel.kt` references 6 `R.string.*` ids | Only those 6 ids; values irrelevant |
| `domain.model.ServerConfig` | suite 3 | Real type lives in a large domain model file | Only `id` / `isActive` (the members used) |
| `domain.model.VpnState` + `VpnStatus` | suite 3 | Same | Only `status` / the 5 enum values used |
| `data.remote.ssh.PendingHostKeyTrust`, `HostKeyTrustGate` | suite 3 | Real gate pulls the SSH trust stack; only `approve`/`reject`/`cancelAll`/`setUiAvailable` are called | Opaque payload + those 4 methods |
| `data.local.preferences.SettingsDataStore` | suite 3 | Real class is a DataStore-backed 500-line component | `dnsMode: Flow<Int>` + `suspend setDnsMode(Int)`, signatures copied |
| `domain.usecase.ServerRepository` | suite 3 | Real name is a typealias to the `ServerStore` port | Interface with the 5 members used, signatures copied from `ServerStore` |
| `domain.usecase.ServerDeleter` | suite 3 | Real class wraps repository deletion | `suspend delete(Long)` only |
| `domain.usecase.VpnController` | suite 3 | Real class is the Android/Hilt data-plane orchestrator | `vpnState`, `pendingHostKeyTrust`, `hostKeyTrustGate`, `updateDnsMode()` + companion `appLog`/`appLogThrottled` with the real signatures |
| `vpn.SshVpnService`, `vpn.VpnNetworkMonitor` | suite 3 | Real ones are Android services / network callbacks | Class literal + 5 constants; `physicalNetworkState: StateFlow<Unit>` |
| `ui.StatusDisplay` | suite 3 | Pure renderer over the full `VpnState` model | `build(VpnState, (Int) -> String)` signature only; never called by the suite |
| `domain.vpn.DNS_MODE_*` | suite 3 | Defined in `DnsTransportPolicy.kt`, which pulls `DnsInterceptor` | Constants copied verbatim (0..3, count 4) |
| `MainViewModel` extensions (`observeVpnState`, `observeDnsModeChanges`, `loadNetworkInfo`, `startResourceMonitoring`, `observeSessionStats`) | suite 3 | They live in `MainViewModelSession.kt`, which pulls the Android session/network layer; they are called from `MainViewModel.init` | Empty bodies, matching receiver only; never executed by the suite |

The code under test in every suite is the real source. Suite 3's `formatDuration` (the subject) is
compiled byte-for-byte from `MainViewModel.kt`; only the surrounding ViewModel wiring is stubbed.

## Results table

| Suite | Compile | Tests | Failures | Errors | Skipped | Result |
|---|---|---|---|---|---|---|
| `SshKeyValidationTest` | OK | 16 | 0 | 0 | 0 | PASS |
| `AppIconCacheKeyTest` | OK | 8 | 0 | 0 | 0 | PASS |
| `DurationFormatTest` | OK | 8 | 0 | 0 | 0 | PASS |
| `FormatTimeTest` | OK | 6 | 0 | 0 | 0 | PASS |

Test counts were independently checked against the `@Test` annotations in the four test files
(16 + 8 + 8 + 6 = 38) and match what JUnit executed; no `@Ignore`, no dynamic filtering.
Total: **38/38 tests pass**, 12 repeat runs (3 per suite) all green.

## Failures

None. Every suite reports `OK (N tests)` with 0 failures, 0 errors and 0 skipped, so there is no
"first failure" to record.

## Limitations

- **No Gradle**: no KSP/Hilt/Room code generation, no resource compilation, no JUnit XML reports,
  no test filtering, and none of the quality gates (ktlint/detekt/lint/coverage/mutation) ran.
  This verifies 4 suites (38 tests), not the rest of the ~950-test suite.
- **JVM, not Android**: runs on macOS JDK 17.0.20.1. No Robolectric, no instrumentation, no device.
  `android.jar` is the real API-37 stub jar whose method bodies throw `Stub!` if executed; these
  suites never execute Android framework code (`AppIconCache`'s Compose/bitmap paths and
  `StatusRow`'s composable are compiled but not invoked; `FormatTimeTest` only calls the pure
  `formatTime`; the stubbed `MainViewModel` collaborators are never instantiated).
- **Stub fidelity** (suites 1 and 3, table above): the constants and signatures were copied from
  the real sources, but the stubs cannot detect future drift in those transitive classes. In
  particular `SshKeyManager.ALG_*` and `DNS_MODE_*` values are duplicated, and suite 3 does not
  exercise any ViewModel behavior other than the companion formatting helpers.
- **Working-tree state**: verified the current on-disk tree, HEAD `391efd8` plus uncommitted work
  from concurrent streams (238 dirty files at run time). Notably `MainViewModel.kt` and
  `AppIconCache.kt` have uncommitted edits and `AppIconCacheKeyTest.kt` is untracked; those exact
  versions were compiled. Results may not match a different checkout.
- **`-Xfriend-paths`** approximates Gradle's `internal` visibility; it only affects visibility
  checks, not generated code.
- **Compose compiler plugin** is required for the two Compose-containing files; that is the same
  plugin Gradle applies, but plugin option defaults may differ from the app module's configuration.
- **No mutation testing**: green means the suites do not fail, not that their assertions are
  maximally sensitive (the duration/time suites are golden-table style, so the risk is low).

## Verdict

- `SshKeyValidationTest`: **PASS** (16/16)
- `AppIconCacheKeyTest`: **PASS** (8/8)
- `DurationFormatTest`: **PASS** (8/8)
- `FormatTimeTest`: **PASS** (6/6)

Total **38/38 PASS**. **No real bug found** in this wave.
