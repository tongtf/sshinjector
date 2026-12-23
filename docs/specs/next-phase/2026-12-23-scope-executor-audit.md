# L35 · Scope / Executor Audit (read-only)

> Wave: 资源泄漏收口 (2026-12-23), stream **L35**. Inputs: `2026-12-23-resource-leak-wave-plan.md`,
> AGENTS.md「资源生命周期」相关条目. No source/test/script/CI change was made for this report.

## 1. Scope & method

Searched **all** Kotlin sources under `app/src/main/java` for:

`CoroutineScope(`, `Executors.`, `ThreadPoolExecutor(`, `Thread(`,
`newSingleThreadExecutor`, `ScheduledExecutorService`

Raw matches: `CoroutineScope(` 25 · `Executors.` 2 · `ThreadPoolExecutor(` 4 · `Thread(` 17 ·
`newSingleThreadExecutor`/`ScheduledExecutorService` 0 (the one scheduled executor is
`Executors.newSingleThreadScheduledExecutor`, already caught by `Executors.`).

Counting rule: **one row per construction expression** (a pool and its `Thread(...)` factory are one
site). Excluded as non-construction:

- `rememberCoroutineScope()` (Compose-owned, cancelled when the composable leaves composition):
  `KeyManagerScreen.kt:52`, `MultiExitRulesScreen.kt:72`, `LogScreen.kt:96`,
  `ServerEditScreen.kt:63`, `ServerWizardScreen.kt:79`.
- `Thread.currentThread()` / helper predicates: `SshIoDispatcher.kt:231,349`, `TunWriter.kt:232,266,323,351`,
  `TcpDownlink.kt:320,395`, `ServerWizardViewModel.kt:169,176`.
- A comment mentioning the pattern (`KnownHostsMigrator.kt:41`).

**26 construction sites classified** (19 `CoroutineScope`, 6 pools/schedulers, 1 thread).

## 2. Classification table

Verdicts: **OK-P** = OK (process lifetime), **OK-B** = OK (bounded), **CAND** = leak candidate.

