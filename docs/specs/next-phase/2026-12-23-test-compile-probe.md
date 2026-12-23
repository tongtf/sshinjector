# Test-source compile probe (stream L56)

Read-only compile probe for the resource-leak wave: **all of `app/src/test/java`** (258 `.kt`
files, 0 Java files) was compiled as a whole, against a **freshly recompiled main output** of the
current working tree, with the same cached Kotlin 2.4.20 compiler used by the main-source probe
(`2026-12-23-main-compile-probe.md`). Nothing in the repository was modified except this report; no
Gradle command was run and no git write was performed.

Work directory (outside the repo):
`/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/test-compile-probe`.

Compiled tree state: `HEAD = 391efd8` **plus the uncommitted working tree** (329-333 changed
entries in `git status` sampled around probe time - other streams edit concurrently - 217 of them
under `app/src/main/java` + `app/src/test/java`) - i.e. this probe compiled exactly what was on
disk at 16:23-16:26 CST, not the HEAD commit. Main sources are edited concurrently by other
streams, so this is a snapshot.

## Toolchain

Identical to the main compile probe; all artifacts come from the local Gradle cache
(`~/.gradle/caches/modules-2/files-2.1/`), the local Android SDK, or the already-built
`app/build/intermediates` + `app/build/generated`; nothing was downloaded.

| Role | Component | Version |
| --- | --- | --- |
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable`, entry `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler` | 2.4.20 |
| Compose compiler plugin | `kotlin-compose-compiler-plugin-embeddable` (passed as `-Xplugin`, for parity with the main probe) | 2.4.20 |
| Compiled-against stdlib | `org.jetbrains.kotlin:kotlin-stdlib` (on the dependency classpath, `-no-stdlib`) | 2.4.20 |
| Android platform jar | API 37 `android.jar` from `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` (supplies the `java.*` stubs too, hence `-no-jdk`) | API 37 |
| Dependency classpath | **138 entries**: the same 135 lint-model jars + `R.jar` + `BuildConfig`/Hilt javac classes + `android.jar` as the main probe, reconstructed from the debug unit-test lint model (`app/build/intermediates/unit_test_lint_model/debug/generateDebugUnitTestLintModel/debug-artifact-libraries.xml`); all paths verified to exist. Includes the test libraries `junit 4.13.2`, `mockito-core 5.12.0`, `mockito-kotlin 5.4.0`, `kotlinx-coroutines-test-jvm 1.10.1`, `kotlin-reflect 1.9.20`, `sqlite-jdbc 3.47.1.0`, `dnsjava 3.6.5`, `jsch 2.28.7`, `bcprov 1.85.2` | snapshot of the last build |
| Main classpath | **freshly compiled `main-out/`** from this run (291 `app/src/main/java` `.kt` + 5 KSP Kotlin + 193 KSP Java sources; `main_exit=0`, 1651 `.class` files), also passed via `-Xfriend-paths` so tests can reach `internal` declarations | this run |
| Generated symbols | `R.jar` (`app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar`) and `BuildConfig`/Hilt aggregated-deps classes (`app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes`) | last build |
| Test-only generated sources | none needed: KSP only has `debug`/`release` output, no `debugUnitTest` sources exist under `app/build/generated/ksp` | - |

Compiler-process classpath jars (as in the main probe): `kotlin-script-runtime 2.4.20`,
`kotlin-daemon-embeddable 2.4.20`, `trove4j 1.0.20200330`, `org.jetbrains:annotations 23.0.0`,
`kotlinx-coroutines-core-jvm 1.10.1`.

## Command

The probe is driven by `run.sh` in the work directory above (two invocations: main first, tests
second). Its core:

```bash
JAVA=/opt/homebrew/opt/openjdk@17/bin/java
G=~/.gradle/caches/modules-2/files-2.1
KC=<colon-joined>{kotlin-compiler-embeddable-2.4.20.jar, kotlin-stdlib-2.4.20.jar,
   kotlin-script-runtime-2.4.20.jar, kotlin-daemon-embeddable-2.4.20.jar,
   trove4j-1.0.20200330.jar, annotations-23.0.0.jar, kotlinx-coroutines-core-jvm-1.10.1.jar}
COMPOSE=$G/org.jetbrains.kotlin/kotlin-compose-compiler-plugin-embeddable/2.4.20/.../kotlin-compose-compiler-plugin-embeddable-2.4.20.jar
DEPS=$(paste -sd: deps.txt)        # 138 entries, see Toolchain

