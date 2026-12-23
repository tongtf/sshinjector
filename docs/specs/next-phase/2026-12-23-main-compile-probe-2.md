# Main-source compile probe #2 (stream L79)

Read-only re-run of the stream-L51 compile probe (see `2026-12-23-main-compile-probe.md` for the
original recipe) because many files changed since. **All of `app/src/main/java`** was compiled as a
whole with the cached Kotlin 2.4.20 compiler against the same dependency snapshot, reusing the
existing KSP-generated sources in `app/build` read-only. Nothing in the repository was modified
except this report; no Gradle command was run and no git write was performed.
Work directory (outside the repo, reused from probe #1):
`/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/main-compile-probe`.

Compiled tree state: `HEAD = 391efd8` **plus the uncommitted working tree** (78 changed files under
`app/src/main/java` at probe time: 64 modified + 14 untracked) - i.e. this probe compiled exactly
what is on disk now, not the HEAD commit.

## Toolchain

Identical to probe #1 (nothing was downloaded or rebuilt):

| Role | Component | Version |
| --- | --- | --- |
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable`, entry `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler` | 2.4.20 |
| Compose compiler plugin | `kotlin-compose-compiler-plugin-embeddable` (passed as `-Xplugin`) | 2.4.20 |
| Compiled-against stdlib | `org.jetbrains.kotlin:kotlin-stdlib` (on the dependency classpath, `-no-stdlib`) | 2.4.20 |
| Android platform jar | API 37 `android.jar` from `/opt/homebrew/share/android-commandlinetools/platforms/android-37.0/android.jar` (supplies the `java.*` stubs too, hence `-no-jdk`) | API 37 |
| Dependency classpath | **135 jars** from the debug unit-test lint model (unchanged `deps.txt` from probe #1, re-validated by reuse: every path existed) | snapshot of the last build |
| Generated symbols | `R.jar` (`app/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar`) and `BuildConfig`/Hilt aggregated-deps classes (`app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes`) | last build |
| KSP-generated sources (read-only) | `app/build/generated/ksp/debug/kotlin` (**5 `.kt`**, Room `_Impl`s) and `app/build/generated/ksp/debug/java` (**193 `.java`**, Hilt/Room), passed as sources for resolution | last build |

## Command

The probe is driven by the same `run.sh` in the work directory; only the main source list was
regenerated (`find app/src/main/java -name '*.kt' | sort`, now **292** files, up from 291). Core:

```bash
JAVA=/opt/homebrew/opt/openjdk@17/bin/java
G=~/.gradle/caches/modules-2/files-2.1
KC=<colon-joined>{kotlin-compiler-embeddable-2.4.20.jar, kotlin-stdlib-2.4.20.jar,
   kotlin-script-runtime-2.4.20.jar, kotlin-daemon-embeddable-2.4.20.jar,
   trove4j-1.0.20200330.jar, annotations-23.0.0.jar, kotlinx-coroutines-core-jvm-1.10.1.jar}
COMPOSE=$G/org.jetbrains.kotlin/kotlin-compose-compiler-plugin-embeddable/2.4.20/.../kotlin-compose-compiler-plugin-embeddable-2.4.20.jar
DEPS=$(paste -sd: deps.txt)              # 135 lint-model jars + R.jar + javac classes dir + android.jar
SRCS=$(cat srcs-main.txt srcs-ksp-kt.txt srcs-ksp-java.txt)   # 490 files

$JAVA -Xmx5g -cp "$KC" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-jdk -no-stdlib \
  -classpath "$DEPS" \
  -d out \
  -jvm-target 17 \
  -opt-in=kotlin.RequiresOptIn \
  -Xplugin="$COMPOSE" \
  $SRCS > compile.log 2>&1
```

(`-jvm-target 17` / `-opt-in=kotlin.RequiresOptIn` mirror `app/build.gradle.kts`; `-no-jdk
-no-stdlib` mirror AGP.)

## Results

| Item | Value |
| --- | --- |
| Exit code | **0** |
| Errors | **0** (empty error list) |
| Warnings | **2** |
| Output | **1653** `.class` files in `out/` (probe #1: 1652; includes the Room `_Impl` classes, e.g. `AppDatabase_Impl.class`, proving the KSP Kotlin sources were really compiled) |

The two warnings, verbatim (repo-relative, identical text and locations to probe #1):

```
app/src/main/java/cn/srv0/sshinjector/domain/vpn/PacketProcessor.kt:157:65: warning: Java type mismatch: inferred type is 'IpPacketParser.ParsedPacket?', but 'IpPacketParser.ParsedPacket' was expected.
app/src/main/java/cn/srv0/sshinjector/domain/vpn/PacketProcessor.kt:183:65: warning: Java type mismatch: inferred type is 'IpPacketParser.ParsedPacket?', but 'IpPacketParser.ParsedPacket' was expected.
```

Both point at `parseTarget.get()` (a `ThreadLocal` platform type) in
`IpPacketParser.parseIpv4Header(...)` / `parseIpv6Header(...) ?: return dropUnhandled()`.

## Classification

- **Errors: none** - there is no error to classify as a real cross-stream merge error vs. a
  classpath/toolchain artifact.
- **Warnings: pre-existing interop noise, not merge artifacts.** Same two Kotlin/Java
  platform-nullability warnings on `ThreadLocal.get()` as probe #1, same lines. Not errors, not new,
  and no indication of a broken classpath.

## Next step

- Main sources (HEAD + 78 changed files, 292 `.kt` + 5 KSP `.kt` + 193 KSP `.java`) compile as a
  whole: **no cross-stream merge errors** in this probe (exit 0).
- This probe is not a substitute for the Gradle gates (KSP rerun, resource processing, lint/detekt/
  ktlint, tests, R8). When the integration branch is assembled, run the usual
  `JAVA_HOME=/opt/homebrew/opt/openjdk@17 ./gradlew assembleDebug` (and the quality gates) as the
  authoritative check.
- If KSP output is regenerated after further edits, rerun `run.sh`; if a new error points into
  `app/build/generated/ksp`, first check whether the generated snapshot is stale before treating it
  as a source error.
- Reproducibility caveat: the dependency classpath is the unchanged `deps.txt` snapshot of the last
  debug unit-test lint model and the KSP/Hilt/R outputs come from the last build - a dependency or
  KSP change after that build would not be reflected here.
