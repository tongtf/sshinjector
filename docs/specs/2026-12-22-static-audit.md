# Static audit before the final Gradle validation round (2026-12-22, refreshed)

> Read-only audit of the working tree (branch `main`, base HEAD `57701cf`, all refactor changes uncommitted; 204 `git status` entries = 117 untracked / 81 modified / 6 deleted).
> No Gradle / no git writes were run. Sources of truth: `scripts/check_file_size.py`,
> `scripts/check_layering.py`, grep/Python scans over `app/src/main/java` (276 Kotlin files) and
> `app/src/test/java` (160 Kotlin files, 1165 static `@Test`).
> Scope of this stream: report only. Nothing in this audit was fixed.
> Counts are a mid-flight snapshot: other refactor streams are still writing to the tree, so
> file/test counts can drift by a few between runs.

## Gates

| Gate | Command | Result |
|---|---|---|
| File size | `python3 scripts/check_file_size.py --strict` | **PASS** (exit 0) — `[file-size] OK: no Kotlin file (main sources) exceeds 600 lines`; `scripts/file_size_allowlist.json` is `{}` |
| Layering | `python3 scripts/check_layering.py --strict` | **PASS** (exit 0) — `[layering] OK: domain/ui import boundaries respected`; **0 findings** (previously 1: `VpnController.kt:7 → SettingsDataStore`, now ported) |
| Self-tests | both `--self-test` | **PASS** |

- Both structure gates are now clean in **strict** mode, and `.github/workflows/ci.yml` in this tree
  already invokes `--strict` for both (lines 74/79). The handoff (§2.1, §3.2 B8) still says CI runs
  `--warn` and the switch is pending — that text is stale relative to this tree.
- Tightest files against the 600-line budget: `domain/vpn/TcpStateMachine.kt` **600 (exactly at the
  cap, zero headroom)**, `vpn/SshVpnService.kt` **594**, `ui/screen/routing/MultiExitScreen.kt` 565,
  `domain/usecase/VpnController.kt` **557**, `ui/screen/server/ServerWizardScreen.kt` 551,
  `ui/screen/settings/SettingsSections.kt` 545, `data/remote/ssh/SshSessionPool.kt` 531,
  `ui/screen/routing/MultiExitRulesComponents.kt` 517, `ui/screen/settings/ResourceProfileComponents.kt` 510,
  `domain/vpn/DnsQueryPipeline.kt` 507, `data/local/preferences/SettingsDataStore.kt` 506.

## Duplicate declarations

Method: package-scoped scan of top-level `class`/`interface`/`object`/`fun`/`val`/`var`/`typealias`
declarations (comments/strings stripped, brace + paren depth tracked so constructor parameters and
enum-entry arguments are not miscounted as top-level), then same `(package, kind-group, name)` groups.

- **Main (276 files, 945 top-level declarations): 0 compile-error-level duplicates.**
  - 10 raw same-name groups; 8 are `private` top-level shadows across files (legal: `private`
    top-level declarations are file-scoped) — `TAG` ×5 + ×5, `IS_DEBUG` ×7, `toDomain` ×2 and ×3,
    `toEntity` ×2, `SectionHeader` ×2, `directionLabel` ×2 (6 distinct names).
  - The 2 non-private groups are legal:
    - `diagnostics` in `domain/vpn/DnsDiagnostics.kt:9` (`internal fun DnsInterceptor.diagnostics()`)
      and `domain/vpn/TcpDiagnostics.kt:90` (`fun TcpStateMachine.diagnostics()`) — different receivers.
    - `sendReply` overloads in `domain/vpn/Socks5Handshake.kt:233` (`ByteArray`) and `:265`
      (`ByteArray, Int, Int`) — legal overloads.
  - No same-name top-level type (`class`/`object`/`interface`/`typealias`) collision anywhere,
    including the `ServerRepository`/`ProxyExitRepository` typealiases (they live in `domain.usecase`
    pointing at `domain.repository.*Store`; no second declaration).
- **Test (160 files, 165 top-level declarations): 0 same-name groups** at all.

## Test hygiene

19 untracked test files in the tree (`git status`). Across all 160 test files:

- `@Ignore` / `Assume.`: **0 real usages** — the only hits are the regex literals and KDoc inside
  `TestHygieneTest` itself (which forbids them).
- `assertTrue(true)`: **0**; bare Kotlin `assert(`: **0**.
- `runCatching { … }.isSuccess` (swallowed exceptions): **0 real usages** — the 6 textual hits are
  `TestHygieneTest`'s own regex/KTDoc; 14 other `runCatching` uses exist in older tests (allowed form).
- `Thread.sleep`: **27** occurrences across older tests (unchanged from the previous audit, e.g.
  `Socks5AuthTest` 5, `TcpCloseBannerTest` 4, `TunWriterTest` 3, `TcpWindowGateTest` 3) — pre-existing,
  not introduced this round.
- `.await()`: 30 occurrences across 10 older test files (`TunnelManagerExitTest` 14,
  `RoutingTableStoreTest` 4, …); the recently added ones are wrapped in `withTimeout`. `TestHygieneTest`
  plus the final Gradle run remain the authority.