| # | Site | Expression | Ownership | Cancel / shutdown entry | Verdict |
|---|---|---|---|---|---|
| 1 | `VpnController.kt:96` | `CoroutineScope(Dispatchers.IO + SupervisorJob())` (class delegation) | per-instance → `@Singleton` (`:70`) = process singleton | none for the scope itself; `disconnect` only `coroutineContext.cancelChildren()` (`:425`, `:482`) | OK-P |
| 2 | `VpnController.kt:181` | `reconcilerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)` | per-instance `@Singleton` | none — deliberate (KDoc `:168-180`; `VpnExitCoordinator.kt:30,61`); L9 adds `reconciler 子任务 N` | OK-P (documented) |
| 3 | `SshSessionPool.kt:276` | `sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)` | per pooled SSH session (`PooledSession.scope`) | `pooled.scope.cancel()` on reconnect (`:524`) and in `releasePooledSession` (`:585`, shared by `drainPool`) | OK-B |
| 4 | `JschKnownHosts.kt:219` | secondary ctor `CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)` | per-instance, **test/compat ctor only** | none | OK-B (test-only; production injects `@KnownHostsMigrationScope`) |
| 5 | `JschKnownHosts.kt:226` | secondary ctor `CoroutineScope(SupervisorJob() + migrationDispatcher)` | per-instance, **test ctor only** | none | OK-B (test-only) |
| 6 | `SshInjectorApplication.kt:19` | `appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)` | process singleton (`Application`) | none (process lifetime) | OK-P |
| 7 | `BootReceiver.kt:35` | `CoroutineScope(Dispatchers.IO).launch { … }` | per-call (one broadcast) | no cancel; job completes and `pendingResult.finish()` runs in `finally` (`:72`, `goAsync` `:31`) | OK-B |
| 8 | `KnownHostsMigrator.kt:57` | `provideMigrationScope(…) = CoroutineScope(SupervisorJob() + dispatcher)` | process singleton (`@Provides @Singleton`, `:46-58`) | none by design (KDoc `:36-42`) | OK-P (documented) |
| 9 | `SshVpnService.kt:64` | `scope = CoroutineScope(Dispatchers.IO + SupervisorJob())` | per-service instance | `scope.cancel()` in `onDestroy` (`:198`) | OK-B |
| 10 | `SshVpnService.kt:73` | `cleanupScope = CoroutineScope(Dispatchers.IO)` | per-service instance | `cleanupScope.cancel()` after teardown (`:208`) | OK-B |
| 11 | `DomainListManager.kt:81` | `scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)` | per-instance → `@Singleton` (`:52`) | none | OK-P |
| 12 | `AdBlockManager.kt:67` | `scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)` | per-instance → `@Singleton` (`:51`) | none | OK-P |
| 13 | `SshIoDispatcher.kt:167` | `sshScope(…) = CoroutineScope(dispatcher + SupervisorJob() + handler)` (factory) | per-call; consumed by `Socks5Connection.kt:205` | `Socks5Connection.close()` → `scope.cancel()` (`Socks5Connection.kt:378`) | OK-B |
| 14 | `TcpStateMachine.kt:89` | `scope = CoroutineScope(Dispatchers.IO + SupervisorJob())` | per-instance (single instance via `@Singleton PacketProcessor`) | `reset()` cancels all children (`:596`); scope stays reusable | OK-B (per session) |
| 15 | `PacketProcessor.kt:48` | `statsScope = CoroutineScope(Dispatchers.Default + SupervisorJob())` | per-instance → `@Singleton` (`:24`) | none | OK-P |
| 16 | `Socks5ProxyServer.kt:66` | `scope = CoroutineScope(Dispatchers.IO + SupervisorJob())` | per server instance | `scope.cancel()` in `stop()` (`:176`) | OK-B |
| 17 | `Socks5ProxyServer.kt:194` | scope re-created after `stop()` | per server instance | cancelled by the next `stop()` (`:176`) | OK-B |
| 18 | `DomainStatsStore.kt:89` | `sharedTrimScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Default) }` | process-level shared (`@Singleton` `:64`) | none by design (KDoc `:79-86`) | OK-P (documented) |
| 19 | `ServerWizardViewModel.kt:393` | `keyCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)` (companion) | process-level single (companion of a ViewModel) | none by design (KDoc `:389-392`) | OK-P (documented in KDoc) |
| 20 | `VpnPacketRouting.kt:158-159` | `Executors.newCachedThreadPool { Thread(r, "dns-bypass") daemon }` | per-instance, held by `@Singleton VpnController` (`VpnController.kt:159-166`) = process singleton | none (no `shutdown`); threads idle-reap after 60s | OK-P + risk R1 |
| 21 | `DnsInterceptor.kt:188-196` | `ThreadPoolExecutor(2, 2, 60s, LinkedBlockingQueue(), { Thread(r, "dns-probe") daemon })` | per-instance → `@Singleton` (`:30`) | none | OK-P + risk R2 |
| 22 | `DnsInterceptor.kt:258-259` | `Executors.newSingleThreadScheduledExecutor { Thread(r, "dns-cleanup") daemon }` + `scheduleAtFixedRate(30s)` in `init` (`:261-280`) | per-instance → `@Singleton` in production | none | **CAND** (multi-instance only) |
| 23 | `ConnectivityAppUidResolver.kt:72-84` | `ThreadPoolExecutor(1, 1, 30s, ArrayBlockingQueue(128), { Thread(r, "app-uid-resolve") daemon }, AbortPolicy)` | per-instance → `@Singleton` (`:36`) | none | OK-P |
| 24 | `SshIoDispatcher.kt:262-273` | main `ThreadPoolExecutor(16, 176, 60s, SynchronousQueue, { Thread(…, "ssh-io", 256KB) daemon }, onRejected)` | process singleton (`@Singleton` `:47`) | `PoolDispatcher.close()` shuts down both pools (`:310-313`); no production caller | OK-P (documented) |
| 25 | `SshIoDispatcher.kt:281-293` | overflow `ThreadPoolExecutor(0, 2, 60s, ArrayBlockingQueue(64), { Thread(…, "ssh-io-overflow", 256KB) daemon }, AbortPolicy)` | process singleton | same as #24 | OK-P (documented) |
| 26 | `TunWriter.kt:91-96` | `Thread(::drainLoop, "tun-writer").apply { isDaemon = true; priority + 1 }` | per-session instance (created `VpnTunIo.kt:380`, closed `:411-412`) | `close()` (`:295-311`): bounded join → close stream → second join → `failRemaining` | OK-B |

Totals: **14 OK-P · 11 OK-B · 1 CAND** (26 sites).

## 3. Cross-check of the documented exceptions

| Documented exception | Evidence in tree | Wave item / status |
|---|---|---|
| `DomainStatsStore.sharedTrimScope` | `DomainStatsStore.kt:88-90`, KDoc `:79-86`, injected-scope ctor `:164-166` | L8 (DONE per plan) |
| `KnownHostsMigrationScope` | `KnownHostsMigrator.kt:31-34,46-58`; `JschKnownHosts.kt:207-226` | L7 (DONE) |
| `VpnController.reconcilerScope` | `VpnController.kt:168-181` | L9 (DONE) |
| `VpnNetworkMonitor` companion state | `VpnNetworkMonitor.kt:152-163,309-319` (keeps last immutable snapshot; `resetPhysicalNetworkStateForTest`) | L10 (DONE) |
| `SshIoDispatcher` pools (main + overflow) | `SshIoDispatcher.kt:262-296`, `close()` `:310-313` | L3 (DONE) |
| `TunWriter` thread | `TunWriter.kt:91-96`, `close()` `:295-311` | L2 (DONE) |
| `SshIoDispatcher` `ssh-io` threads | `SshIoDispatcher.kt:270`, names documented `:346` | L3 (DONE) |
| `AppUidResolver` pool | `ConnectivityAppUidResolver.kt:72-84`, bounded queue 128, `MAX_PENDING` 64 (`:235-241`) | not an L-item; documented in AGENTS |
| `AppLogHub` buffers | `AppLogHub.kt:34-39` (`replay=500`, extra 10), audit ring 256 (`:80`, `:144-148`) | not an L-item; documented in AGENTS |

