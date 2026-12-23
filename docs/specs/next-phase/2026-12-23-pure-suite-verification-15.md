# Pure suite verification 15 — `HostKeyTrustGateTest`

Stream 248 (security/performance wave, read-only verification). Date: 2026-12-23.

Scope: compile and run `app/src/test/java/cn/srv0/sshinjector/data/remote/ssh/HostKeyTrustGateTest.kt`
against the real production sources, without Gradle.

## Toolchain

Everything came from the local Gradle cache; no Gradle, no network, no repo writes
(all output went to a temp dir under `$TMPDIR/opencode`).

| Component | Artifact |
| --- | --- |
| JDK | Homebrew OpenJDK 17.0.20.1 (`/opt/homebrew/opt/openjdk@17`) |
| Kotlin compiler | `kotlin-compiler-embeddable:2.4.20` (invoked as `K2JVMCompiler`, JVM backend) |
| Kotlin stdlib | `kotlin-stdlib:2.4.20` |
| Coroutines | `kotlinx-coroutines-core-jvm:1.10.1` + `kotlinx-coroutines-test-jvm:1.10.1` (matches `app/build.gradle.kts`) |
| Test framework | `junit:4.13.2` + `hamcrest-core:1.3` |
| Compiler runtime extras | `kotlinx-coroutines-core-jvm:1.10.1`, `org.jetbrains:annotations:23.0.0` (the 2.4.20 embedded compiler needs both on its own classpath) |

## Suite

Sources compiled together in one kotlinc invocation (same module, so `internal`
members like `AppLogHub.resetForTest()` and `HostKeyTrustCoordinator.pendingCount()`
are visible, exactly as in the app module):

Production:
- `app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/HostKeyTrustGate.kt`
- `app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/HostKeyTrustCoordinator.kt`
- `app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/HostKeyTrustAnswer.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/obs/AppLogHub.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/obs/LogLevel.kt`
- `app/src/main/java/cn/srv0/sshinjector/domain/obs/LogLine.kt` (transitive dependency of `AppLogHub`)
- `app/src/main/java/cn/srv0/sshinjector/domain/obs/AppMetrics.kt` (the test's `@Before` calls `resetSession()`; `AppLogHub.addLog` calls `record()`)
- `app/src/main/java/cn/srv0/sshinjector/domain/vpn/HostKeyTrustDecision.kt` (`HostKeyPresentation`, pure logic, no Android/JSch imports)

Stub (documented, kept outside the repo in the temp dir):
- `VpnController.kt` — `object VpnController` in package `cn.srv0.sshinjector.domain.usecase`
  exposing only `fun appLog(message: String, level: LogLevel = LogLevel.INFO)` which forwards to
  `AppLogHub.appLog`. The real `VpnController` pulls in Android/Hilt/Room and the whole data plane;
  `HostKeyTrustGate` only uses this one companion entry point. Forwarding to `AppLogHub` (rather than
  a no-op) preserves the behaviour the test asserts on: the `cancelAll` degradation path's WARNING
  must land in the audit ring.

Test:
- `app/src/test/java/cn/srv0/sshinjector/data/remote/ssh/HostKeyTrustGateTest.kt`

## Results

- Compile: **success**, exit 0, no warnings.
- Run (`org.junit.runner.JUnitCore`): **OK (28 tests)**, exit 0, 0 failures, 0 errors, 0 skipped.
- Test count matches the source: 28 `@Test` annotations, expected 28, executed 28.
- Stability: 4 consecutive runs, all `OK (28 tests)` (the suite uses `runTest` virtual time,
  so this is expected determinism, not luck).

## Failures

None. No first failure to report.

## Limitations

- Only the files listed above were compiled. Real `VpnController` was replaced by a stub, so this
  run says nothing about `VpnController`'s own logging/throttling behaviour, only about how
  `HostKeyTrustGate` uses its `appLog` entry point.
- No Android runtime involved: all of these sources are pure JVM. Android-specific integrations
  (Compose dialog wiring, `MainActivity` `onStart`/`onStop` driving `setUiAvailable`) are not covered.
- No Gradle means no ktlint/detekt/lint gates and no JaCoCo coverage were run; this is a
  compile-and-execute check only.
- Compiler version (2.4.20) and coroutines/JUnit versions match what the project resolves, but the
  exact dependency graph was not resolved by Gradle, so a version mismatch elsewhere in the module
  would not be caught here.

## Verdict

**PASS** — 28/28 tests green against the real gate/coordinator/answer/log-hub sources.
**No real bug found** in `HostKeyTrustGate` / `HostKeyTrustCoordinator` / `HostKeyTrustAnswer` by this suite.
