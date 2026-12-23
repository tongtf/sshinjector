# Pure suite verification 36 (stream 34)

Read-only verification of the two host-key-trust UI tests: nothing in the repository was
modified except this report, no Gradle command was run and no git write was performed.
The work directory is outside the repo:
`/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/pure-suite-34`.

## Toolchain

All artifacts come from the local Gradle cache (`~/.gradle/caches/modules-2/files-2.1/`) or the
already-built `app/build/intermediates`; nothing was downloaded.

| Role | Component | Version |
| --- | --- | --- |
| JVM | Homebrew `openjdk@17` | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Compose compiler plugin (main sources only) | `kotlin-compose-compiler-plugin-embeddable` | 2.4.20 |
| Compiled-against stdlib | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Test runner | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| Mocking | `org.mockito:mockito-core` + `org.mockito.kotlin:mockito-kotlin` (Byte Buddy 1.14.15, Objenesis 3.3) | 5.12.0 / 5.4.0 |
| Coroutines | `kotlinx-coroutines-core-jvm` / `kotlinx-coroutines-test-jvm` | 1.10.1 |
| Android platform jar | API 37 `android.jar` from the local SDK, converted to a *mockable* jar with AGP 9.3.1 `com.android.builder.testing.MockableJarGenerator(true)` to mirror the project's `testOptions.unitTests.isReturnDefaultValues = true` | API 37 |

Additional jars only on the compiler process classpath: `kotlin-script-runtime 2.4.20`,
`kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `org.jetbrains:annotations 23.0.0`,
`kotlinx-coroutines-core-jvm 1.10.1`.

Dependency classpath: **135 jars** reconstructed from the debug unit-test lint model
(`app/build/intermediates/unit_test_lint_model/debug/generateDebugUnitTestLintModel/debug-artifact-libraries.xml`);
every path existed in the Gradle cache. Generated symbols needed by the main sources (`R`,
`BuildConfig`) were taken from the existing build intermediates
(`compile_r_class_jar/debug/.../R.jar`, `javac/debug/.../classes`) - no hand-written stubs at all.

Compilation steps:

1. **Main sources** - all 291 `app/src/main/java/**/*.kt` files compiled fresh:
   exit 0, **0 errors, 2 warnings**, 1614 class files. Both warnings are the same
   pre-existing pattern in `PacketProcessor.kt:182-183`
   ("Java type mismatch: inferred type is 'IpPacketParser.ParsedPacket?', but 'IpPacketParser.ParsedPacket' was expected")
   and are not errors.
2. **Test sources** - `MainActivityHostKeyTrustLifecycleTest`, `MainViewModelHostKeyTrustTest`
   plus the two shared helpers they use (`testing/MainDispatcherRule.kt`,
   `testing/ViewModelTestSupport.kt`) compiled against the fresh main output with
   `-Xfriend-paths` (the suite reads `internal` members such as `VpnController.hostKeyTrustGate`):
   exit 0, **0 errors, 0 warnings**, 27 class files.

Run command: `java -cp <test-classes:main-classes:deps:mockable-android-37.jar> org.junit.runner.JUnitCore <class>`,
**cwd = `app/`** (the Activity suite locates sources as `File("src/main/java/...")` first, so the
module directory is the natural working directory, same as Gradle unit tests).

## Suites

| Suite | Under test | Dependency surface |
| --- | --- | --- |
| `cn.srv0.sshinjector.ui.MainActivityHostKeyTrustLifecycleTest` | `MainActivity.kt`, `MainViewModel.kt`, `HostKeyTrustGate.kt` (read as source text; no Android classes instantiated) | JDK `java.io.File` + kotlin-stdlib + JUnit |
| `cn.srv0.sshinjector.ui.viewmodel.MainViewModelHostKeyTrustTest` | real `MainViewModel` + real `HostKeyTrustGate`/`HostKeyTrustCoordinator`; `Context`/`ConnectivityManager`/`VpnController`/`ServerRepository`/`ServerDeleter`/`SettingsDataStore` mocked | main classes + Mockito + coroutines-test + mockable android jar |

The Activity suite is a pure source-text wiring guard (9 cases): gate defaults to
`uiAvailable = false` (fail closed), `onStart` opens exactly once, `onStop` closes exactly once
only inside `if (!isChangingConfigurations)`, `MainViewModel` forwards null-safely, no other
production call sites, `onDestroy` untouched, and a missing source fails with the resolved
absolute candidate paths.

The ViewModel suite (8 cases) drives the real trust pipeline on virtual time (`runTest` +
`runCurrent`, no sleeps, bounded `cancelAndDrain` teardown): pending flow mirroring,
approve/reject accepting only the exact request id (and idempotence), cancel delegating to the
gate, safe no-ops when the gate is absent, and the three UI-availability cases
(default unavailable → background request fails fast without waiting for the timeout,
false → new requests fail fast, false → in-flight prompt is rejected and not revived).

## Results table

| Suite | Compile | Tests run | Failures | Errors | Skipped | Result |
| --- | --- | --- | --- | --- | --- | --- |
| `MainActivityHostKeyTrustLifecycleTest` | OK | 9 | 0 | 0 | 0 | PASS - `OK (9 tests)`, 0.313s |
| `MainViewModelHostKeyTrustTest` | OK | 8 | 0 | 0 | 0 | PASS - `OK (8 tests)`, 1.779s |
| **Total** | 2/2 OK | **17** | **0** | **0** | **0** | both PASS; combined run `OK (17 tests)`, 2.326s |

Test counts were cross-checked against the `@Test` annotations (9 / 8) and match the expected
numbers. Neither file contains `@Ignore`, `Assume.` or a silent `runCatching` swallow. The
ViewModel suite was additionally run three more times in isolation: `OK (8 tests)` each time
(no flakiness observed).

## Failures

Final result: **none** - 0 failures, 0 errors, 0 skipped, so there is no first failure to report.

For transparency, one intermediate environment-only failure occurred before the harness was
completed: with the *real* API-37 stub `android.jar`, all 8 ViewModel cases failed because
`android.util.Log.d` throws `RuntimeException: Stub!` (and `SystemClock.elapsedRealtime` throws
`UnsatisfiedLinkError`, suppressed) inside `MainViewModelSession.kt:250/:214` during
`Fixture` construction. Exact first failure:

```
1) cancel delegates to the gate and cancels the waiting group
java.lang.RuntimeException: Stub!
    at android.util.Log.d(Log.java:20)
    at cn.srv0.sshinjector.ui.viewmodel.MainViewModelSessionKt$startResourceMonitoring$1.invokeSuspend(MainViewModelSession.kt:250)
    ...
    at cn.srv0.sshinjector.ui.viewmodel.MainViewModelHostKeyTrustTest$Fixture.<init>(MainViewModelHostKeyTrustTest.kt:339)
