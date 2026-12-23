# Mockito-Kotlin Import Audit (stream L119)

Date: 2026-12-23 · Read-only audit · Scope: `app/src/test/**/*.kt`, `app/src/androidTest/**/*.kt`

## Toolchain

- Pinned dependency: **`org.mockito.kotlin:mockito-kotlin:5.4.0`** (Gradle cache)
- Jar inspected:
  `~/.gradle/caches/modules-2/files-2.1/org.mockito.kotlin/mockito-kotlin/5.4.0/d2be6a10761fdc7ba5c4277b29054bb639cab0ca/mockito-kotlin-5.4.0.jar`
- Inspection: `javap` from `/opt/homebrew/opt/openjdk@17/bin/javap` (the machine's `/usr/bin/javap`
  has no Java runtime behind it), run over every `org/mockito/kotlin/*Kt.class` facade.
- Facade classes in 5.4.0: `MockitoKt`, `MockingKt`, `KStubbingKt`, `AdditionalMatchersKt`, `SpyingKt`,
  `VerifyScopeKt`, `BDDMockitoKt`, `OngoingStubbingKt`, `LenientStubberKt`, `StubberKt`, `MatchersKt`,
  `ArgumentCaptorKt`, `VerificationKt` (plus non-facade types such as `KArgumentCaptor`, `KStubbing`,
  `KInOrder`, `VerifyScope`, `KInvocationOnMock`, `UseConstructor`, `VarargMatcher`).

## Provided symbols

`MatchersKt` in 5.4.0 provides exactly:
`eq`, `same`, `any`, `anyOrNull`, `anyVararg` (×2), `anyArray`, `anyValueClass`, `argThat` (×2),
`argForWhich`, `argWhere`, `isA`, `isNull`, `isNotNull`, `notNull`, `refEq`.

There is **no `anyBoolean`, `anyInt` or `anyLong` in any class of the jar** (verified by grepping
every extracted class for the three names: no match). Those matchers only exist on the Java side,
`org.mockito.ArgumentMatchers` (mockito-core).

Symbol set actually imported from `org.mockito.kotlin` across `app/src/test` (26 distinct symbols):

| Symbol | Provided by 5.4.0 |
|---|---|
| any, mock, never, verify, whenever | YES |
| atLeastOnce, atLeast, times, timeout, never | YES |
| doAnswer, doReturn, doThrow, doSuspendableAnswer | YES |
| argumentCaptor, stub, eq, isA, anyOrNull | YES |
| clearInvocations, verifyBlocking, verifyNoMoreInteractions, verifyNoInteractions, wheneverBlocking | YES |
| **anyBoolean, anyInt, anyLong** | **NOT PROVIDED** |

No wildcard imports (`org.mockito.kotlin.*` / `org.mockito.*`) exist anywhere under `app/src`.

## Violations table

Single file, three unresolvable imports, six call sites:

| file:line | symbol | usage site(s) | fix (minimal) |
|---|---|---|---|
| `app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:26` | `anyBoolean` | `:150` | `import org.mockito.ArgumentMatchers.anyBoolean` |
| `app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:27` | `anyInt` | `:151` | `import org.mockito.ArgumentMatchers.anyInt` |
| `app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt:28` | `anyLong` | `:152`, `:153`, `:154`, `:156` | `import org.mockito.ArgumentMatchers.anyLong` |

Context: the stubbed call is `DomainStatsStore.recordClose(domain: String, isIpLiteral: Boolean,
dstPort: Int, upBytes: Long, downBytes: Long, startedAtMs: Long, kind: CloseKind, nowMs: Long)`
(`domain/vpn/DomainStatsStore.kt:196`). The four JVM-primitive parameters (`Boolean`, `Int`, `Long`)
are exactly the ones needing the primitive matchers; the existing `any()` at `:149` (domain) and
`:155` (kind) stay valid and must not be touched.

Why not `any()`: `org.mockito.kotlin.any()` is a generic matcher that would have to rely on
mockito-kotlin's default-instance fallback for JVM primitives, whereas `ArgumentMatchers.anyBoolean/
anyInt/anyLong` register the exact primitive matcher. More importantly, `ArgumentMatchers.anyInt`
is already the established repo pattern (11 other test files import it: `MainViewModelFormatTest`,
`AppUidResolverTest`, `MainViewModelHostKeyTrustTest`, `MainViewModelStateTest`,
`ResourceProfileViewModelTest`, `MainViewModelNetworkTest`, `SettingsViewModelTest`,
`AppCategoryClassifierTest`, `MainViewModelActionsTest`, `KnownHostsHostKeyRepositoryTest`,
`JschSshClientLeakTest`). Swapping the three import lines is a 3-line diff with zero call-site changes.

## Ownership notes

- `TcpSessionScopeTest.kt` belongs to in-flight stream **L93** in this wave → it must **not** be
  edited by this stream. The fix above is a recommendation for L93 (or a follow-up stream).
- This audit stream (L119) owns only this report; no source, test, script, CI or other doc was modified.
- `app/src/androidTest`: **no mockito usage at all** (grep for `org.mockito|mockito` over
  `app/src/androidTest/**/*.kt` returns no matches), so no violations there.

## Totals

- **Total violations: 3 unresolvable import symbols / 6 call sites**
- **Files involved: 1** (`app/src/test/java/cn/srv0/sshinjector/domain/vpn/TcpSessionScopeTest.kt`)
- **Blocked by ownership: all 3 (file owned by stream L93)**
- androidTest violations: 0 · wildcard-import violations: 0 · other test files: 0
