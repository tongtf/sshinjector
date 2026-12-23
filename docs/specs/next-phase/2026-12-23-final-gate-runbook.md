# Final gate runbook (resource-leak wave)

Defines how to run the full gate set once at the end of the wave. **No gate listed here has been run for
this wave yet** - this file only records the sequence, criteria and fallbacks.

## 1. Preconditions

- No stream is editing sources any more; review `git status` and wait until the working tree is quiescent.
- JDK 17 (the machine ships no system JDK): `export JAVA_HOME=/opt/homebrew/opt/openjdk@17`.
- The Android SDK path comes from `local.properties` (`sdk.dir`); do not hardcode it here.
- Run every command from the repository root, in the order below.

## 2. Command sequence

Each Gradle command is a **separate invocation** (see caveats):

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
./gradlew assembleDebug
./gradlew testDebugUnitTest
./gradlew ktlintCheck
./gradlew detekt
./gradlew lint
./gradlew assembleDebugAndroidTest
python3 scripts/check_file_size.py --strict
python3 scripts/check_layering.py --strict
python3 scripts/check_test_baseline.py
python3 scripts/mutation_smoke.py --working-tree
./gradlew createDebugUnitTestCoverageReport -Pcoverage
python3 scripts/check_coverage.py
```

## 3. Pass criteria and failure handling

| Step | Pass criterion | On failure |
| --- | --- | --- |
| `assembleDebug` | exit 0; Kotlin warnings reviewed | fix compile error/warning in the owning stream's file |
| `testDebugUnitTest` | exit 0, no failures | fix code or test; never delete a test or add `@Ignore` (`TestHygieneTest` bans both) |
| `ktlintCheck` | exit 0, no style violations | fix style (line length 120, indent 4, continuation 8) |
| `detekt` | exit 0 | address the finding (`detekt.yml` holds the whitelist) |
| `lint` | exit 0, no lint errors | fix; `NewApi`/`ObsoleteSdkInt` are the only automatic gate for minSdk 33 |
| `assembleDebugAndroidTest` | exit 0 (compiles) | fix androidTest compile breakage - it is compiled, never executed, in CI |
| `check_file_size.py --strict` | 0 violations (600-line budget) | split the file (facade + same-package collaborators); allowlist only with reason + expiry |
| `check_layering.py --strict` | 0 findings | move the implementation behind the domain port (see AGENTS.md architecture) |
| `check_test_baseline.py` | `tests >= min_tests` (currently 2342) and `skipped == 0` | restore tests; a deliberate reduction is an explicit baseline change |
| `mutation_smoke.py --working-tree` | every mutation is caught | strengthen the test or update the script alongside the refactor |
| `check_coverage.py` | no package down > 0.5pp, absolute minimums and overall minimum held | restore coverage; never lower the baseline to go green |

Baseline updates only from a green run: `python3 scripts/check_test_baseline.py --update` rewrites
`scripts/test-baseline.json` with `min_tests = actual count` (baseline may only rise), and
`python3 scripts/check_coverage.py --update` rewrites `scripts/coverage-baseline.json` only if coverage rose.

## 4. Known caveats

- On CI, ktlint / detekt / lint must be separate Gradle invocations: detekt + lint in one invocation OOMs the runner.
- Mutation anchors need `--working-tree` while the wave is uncommitted: default mode mutates a HEAD worktree and misses working-tree changes.
- Coverage needs `--update` only if it rose; a falling number is a regression, not a new baseline.
- `assembleDebugAndroidTest` only compiles androidTest - `connectedDebugAndroidTest` does not run automatically, so stale androidTest is not caught by the gate.
- The real-device matrix is manual: `docs/specs/2026-10-18-device-verification-checklist.md` (S0-S60; the list keeps growing - always read the file, not this range).

## 5. Rollback: owning reports to consult

If a gate fails, do not lower the gate; read the owning report first:

- Compile/test failures: `app/build/reports/tests/testDebugUnitTest/` plus the owning stream's report under `docs/specs/next-phase/`.
- ktlint: `app/build/reports/ktlint/`; detekt: `app/build/reports/detekt/`; lint: `app/build/reports/lint-results-debug.{html,txt}`.
- Structure gates: script output and `docs/specs/2026-12-22-code-quality-refactor-plan.md` (§0.1 rules).
- Mutation smoke: script output (surviving mutation or missing anchor) and `docs/specs/2026-11-30-test-coverage-plan.md`.
- Coverage: `app/build/reports/coverage/test/debug/report.xml` and `docs/specs/2026-11-30-test-coverage-plan.md`.