## Stale references

| Symbol | Status |
|---|---|
| `SystemDnsNetwork` | **0 code references** (file deleted). The stale KDoc in `domain/vpn/PhysicalNetworkSelector.kt` is **fixed** (0 hits in main sources now). Docs: `docs/specs/2026-12-22-handoff.md:75,110` describe it as deleted (correct), `docs/specs/2026-12-22-code-quality-refactor-plan.md:184,203` is task text; **`docs/diagrams/architecture-system.html:383,414` still presents it as live** (stale diagram). `2026-12-05-*` docs are historical and fine. |
| `VpnDnsBypassForwarder` | **0 references** anywhere. |
| `_connectionStats` | **0 code references**; only historical design docs (`2026-10-18-arch-optimization-{todo,design}.md`). |
| `_uiState` / `_state` in `DomainStats*` | **0 hits** (renamed to `mutableUiState`/`mutableState` per handoff §5). |
| `data.remote.ssh.TunedSocketFactory` duplicates | **1 declaration** (`TunedSocketFactory.kt:22`), 1 usage (`SshSessionPool.kt:203`), 0 test references, no duplicate elsewhere. |
| `SshKeyManager.getPublicKey` extension imports | **0 stale imports**. Member entry kept (`SshKeyManager.kt:212`), implementation `SshKeyAuth.kt:61 getPublicKeyImpl` has exactly one caller (the member). Test mocks call the member. |
| `ui.viewmodel.LogLevel` / `LogLine` old paths | **0 stale imports** after the move to `domain/obs` (only a KDoc mention inside `domain/obs/LogLevel.kt`). |

## Style drift

Scanned all 276 main Kotlin files (character counts, i.e. `len(line)` after UTF-8 decode — byte counts
would falsely flag CJK comments):

- Lines **> 120 chars: 0**.
- **Trailing whitespace: 0** lines.

(ktlint/detekt still have to confirm other rules in the final round; these two metrics are clean.)

## Hilt bindings

- **8 `@Binds`** across `di/`, all with unique target types:
  `LastServerStore` (`LastServerModule`), `TunnelPluginFactory` `@IntoMap @StringKey("socks5")` (`TunnelModule`),
  `RoutingTableSource` (`RoutingTableModule`), `StatsListStore` (`StatsModule`),
  `RoutingTextStore` (`RoutingModule`), `TunnelPluginProvider` `@IntoMap @StringKey("socks5")` (`TunnelFactoryModule`),
  `AppUsagePersistence` (`UsageModule`),
  `VpnSettingsStore` (`VpnSettingsModule`).
- All 8 modules are `@InstallIn(SingletonComponent::class)`.
- **12 `@Provides`** in `AppModule` (`AppDatabase`, 4 DAOs, `ServerStore`, `ProxyExitStore`, `AppIdentity`,
  `RemoteCommandExecutor`, `RemoteDomainResolver`, `AppUidResolver`, `ServerProvisioner`) have **no
  duplicate return type**. (`RemoteCommandExecutor` and `RemoteDomainResolver` are both fed by
  `JschSshClient`, but the return types differ, so this is not a duplicate binding.)
- `Socks5TunnelPluginFactory` is intentionally bound twice under two different map types
  (`TunnelPluginFactory` compat port vs `TunnelPluginProvider`); not a duplicate binding.

## Top compile risks

Static checks are clean, so the remaining risk is concentrated in what only Gradle can prove:

1. **Unresolved symbols after splits (main + test)** and the integration fixes still in flight
   (`VpnController` settings port finalizing, visibility `private → internal` misses). Only
   `assembleDebug` + `compileDebugUnitTestKotlin` are authoritative; nothing about the current tree's
   compilability is confirmed by this audit.
2. **Test baseline drift** — static `@Test` is now **1165** (handoff says 1128, `scripts/test-baseline.json`
   min is 927). After a green run the baseline and the handoff snapshot must be refreshed, otherwise
   the numbers in the docs stay misleading.
3. **File-size headroom** — `TcpStateMachine.kt` is **600 lines, exactly at the cap**, and
   `SshVpnService.kt` is 594. Any compile fix applied during the final round must go into
   collaborators, never into these files, or `check_file_size.py --strict` turns red immediately.
4. **`scripts/mutation_smoke.py` anchors** were re-targeted for the splits; the splits moved code again
   since, so anchors may no longer match. The script fails on missing anchors by design — expect to fix
   anchors after the first run and require 23/23 captures.
5. **Coverage baseline is stale** (31.54% from HEAD; target ≥40%) and `scripts/coverage-baseline.json`
   must not be `--update`d for a plain decrease. This is a post-green follow-up, not a compile blocker.
6. **Doc drift already visible in this tree** — handoff still says layering CI is `--warn`, max file 599,
   and `@Test` 1128; the measured values are strict CI, 600 and 1165. The handoff must be refreshed
   after the final Gradle run, not before.
