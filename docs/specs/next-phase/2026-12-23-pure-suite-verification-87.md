# Pure JVM suite verification · stream L73 (JschAlgorithmWhitelistTest)

> 2026-12-23 resource-leak wave, READ-ONLY verification stream: no Gradle, no source/test/script/CI/AGENTS.md
> edits, no git writes. The only file written is this report.
> Artifacts live outside the repo:
> `/private/var/folders/mj/b6hydlsn38qfzttbkjbkrtxr0000gn/T/opencode/L73-verify`.
> Verified snapshot: working tree at HEAD `391efd8` plus **345 uncommitted files** from concurrent streams.
> `JschSshClient.kt` is modified in the working tree; `JschSessionAlgorithms.kt` and
> `JschAlgorithmWhitelistTest.kt` are at HEAD. The on-disk sources were compiled, not `HEAD`.

## Toolchain

No Gradle was started and nothing was downloaded. Every artifact came from the local Gradle cache
(`~/.gradle/caches/modules-2/files-2.1/`), the installed Android SDK, or generated files from the last local build.

| Role | Artifact | Version |
|---|---|---|
| JVM | Homebrew `openjdk@17` (`/opt/homebrew/opt/openjdk@17`) | 17.0.20.1+0 |
| Kotlin compiler | `org.jetbrains.kotlin:kotlin-compiler-embeddable` (`org.jetbrains.kotlin.cli.jvm.K2JVMCompiler`) | 2.4.20 |
| Compose compiler plugin | `kotlin-compose-compiler-plugin-embeddable` (`-Xplugin`, needed by production sources) | 2.4.20 |
| Stdlib | `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 |
| Test framework | `junit:junit` + `org.hamcrest:hamcrest-core` | 4.13.2 / 1.3 |
| SSH library under test | `com.github.mwiede:jsch` (manifest `Implementation-Version: 2.28.7`, `Multi-Release: true`) | 2.28.7 |
| BouncyCastle | `org.bouncycastle:bcprov-jdk18on` | 1.85.2 |
| Android SDK stubs (compile) | `platforms/android-37.0/android.jar` | API 37 |
| Android stubs (runtime) | AGP mockable `android.jar` (`~/.gradle/caches/9.5.0/transforms/3588a8f6…/transformed/android.jar`) | AGP 9.5.0 |
| Dependency classpath | 135 dependency jars reconstructed from the debug unit-test lint model + `R.jar` + `BuildConfig` classes + `android.jar` = **138 entries** | snapshot of last build |
| Generated sources | `app/build/generated/ksp/debug` (5 `.kt`, 193 `.java`) passed as sources | last build |

Method (all output outside the repo):

1. **Compile production sources**: all **291** real `app/src/main/java/**/*.kt` files plus the KSP-generated
   sources, with `-jvm-target 17 -opt-in=kotlin.RequiresOptIn -no-jdk -no-stdlib -Xplugin=<compose>` against
   the 138-entry classpath → **exit 0, 1651 classes**. **No production code was stubbed, trimmed or replaced.**
   Two warnings, both pre-existing interop noise identical to the earlier main-compile probe:
   `PacketProcessor.kt:157:65` and `:183:65` "Java type mismatch … `ParsedPacket?` … `ParsedPacket`".
2. **Compile the target suite**: `JschAlgorithmWhitelistTest.kt` alone with `-Xfriend-paths=out-main`
   (Gradle's same-module `internal` visibility), `-jvm-target 17`, against `out-main` + JUnit + JSch +
   bcprov + stdlib + the dependency classpath → **exit 0**, empty log.
3. **Run**: `java -cp out-test:out-main:jsch-2.28.7.jar:bcprov-jdk18on-1.85.2.jar:junit-4.13.2.jar:
   hamcrest-core-1.3.jar:kotlin-stdlib-2.4.20.jar:kotlinx-coroutines-core-jvm-1.10.1.jar:<mockable android.jar>
   org.junit.runner.JUnitCore cn.srv0.sshinjector.data.remote.ssh.JschAlgorithmWhitelistTest`,
   cwd = repo root.

No hand-written stubs at all. The only runtime substitute is AGP's mockable `android.jar` (the jar Gradle
unit tests use with `unitTests.returnDefaultValues = true`); the suite never actually calls into it.

## Suite

| Suite | Subject under test (verbatim sources) | Dependency surface |
|---|---|---|
| `cn.srv0.sshinjector.data.remote.ssh.JschAlgorithmWhitelistTest` (11 tests) | `JschSshClient` companion facade (`JschSshClient.kt`) → `JschSessionAlgorithms` (`JschSessionAlgorithms.kt`): KEX / host-key / pubkey / cipher / MAC whitelists, `applyAlgorithmWhitelist`, `hostKeyAlgorithms` | JUnit + **real JSch 2.28.7** + **real bcprov 1.85.2** + real production classes |

The 11 `@Test` methods pin: the whitelist lands under the config keys JSch actually reads
(`kex`/`server_host_key`/`PubkeyAcceptedAlgorithms`/`cipher.*`/`mac.*`); PQ hybrid KEX first; ECDH kept
for the Android MR-JAR case; no weak/legacy algorithms anywhere; Ed25519→P-384 order for new hosts; pinned
host-key type stays first; RSA maps to `rsa-sha2-512` without reintroducing `ssh-rsa`; pinned-but-unknown
type falls back to the legacy order; every name is registered in JSch's own registry; the `com.jcraft.jsch.bc.*`
implementations and BC classes are loadable; the KEX list survives both client and server capability losses.
The file has no `@Ignore`, no `Assume.`, no `runCatching`-swallowed assertions.

## Results

| Item | Result |
|---|---|
| Main-source compile | **PASS** — exit 0, 1651 classes, 2 pre-existing warnings |
| Test compile | **PASS** — exit 0 |
| Test count | **11** (`grep -c '@Test'` = 11; matches the run) |
| Failures / errors / skipped | **0 / 0 / 0** |
| Run | **PASS** — `OK (11 tests)`, 0.208 s |
| Repeat runs | 3 further runs, all `OK (11 tests)` (deterministic, no flake observed) |
| Sensitivity check (bcprov removed from the runtime classpath) | 10/11 pass; the BC loadability test fails as designed (see below) |

The sensitivity run is evidence the suite is not vacuous: with bcprov absent,
`bc backed implementations and bouncycastle are loadable` fails with
`NoClassDefFoundError: org/bouncycastle/crypto/CipherParameters` at `JschAlgorithmWhitelistTest.kt:168`,
while the other 10 tests still pass. In the real configuration (bcprov present) all 11 pass.

## Failures

None in the target configuration (real JSch 2.28.7 + real bcprov 1.85.2), so there is no first failure of
the suite to record.

The only failure observed was the deliberate sensitivity run without bcprov:

```
1) bc backed implementations and bouncycastle are loadable(cn.srv0.sshinjector.data.remote.ssh.JschAlgorithmWhitelistTest)
java.lang.NoClassDefFoundError: org/bouncycastle/crypto/CipherParameters
	at java.base/java.lang.Class.forName0(Native Method)
	at java.base/java.lang.Class.forName(Class.java:377)
	at cn.srv0.sshinjector.data.remote.ssh.JschAlgorithmWhitelistTest.bc backed implementations and bouncycastle are loadable(JschAlgorithmWhitelistTest.kt:168)