# step 1: fresh main classes (absolute source paths; srcs-main 291 + ksp-kt 5 + ksp-java 193)
$JAVA -Xmx5g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-jdk -no-stdlib -classpath "$DEPS" -d main-out \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xplugin="$COMPOSE" \
  $(cat srcs-main.txt srcs-ksp-kt.txt srcs-ksp-java.txt) > main-compile.log 2>&1

# step 2: all test sources against the fresh main output, friend path for internal access
$JAVA -Xmx5g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-jdk -no-stdlib -classpath "$DEPS:main-out" \
  -Xfriend-paths="$(pwd)/main-out" \
  -d test-out \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xplugin="$COMPOSE" \
  $(cat srcs-test.txt) > test-compile.log 2>&1
```

`srcs-test.txt` = all **258** `app/src/test/java/**/*.kt` files as absolute paths; `out` dirs are
`main-out/` and `test-out/` inside the work directory (outside the repo).

Flags mirror the project configuration: `-jvm-target 17` and `-opt-in=kotlin.RequiresOptIn` match
`app/build.gradle.kts` `compilerOptions`; `-no-jdk -no-stdlib` mirror AGP; `-Xfriend-paths` mirrors
the Gradle unit-test compilation's friend path to the main output (verified needed: e.g.
`TcpEstablishedGuardTest` calls the `internal` `TcpStateMachine.markEstablished`). The full test set
fit in one invocation - no package grouping was necessary.

Note: the first attempt used repo-relative source paths and failed with
`error: source file or directory not found` for every file (the compiler runs with the work
directory as cwd); the run above uses absolute paths, like the main probe's lists.

## Results

| Step | Exit code | Errors | Warnings | Output |
| --- | --- | --- | --- | --- |
| Main recompile (`main-out/`) | **0** | **0** | **2** | 1651 `.class` files |
| Test compile (`test-out/`) | **0** | **0** | **20** | **1558** `.class` files |

Main warnings (same two as the main probe, `PacketProcessor.kt` `ThreadLocal.get()` platform
nullability): `PacketProcessor.kt:157:65` and `PacketProcessor.kt:183:65`, both
`Java type mismatch: inferred type is 'IpPacketParser.ParsedPacket?', but 'IpPacketParser.ParsedPacket' was expected.`

The 20 test warnings, verbatim (repo-relative):

```
app/src/test/java/cn/srv0/sshinjector/DnsInterceptorTest.kt:623:17: warning: only safe (?.) or non-null asserted (!!.) calls are allowed on a nullable receiver of type 'String?'.
app/src/test/java/cn/srv0/sshinjector/DnsInterceptorTest.kt:628:34: warning: Java type mismatch: inferred type is 'String?', but 'String' was expected.
app/src/test/java/cn/srv0/sshinjector/DnsInterceptorTest.kt:673:16: warning: Java type mismatch: inferred type is 'String?', but 'String' was expected.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/AppUsageStoreTest.kt:215:43: warning: the corresponding parameter in the supertype 'AppUsagePersistence' is named 'rows'. This may cause problems when calling this function with named arguments.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/DnsOnResponseTest.kt:244:76: warning: Java type mismatch: inferred type is 'String?', but 'String' was expected.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/PacketProcessorParseTargetTest.kt:82:53: warning: only safe (?.) or non-null asserted (!!.) calls are allowed on a nullable receiver of type 'IpPacketParser.ParsedPacket?'.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/Socks5HandshakeTest.kt:389:31: warning: only safe (?.) or non-null asserted (!!.) calls are allowed on a nullable receiver of type 'ByteBuffer?'.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/Socks5HandshakeTest.kt:389:58: warning: only safe (?.) or non-null asserted (!!.) calls are allowed on a nullable receiver of type 'ByteBuffer?'.
app/src/test/java/cn/srv0/sshinjector/testing/HarnessSelfTest.kt:44:72: warning: this declaration needs opt-in. Its usage should be marked with '@kotlinx.coroutines.ExperimentalCoroutinesApi' or '@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)'
app/src/test/java/cn/srv0/sshinjector/testing/HarnessSelfTest.kt:46:81: warning: this declaration needs opt-in. Its usage should be marked with '@kotlinx.coroutines.ExperimentalCoroutinesApi' or '@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)'
app/src/test/java/cn/srv0/sshinjector/testing/HarnessSelfTest.kt:84:75: warning: this declaration needs opt-in. Its usage should be marked with '@kotlinx.coroutines.ExperimentalCoroutinesApi' or '@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)'
app/src/test/java/cn/srv0/sshinjector/testing/HarnessSelfTest.kt:92:86: warning: this declaration needs opt-in. Its usage should be marked with '@kotlinx.coroutines.ExperimentalCoroutinesApi' or '@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)'
app/src/test/java/cn/srv0/sshinjector/testing/HarnessSelfTest.kt:333:59: warning: this declaration needs opt-in. Its usage should be marked with '@kotlinx.coroutines.ExperimentalCoroutinesApi' or '@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)'
app/src/test/java/cn/srv0/sshinjector/testing/HarnessSelfTest.kt:350:66: warning: this declaration needs opt-in. Its usage should be marked with '@kotlinx.coroutines.ExperimentalCoroutinesApi' or '@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)'
app/src/test/java/cn/srv0/sshinjector/testing/HarnessSelfTest.kt:376:68: warning: expression is unused.
app/src/test/java/cn/srv0/sshinjector/testing/HarnessSelfTest.kt:415:64: warning: this declaration needs opt-in. Its usage should be marked with '@kotlinx.coroutines.ExperimentalCoroutinesApi' or '@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)'
app/src/test/java/cn/srv0/sshinjector/testing/WaitLazyDescriptionTest.kt:129:72: warning: this declaration needs opt-in. Its usage should be marked with '@kotlinx.coroutines.ExperimentalCoroutinesApi' or '@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)'
app/src/test/java/cn/srv0/sshinjector/testing/WaitLazyDescriptionTest.kt:187:46: warning: this declaration needs opt-in. Its usage should be marked with '@kotlinx.coroutines.ExperimentalCoroutinesApi' or '@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)'
app/src/test/java/cn/srv0/sshinjector/testing/WaitLazyDescriptionTest.kt:197:45: warning: this declaration needs opt-in. Its usage should be marked with '@kotlinx.coroutines.ExperimentalCoroutinesApi' or '@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)'
app/src/test/java/cn/srv0/sshinjector/testing/WaitLazyDescriptionTest.kt:228:64: warning: this declaration needs opt-in. Its usage should be marked with '@kotlinx.coroutines.ExperimentalCoroutinesApi' or '@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)'
```

## Classification

- **Errors: none** - there is no error to classify as a real cross-stream merge error vs. a
  classpath/toolchain artifact. Every referenced symbol resolved: no `unresolved reference`, no
  missing jar (mockito-core/mockito-kotlin, junit, kotlin-reflect, coroutines-test, sqlite-jdbc,
  dnsjava, jsch, bcprov are all on the lint-model classpath), no missing main declaration (the
  fresh `main-out` + `-Xfriend-paths` covered `internal` access).
- **Warnings: pre-existing noise, not merge artifacts.** 3 nullable/platform-type warnings in
  `DnsInterceptorTest`, 2 in `Socks5HandshakeTest`, 1 each in `DnsOnResponseTest`,
  `PacketProcessorParseTargetTest`, `AppUsageStoreTest` (parameter-name override), 8 in
  `HarnessSelfTest` (7 `ExperimentalCoroutinesApi` opt-in + 1 unused expression) and 4 in
  `WaitLazyDescriptionTest` (opt-in). They are ordinary Kotlin interop/opt-in/style warnings, none
  pointing at a classpath problem, and none are errors.
- The same 2 main-source warnings as the earlier main probe reappear (they follow the
  `PacketProcessor.kt` code, not this probe).

## Next step

- Test sources compile as a whole against the current working tree: **no cross-stream merge
  errors** in this probe (exit 0 for both steps).
- This probe is not a substitute for the Gradle gates (KSP rerun, resource processing,
  lint/detekt/ktlint, **test execution**, R8). When the integration branch is assembled, run
  `JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew testDebugUnitTest` (and the quality gates) as
  the authoritative check - this probe proves compilation only, not test behavior.
- Reproducibility caveat: the dependency classpath is a snapshot of the last debug unit-test lint
  model, the KSP/Hilt/R outputs come from the last build, and the main output was recompiled from
  a moving working tree; a dependency, KSP or main-source change after this run would not be
  reflected here. Rerun `run.sh` in the work directory to refresh.