Adjacent wave items that also matched this audit: `TcpStateMachine.scope` (#14, L1, verified `:596`)
and `SshIoDispatcher` pools (#24/#25, L3, verified `:249-252` throw). `AppUidLabels` (L5) and
`HostKeyTrustCoordinator` (L4) are not executor/scope constructions in this grep; both are reported
fixed in tree (`AppUidLabels.kt:35,97`; `HostKeyTrustCoordinator.kt:138,208,233`).

## 4. Leak candidates

### C1 · `DnsInterceptor.cleanupScheduler` — `DnsInterceptor.kt:258-259` (anchors `:188-196`)

**Evidence**

- `cleanupScheduler` is a per-instance single-thread `ScheduledExecutorService`; `init` (`:261-280`)
  schedules a fixed-rate task every 30s that touches this instance's `pendingQueries`, `dnsCache`,
  fake-IP maps and counters. The task is never cancelled and there is no `close()`/`shutdown()` on
  `DnsInterceptor` (grep of the file: only the declaration and the schedule call).
- The fixed-rate task holds a strong reference to the instance forever, so **every additional
  instance permanently retains its whole object graph and its own `dns-cleanup` thread**. Production
  is `@Singleton` (`:30`, single Hilt instance), so production is bounded to one; tests construct
  `DnsInterceptor` directly (AGENTS: "`ResourceLimits`/`DnsInterceptor` 都是实例状态, 直接 new"),
  which is the same accumulation shape the wave already fixed for `DomainStatsStore` (L8) and
  `KnownHostsManager` (L7).
- The anchored `executor` (`:188-196`) has core-thread timeout, so it does not keep a thread alive by
  itself, but it lives in the graph the scheduler retains.

**Not covered by the wave plan** (L1-L10 do not touch `DnsInterceptor`).

**Recommended fix (not implemented)**: mirror L8/L7 — inject a process-level scheduler scope
(default shared singleton, test-injectable) instead of creating one per instance, or expose an
explicit `close()` that cancels the scheduled future + shuts the scheduler down and have tests call
it in `@After`. Keep the 30s cadence and all cleanup semantics unchanged.

## 5. Residual risks (not classified as leak candidates)

- **R1 · `VpnPacketRouting.kt:158-159` cached pool is uncapped.** No `shutdown`, and
  `newCachedThreadPool` creates a thread per concurrent task. Tasks block on a 5s socket timeout
  (`SOCKET_TIMEOUT_MS`) in SYSTEM-mode DNS bypass, so a query burst can transiently create many
  threads (default stack). Threads idle-reap after 60s → no permanent accumulation, hence OK-P, but
  a bounded `ThreadPoolExecutor` + bounded queue would cap the spike.
- **R2 · `DnsInterceptor.kt:188-196` has an unbounded `LinkedBlockingQueue`.** 2 threads × up to 5s
  per protected lookup; under sustained SYSTEM-mode load the queue can grow without limit
  (`DnsSystemResolver.kt:27` submits one task per query). No shutdown either. Suggested shape: the
  bounded-queue + `AbortPolicy` pattern already used by `ConnectivityAppUidResolver` (reject →
  `abortPendingQuery` SERVFAIL).
- **R3 · `SshIoDispatcher.kt:167` is a per-call factory.** Its single consumer
  (`Socks5Connection.kt:205`) correctly cancels in `close()` (`:378`), but nothing in the type
  prevents a future caller from dropping the scope. Ownership is documented only in the surrounding
  KDoc; consider a `use`-style helper.
- **R4 · `BootReceiver.kt:35` one-shot scope has no timeout.** Bounded in practice by `goAsync`'s
  system broadcast window and the DataStore reads; no explicit deadline.
- **R5 · `JschKnownHosts.kt:219,226` test-only scopes are never cancelled.** No long-running child
  and no thread; GC-able with the manager. Test hygiene only.
- **R6 · Compose `rememberCoroutineScope()` sites** are composition-owned (cancelled on leave);
  listed for completeness, not construction sites of this audit.

## 6. Conclusion

26 construction sites classified. Production ownership is either process-lifetime singletons
(14) or explicitly bounded lifecycles with a cancel/shutdown entry (11). One leak candidate found:
`DnsInterceptor.kt:258-259` (multi-instance/test retention; production bounded by `@Singleton`).
It is **not** covered by the current wave plan. The other documented exceptions were re-verified in
tree and remain as documented.