```

That is expected environment behavior (the production build declares bcprov), not a product defect.

## Limitations

- **No Gradle**: no KSP regeneration, no resource compilation, no JUnit XML, no test filtering, and none of
  the quality gates (ktlint/detekt/lint/coverage/mutation) ran. This verifies 1 suite (11 tests), not the rest
  of the ~950-test suite.
- **JVM, not Android**: on JDK 17 JSch's `Multi-Release` `META-INF/versions/*` variants are active, whereas
  D8 on Android keeps the Java 8 base classes. The BC-backed `com.jcraft.jsch.bc.*` path is therefore verified
  only by direct `Class.forName` loadability, not by JSch's actual algorithm-selection/filtering behavior.
- **Hand-assembled dependency graph**: 138 classpath entries from the lint-model snapshot, not Gradle's exact
  resolved graph.
- **Generated inputs**: KSP sources, `R.jar` and `BuildConfig` come from the last local build.
- **Working-tree state**: 345 uncommitted files at run time and `JschSshClient.kt` modified by a concurrent
  stream; results may not match another checkout. The whole-tree main compile passed at this snapshot, so no
  concurrent edit was mid-break at compile time.
- Run on 2026-12-23 16:37 CST; sources were compiled starting ~16:33 CST.

## Verdict

- `JschAlgorithmWhitelistTest`: **PASS** (11/11) against real production sources, real JSch 2.28.7 and real
  bcprov 1.85.2.
- Compile: **PASS** (main sources and test both exit 0).
- **No real bug found** in this stream.
