# Pure suite verification 13: LogRedactionTest

Stream 245 (security/performance wave), read-only verification stream.
Date: 2026-12-23. Workspace: `/Users/tongtengfei/workspace/sshinjector`.

## Toolchain

Hand-assembled from the local Gradle cache, no Gradle invoked:

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17.0.20.1 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable-2.4.20.jar` (run as `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) |
| Compiler runtime deps | `kotlin-stdlib-2.4.20.jar`, `kotlinx-coroutines-core-jvm-1.10.2.jar`, `annotations-23.0.0.jar` (all required on the compiler's own classpath) |
| Kotlin stdlib (target) | `kotlin-stdlib-2.4.20.jar` |
| Test framework | `junit-4.13.2.jar` + `hamcrest-core-1.3.jar` |

Compilation output went to a temp directory outside the repo
(`/private/var/folders/mj/.../T/opencode/stream-245-logredaction/out`); the repository was not modified.

## Suite

- `app/src/test/java/cn/srv0/sshinjector/ui/screen/settings/LogRedactionTest.kt`
- Under test: `app/src/main/java/cn/srv0/sshinjector/ui/screen/settings/LogRedaction.kt`
- Pure JVM (`redactForExport` / `exportText`), no Android dependency, no stubs needed.

Compile command (essence):

```bash
java -cp kotlin-compiler-embeddable-2.4.20.jar:kotlin-stdlib-2.4.20.jar:kotlinx-coroutines-core-jvm-1.10.2.jar:annotations-23.0.0.jar \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-reflect \
  -classpath kotlin-stdlib-2.4.20.jar:junit-4.13.2.jar:hamcrest-core-1.3.jar \
  -d <tmp>/out LogRedaction.kt LogRedactionTest.kt
```

Compile result: **success** (exit 0). Only two benign warnings: the compiler could not find
`kotlin-stdlib.jar` / `kotlin-script-runtime.jar` in a Kotlin home directory (stdlib was supplied
explicitly via `-classpath`).

Run command (essence):

```bash
java -cp <tmp>/out:kotlin-stdlib-2.4.20.jar:junit-4.13.2.jar:hamcrest-core-1.3.jar \
  org.junit.runner.JUnitCore cn.srv0.sshinjector.ui.screen.settings.LogRedactionTest
```

## Results

- Test count: **42**
- Failures: **0**, errors: **0**, skipped: **0**
- JUnit reported time: **0.958 s**; wall clock for the JVM run: **~1.05 s** (JDK 17, macOS/darwin, Apple Silicon)
- JUnit output: `OK (42 tests)`

## Failures

None. No first failure to report.

## Limitations

- The suite was run once on this machine; no stress repetition and no other JDK/architecture was tried.
- The 1MB adversarial and 1000-round fuzz cases are timing-guarded (`< 5000 ms`), so a very slow
  machine could in principle flip those guards, but here the whole suite finished in under 1 s.
- This verifies the pure JVM logic only; it says nothing about how `LogRedaction` is wired into the
  Android export/clipboard UI, which would need instrumentation or device testing.
- Hand-assembled toolchain (embeddable compiler + cached jars) may differ subtly from the Gradle
  build's exact compiler flags, though both use Kotlin 2.4.20 and JDK 17.

## Verdict

**PASS** - all 42 tests green. No real bug found in `LogRedaction.kt`.
