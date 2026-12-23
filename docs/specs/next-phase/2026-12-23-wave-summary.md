# 2026-12-23 wave summary · flow-logic Top10 + resource-leak Top10

> Stream L165. Every claim is backed by a tree marker (`file:line`) or an on-disk report; unconfirmed items are marked 待复核.

## 1. Two waves

**Flow-logic Top10** (`2026-12-23-flow-logic-wave-plan.md`): 10 planned streams (F1–F10, "十路并行") for flow/lifecycle/ordering defects; §0 re-verified all 10 as confirmed (gate visibility, non-atomic DNS delivery window, `DnsResponse` generation, SSH IO `CallerRuns`, synchronous known_hosts migration, `PooledSession` equals, `clear()` vs in-flight trim, wall-clock planner, non-atomic usage eviction, dangling last-server id). The rolling status snapshot records 12 tree-marked streams (F1–F11, F13), 18 report-marked streams (F12…F54) and 5 in flight (F14/F19/F26/F28/F29); the exact number of streams that ran is 待复核 (rolling snapshot only: the status lists F1–F54, the plan's unclaimed list references 流64, and there is no stream roster).

**Resource-leak Top10** (`2026-12-23-resource-leak-wave-plan.md`): 10 planned streams (L1–L10) for lifecycle leaks; all 10 are DONE with tree markers (§2). 5 guard streams are marked PASS (L13→r50, L14→r51, L24→r53, L28→r57, L31→r59); at the snapshot 15 more were in flight (L12, L15–L23, L25–L27, L29–L30) and later streams ran up to at least L169 (test compile probe #3); total count 待复核 (no stream roster, rolling snapshot).

## 2. Landed code changes (only tree-marked items)

- **DNS delivery tagging**: `DnsResponse.generation` has no default (`DnsInterceptor.kt:409`) and delivery rechecks it (`DnsResponseQueue.kt:43,75,152`); the TUN outlet carries an immutable `sessionTag` and `writeBlockingTagged` rejects mismatches before enqueue (`VpnTunIo.kt:304,337,378-382,440-453`). Design `2026-12-23-dns-delivery-generation-design.md` (166 lines). Reports #71 (generation + source guard, 16), #25/#100, #73/#93 PASS.
- **TunWriter close/settlement**: `close()` CASes under `acceptLock` (write's check+offer in the same section), then bounded join → `stuckJoins` → close stream → second bounded join → `failRemaining` (`TunWriter.kt:379-399`); interrupted join still reports liveness (`:410-417`); `awaitSettled` has a bounded abandonment budget with `abandonedSettles` (`:316-366`). Reports #108 (30) and #53 PASS; #91 flaky by the test's own race.
- **Session scope/generation**: `TcpSessionScope` compares the captured generation inside one lock and `reset()` calls `session.rotate()` (`TcpHandshake.kt:66-120`; `TcpStateMachine.kt:597`); `markSynSent` runs under the conn monitor so `Closed` stays terminal (`TcpStateMachine.kt:250-254`); `DomainStatsStore.sessionEpoch` stops a stale sweep from evicting new entries (`DomainStatsStore.kt:320-335`). Reports #99, #45/#109, #151 PASS.
- **SSH IO admission policy**: critical caller threads (`main`/`tun-writer`/`DefaultDispatcher-worker*`) go to the bounded overflow (2 threads + 64 queue) instead of inline blocking SSH; overflow full → `overflowDropped` count + throttled WARNING + `SshIoDispatchRejectedException` (`SshIoDispatcher.kt:231-252,354,366`). Reports #21/#44/#66 PASS.
- **Trust coordinator**: `HostKeyTrustGate.uiAvailable` defaults false, opened only in `MainActivity.onStart`, closed in `onStop` with a rotation exemption (`HostKeyTrustGate.kt:80`, `MainActivity.kt:107-128`); `HostKeyTrustCoordinator` races `Pending.cancelled` against the UI answer, completes `cancelled` on the conflict path, and completes `result` outside the lock (`HostKeyTrustCoordinator.kt:188-189,291-306`). Reports #15/#27/#101, #52/#102, #120, #36 PASS.
- **Migration/DNS scheduler scopes**: process-wide `@KnownHostsMigrationScope` singleton (`KnownHostsMigrator.kt:31-57`, injected in `JschKnownHosts.kt:207-216`); `DomainStatsStore.sharedTrimScope` (`DomainStatsStore.kt:88,161`); `DnsInterceptor.sharedCleanupScheduler` = one process-wide daemon thread with a per-instance cancellable future, a weak-reference task and `close()` for tests (`DnsInterceptor.kt:81-85,286-293,327-366`). Reports #59, #82, #14/#50, #57/#109 PASS.
- **Failed exits**: `TunnelManager.FailedExit` keeps only display/diagnostic fields and never holds the plugin (`TunnelManager.kt:56,79,85,117`). Reports #42/#64, #94 PASS.
- **App-usage trim**: eviction is one DAO transaction returning deleted days + remaining rows (`AppUsageDao.kt:70,94`), consumed by `AppUsageStore` while preserving `trimBacklog` semantics (`AppUsageStore.kt:206-230`). Reports #22/#26 PASS.
- **Misc**: `AppUidLabels` bounded LRU (256) (`AppUidLabels.kt:23-35,83,97`, #54/#59); `ChannelOpenPlanner.DEFAULT_PLANNER_CLOCK` = `monotonicNowMs()` (`ChannelOpenPlanner.kt:121,135`, #28); `PooledSession` identity = `session` + `scope` (`SshSessionPool.kt:30-77`, #24); `ServerDeleter` cleanup retry + `addSuppressed` (`ServerDeleter.kt:84-131`, #39/#56); `Socks5Connection.close()` wraps `scope.cancel()` (`Socks5Connection.kt:359,420`); `reconciler 子任务 N` diagnostic (`VpnStatsPublisher.kt:99-111`, #55/#92/#58); `VpnNetworkMonitor` retained-snapshot contract + `resetPhysicalNetworkStateForTest` (`VpnNetworkMonitor.kt:155-161,349`, #51).

## 3. Verification

Latest verification-index snapshot (`2026-12-23-verification-index.md`): **Σ 3379 tests across 146 reports**. Snapshot caveat: it is a rolling snapshot of the #1–#150 range (146–148 and 150 not on disk at write time), the sum is a plain cross-report addition (repeated suites count once per report, #34 counts 0), and 153 pure-suite report files exist on disk now, so later reports are not included. 3 reports need review: #34 (real source compile failure, later PASS via #62), #91 (flaky test), #96 (test race, fixed in #120).

Compile probes: main-source probe #1 and #2 exit 0 (only the 2 pre-existing `PacketProcessor` platform warnings); test-source probe #1 exit 0 (20 pre-existing warnings). Test probe #2 (stream L115) exited 1 with 9 errors from `TcpSessionScopeTest`'s `org.mockito.kotlin.anyBoolean/anyInt/anyLong` imports; the tree now imports them from `org.mockito.ArgumentMatchers` (`TcpSessionScopeTest.kt:26-28`). Rerun probe #3 (stream L169, `2026-12-23-test-compile-probe-3.md`) recompiled all 261 test `.kt` files against a freshly recompiled main output and exits 0 on both steps: main 0 errors / 2 warnings, test 0 errors / 20 warnings, 1594 test class files — the #2 failure is resolved. No probe substitutes for Gradle.

## 4. Open residuals

- **CONFIRMED findings**: 3.1 (post-reset launch escape) fixed by the `TcpSessionScope` generation gate (stream L93 owns `TcpSessionScopeTest`, per `2026-12-23-mockito-import-audit.md`); 3.2 (`SynSent` overwriting `Closed`) fixed by `markSynSent` (report #99, stream L91; attribution of the fix to stream L64 is 待复核: r64 is a flow-logic `TunnelManagerExitTest` suite and no stream claims authorship).
- **Theoretical findings fixed**: 1.2 (`acceptLock`), 1.3 (bounded now), 1.5 (join semantics), 2.4 (`runStep`), 3.4 (CE branch closes idempotently), 4.3 (counter reset under `gate`), 5.4 (`cancelled` completed), 5.6 (completion outside the lock).
- **Documented-only**: 2.3 (resume-path rejection can still park a suspended coroutine silently; documented in AGENTS.md "launch path is covered, resume path is not"), 5.5 (the 120s prompt timeout is not a hard bound when UI does not cooperate; KDoc `HostKeyTrustCoordinator.kt:239-244` admits it).
- **Still open**: 3.3 (`fakeIpActiveConns.clear()` remains in `TcpStateMachine.kt:596`, so a concurrent acquire/release can still unbalance the count).

## 5. PENDING

- Final Gradle gates: `assembleDebug`, `testDebugUnitTest`, `ktlintCheck`, `detekt`, `lint`, and the two structure gates (`check_file_size.py --strict`, `check_layering.py --strict`); the static audit snapshot had them green (#1–#3, one transient file-size red at 13:09:17 then green).
- Mutation smoke (`scripts/mutation_smoke.py`) and the coverage ratchet (`check_coverage.py`).
- Real-device regression: no adb/device on this machine, so the D0–D13 matrix (`2026-12-23-device-regression-plan.md`, checklist `2026-10-18-device-verification-checklist.md`) is UNKNOWN until run on hardware.

<!-- meta: 42 lines · ~50 claims checked against tree markers/reports · 3 uncertain items marked 待复核 (flow stream total, L stream total, L64 attribution) -->