```

This is not a product bug: the project's unit tests run with `isReturnDefaultValues = true`, so
`android.jar` methods return defaults (`Log.d` → 0, `elapsedRealtime` → 0). After switching the
runtime classpath to the mockable jar generated from the same API-37 jar, all tests pass. The
Activity suite passed 9/9 with both jars (it never touches Android classes).

## Limitations

- **No Gradle**: the dependency classpath is a snapshot of the debug unit-test lint model, not a
  live resolution. It matched the cached artifacts, but a dependency change after that build
  would not be reflected.
- **No annotation processing**: KSP/Hilt/Room generated sources were not produced; only `R` and
  `BuildConfig` were supplied (from the previous build). Both suites only touch hand-written
  classes, but generated code is not part of this verification.
- **Mockable android jar semantics**: framework methods return defaults rather than behaving
  like a device. This matches the project's own unit-test configuration, but it means the
  ViewModel suite cannot observe real Android framework behavior (e.g. `SystemClock` is
  constant 0 here).
- **JVM only**: no device/emulator, no instrumentation, no Compose rendering; the Activity suite
  statically parses source text, it does not instantiate an Activity.
- **No mutation testing**: a green suite shows the current sources satisfy the assertions, not
  that every assertion has mutation-level strength. ktlint/detekt/lint gates and the remaining
  900+ suites were not run.

## Conclusion

- `MainActivityHostKeyTrustLifecycleTest`: **PASS** (9/9).
- `MainViewModelHostKeyTrustTest`: **PASS** (8/8).
- Real bug found: **none**.
