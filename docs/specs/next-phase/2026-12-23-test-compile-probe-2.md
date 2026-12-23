# Test-source compile probe #2 (stream L115)

Read-only re-run of the stream-L56 test compile probe (`2026-12-23-test-compile-probe.md`) because
many test files changed since. **All of `app/src/test/java`** was compiled as a whole against a
**freshly recompiled main output** of the current working tree. Nothing in the repository was
modified except this report; no Gradle command was run and no git write was performed.

Work directory (outside the repo, reused from probe #1, same `run.sh` and `deps.txt`):
`/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/test-compile-probe`.

Compiled tree state: `HEAD = 391efd8` **plus the uncommitted working tree** (378 changed entries in
`git status` at probe time - other streams edit concurrently - 79 of them under
`app/src/main/java` and 143 under `app/src/test/java`) - i.e. this probe compiled exactly what was
on disk at 16:59-17:01 CST, not the HEAD commit. Test sources: **261** `.kt` files (0 Java;
probe #1 had 258). Main sources: **292** `.kt`.

## Toolchain

Identical to probe #1; all artifacts from the local Gradle cache, the local Android SDK or the
already-built `app/build` outputs; nothing downloaded.

| Role | Component | Version |
| --- | --- | --- |
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable`, entry `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler` | 2.4.20 |
| Compose compiler plugin | `kotlin-compose-compiler-plugin-embeddable` (passed as `-Xplugin`) | 2.4.20 |
| Compiled-against stdlib | `org.jetbrains.kotlin:kotlin-stdlib` (on the classpath, `-no-stdlib`) | 2.4.20 |
| Android platform jar | API 37 `android.jar` from `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` (supplies `java.*` stubs, hence `-no-jdk`) | API 37 |
| Dependency classpath | **138 entries** from `deps.txt` (unchanged from probe #1: 135 lint-model jars + `R.jar` + `BuildConfig`/Hilt javac classes + `android.jar`, reconstructed from `app/build/intermediates/unit_test_lint_model/debug/generateDebugUnitTestLintModel/debug-artifact-libraries.xml`); every path re-verified to exist this run | snapshot of the last build |
| Main classpath | **freshly compiled `main-out/`** from this run (292 main `.kt` + 5 KSP Kotlin + 193 KSP Java sources), also passed via `-Xfriend-paths` for `internal` access | this run |
| Generated symbols | `R.jar` and `BuildConfig`/Hilt javac classes from `app/build/intermediates` | last build |
| KSP-generated sources | `app/build/generated/ksp/debug/{kotlin,java}` read-only | last build |

## Command

`bash run.sh` in the work directory above (same script as probe #1; only the source lists were
regenerated: `find app/src/main/java -name '*.kt' | sort` = 292, `find app/src/test/java -name '*.kt' | sort` = 261). Core:

```bash
JAVA=/opt/homebrew/opt/openjdk@17/bin/java
G=~/.gradle/caches/modules-2/files-2.1
KC=<colon-joined>{kotlin-compiler-embeddable-2.4.20.jar, kotlin-stdlib-2.4.20.jar,
   kotlin-script-runtime-2.4.20.jar, kotlin-daemon-embeddable-2.4.20.jar,
   trove4j-1.0.20200330.jar, annotations-23.0.0.jar, kotlinx-coroutines-core-jvm-1.10.1.jar}
COMPOSE=$G/org.jetbrains.kotlin/kotlin-compose-compiler-plugin-embeddable/2.4.20/.../kotlin-compose-compiler-plugin-embeddable-2.4.20.jar
DEPS=$(paste -sd: deps.txt)        # 138 entries

# step 1: fresh main classes
$JAVA -Xmx5g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-jdk -no-stdlib -classpath "$DEPS" -d main-out \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xplugin="$COMPOSE" \
  $(cat srcs-main.txt srcs-ksp-kt.txt srcs-ksp-java.txt) > main-compile.log 2>&1

# step 2: all test sources against the fresh main output, friend path for internal access
$JAVA -Xmx5g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-jdk -no-stdlib -classpath "$DEPS:main-out" \
  -Xfriend-paths="$(pwd)/main-out" -d test-out \
  -jvm-target 17 -opt-in=kotlin.RequiresOptIn -Xplugin="$COMPOSE" \
  $(cat srcs-test.txt) > test-compile.log 2>&1
```

`-jvm-target 17` / `-opt-in=kotlin.RequiresOptIn` mirror `app/build.gradle.kts`; `-no-jdk -no-stdlib`
mirror AGP; `-Xfriend-paths` mirrors the Gradle unit-test friend path. Total wall time 57s.

## Results

| Step | Exit code | Errors | Warnings | Output |
| --- | --- | --- | --- | --- |
| Main recompile (`main-out/`) | **0** | **0** | **2** | 1655 `.class` files |
| Test compile (`test-out/`) | **1** | **9** | **0** | 0 `.class` files (compiler produces no output on error) |

Main warnings (same two as probe #1, `PacketProcessor.kt` `ThreadLocal.get()` platform nullability):
`PacketProcessor.kt:157:65` and `PacketProcessor.kt:183:65`, both
`Java type mismatch: inferred type is 'IpPacketParser.ParsedPacket?', but 'IpPacketParser.ParsedPacket' was expected.`

The 9 test errors, verbatim (repo-relative, all in one file):

```
app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:26:27: error: unresolved reference 'anyBoolean'.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:27:27: error: unresolved reference 'anyInt'.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:28:27: error: unresolved reference 'anyLong'.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:150:17: error: unresolved reference 'anyBoolean'.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:151:17: error: unresolved reference 'anyInt'.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:152:17: error: unresolved reference 'anyLong'.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:153:17: error: unresolved reference 'anyLong'.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:154:17: error: unresolved reference 'anyLong'.
app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:156:17: error: unresolved reference 'anyLong'.
```

The 0 test warnings are expected, not an improvement: the compiler aborts on these frontend errors
before reaching the phases that produced probe #1's 20 pre-existing warnings.

## Classification

- **All 9 errors: one real source error, not a classpath/toolchain artifact.**
  `TcpSessionScopeTest.kt` is a **new, untracked** test file (`git status` = `??`) written by
  another stream. It does `import org.mockito.kotlin.anyBoolean / anyInt / anyLong`, but
  `mockito-kotlin` has no such functions:
  - the project pins `org.mockito.kotlin:mockito-kotlin:5.4.0` (`app/build.gradle.kts:251`), and the
    `deps.txt` snapshot contains exactly that version;
  - `javap` over **every class** in `mockito-kotlin-5.4.0.jar` finds no `anyBoolean` / `anyInt` /
    `anyLong` (`MatchersKt` only offers generic `any()`, `anyOrNull()`, `eq`, `argThat`, ...);
  - it is the only jar on the 138-entry classpath that provides `org/mockito/kotlin/MatchersKt.class`,
    so no shadow copy can supply them;
  - every other test imports these matchers from `org.mockito.ArgumentMatchers`
    (e.g. `MainViewModelActionsTest.kt:44`, `KnownHostsHostKeyRepositoryTest.kt:23`), and
    `org.mockito.ArgumentMatchers.anyInt()` exists in mockito-core 5.12.0.
  The real Gradle `testDebugUnitTest` compile would fail on the same lines, so this is a genuine
  cross-stream source error, not a probe artifact.
- **Main warnings: pre-existing interop noise**, identical to probe #1 and main probe #2, not merge
  artifacts.

## Next step

- The owning stream of `TcpSessionScopeTest.kt` should change the three imports (and they are used
  as plain arguments at lines 150-156) to `org.mockito.ArgumentMatchers.anyBoolean / anyInt /
  anyLong`, or use mockito-kotlin's generic `any<Boolean>() / any<Int>() / any<Long>()`. Then rerun
  `bash run.sh` in the work directory; this probe should come back to exit 0.
- This probe is not a substitute for the Gradle gates: when the integration branch is assembled,
  run `JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew testDebugUnitTest` (and the quality gates)
  as the authoritative check.
- Reproducibility caveat: the dependency classpath is a snapshot of the last debug unit-test lint
  model and the KSP/Hilt/R outputs come from the last build; the main output was recompiled from a
  moving working tree. A dependency, KSP or main-source change after this run would not be
  reflected here.
