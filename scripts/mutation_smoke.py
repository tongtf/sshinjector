#!/usr/bin/env python3
"""变异冒烟测试 (mutation smoke)。

默认对**已提交的 HEAD** 在临时 worktree 里定点改坏若干处关键生产逻辑, 断言对应用例必须变红。
加 `--working-tree` (或 `MUTATION_SMOKE_WORKING_TREE=1`) 时改为把**当前工作树** (tracked +
untracked, 含未提交改动; 跳过 `.git`/`build/`/`.gradle/` 等构建产物与缓存) 复制到同一个临时
目录再跑, 用于重构尚未提交时验证锚点仍能命中。两种模式的锚点应用、测试过滤、报告与退出码一致。
与 PIT 的区别: 不追求覆盖率/全量变异, 只验证"这几条最贵的防线真的在拦人"。
适合 nightly / 手动, 不放在 PR 快路径。

用法:
    python3 scripts/mutation_smoke.py                  # 默认: HEAD 的临时 worktree
    python3 scripts/mutation_smoke.py --working-tree   # 当前工作树 (含未提交改动)
    MUTATION_SMOKE_WORKING_TREE=1 python3 scripts/mutation_smoke.py

任何一条变异**存活** (测试仍绿) 都说明该用例失去判定力; 变异无法应用 (代码已重构)
同样失败 —— 强制维护脚本, 避免它悄悄失效。
"""
from __future__ import annotations

import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
WORKTREE = Path("/tmp/sshinjector-mutation-smoke")

# --working-tree 复制时按名字跳过的条目 (任意深度): VCS 元数据、构建产物、IDE/工具缓存
COPY_IGNORE = frozenset({
    ".git",
    ".gradle",
    ".kotlin",
    "build",
    "__pycache__",
    ".idea",
    ".cxx",
    ".externalNativeBuild",
    ".DS_Store",
})

# (名称, 文件, 原文, 替换, 测试过滤)
MUTATIONS = [
    (
        "Icmpv6 NS target offset",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/Icmpv6Responder.kt",
        "buffer.position(payloadStart + 8)",
        "buffer.position(payloadStart + 4)",
        "*Icmpv6ResponderTest*",
    ),
    (
        "RemoteLookup query id zero guard",
        "app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/RemoteLookup.kt",
        "return if (low == 0) 1 else low",
        "return low",
        "*RemoteLookupTest*",
    ),
    (
        "RoutingApplyDecision disabled default",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/routing/RoutingApplyFeedback.kt",
        "!changed -> RoutingApplyFeedback(RoutingApplyOutcome.UNCHANGED, canUndo = false)",
        "!changed && enabled -> RoutingApplyFeedback(RoutingApplyOutcome.UNCHANGED, canUndo = false)",
        "*RoutingApplyFeedbackTest*",
    ),
    (
        "Pool-fail reconnect backoff boundary",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/PoolFailReconnectDecision.kt",
        "return if (elapsedMs >= backoffMs) {",
        "return if (elapsedMs > backoffMs) {",
        "*PoolFailReconnectPolicyTest*",
    ),
    (
        "SessionTeardown drop after-tunnel usage flush",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/SessionTeardown.kt",
        "runStep(STEP_FLUSH_AFTER) { flushUsage() }",
        "// mutation: after-tunnel usage flush dropped",
        "*SessionTeardownTest*",
    ),
    (
        "Channel candidate stalled-session demotion",
        "app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/ChannelCandidateOrdering.kt",
        "{ ChannelOpenBudget.isRecentlyStalled(it.lastOpenStallAtMs, nowMs) },",
        "{ false },",
        "*ChannelCandidateOrderingTest*",
    ),
    (
        "DNS AAAA gate when IPv6 disabled",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsQueryPipeline.kt",
        "if (question.type == org.xbill.DNS.Type.AAAA && !enableIPv6) {",
        "if (question.type == org.xbill.DNS.Type.AAAA && enableIPv6) {",
        "*DnsInterceptorTest*",
    ),
    (
        "Remote resolve two-layer budget",
        "app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/RemoteResolvePlanner.kt",
        "val attemptMs = minOf(left, attemptTimeoutMs)",
        "val attemptMs = attemptTimeoutMs",
        "*RemoteResolvePlannerTest*",
    ),
    (
        "Channel open failure session evidence",
        "app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/ChannelOpenPlanner.kt",
        "if (!sessionConnected || suspect || !sessionWritable) return ChannelOpenFailureKind.SESSION_DEAD",
        "if (!sessionConnected || !sessionWritable) return ChannelOpenFailureKind.SESSION_DEAD",
        "*ChannelOpenPlannerTest*",
    ),
    (
        "Round-trip timeout message classifier",
        "app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/RoundTripProbe.kt",
        "elapsedMs >= slowFailMs || message?.contains(\"timeout\", ignoreCase = true) == true",
        "elapsedMs >= slowFailMs",
        "*RoundTripProbeTest*",
    ),
    (
        "VpnController teardown invocation",
        "app/src/main/java/cn/srv0/sshinjector/domain/usecase/VpnSessionLifecycle.kt",
        "    ).run()",
        "    )",
        "*VpnControllerLifecycleTest*",
    ),
    # --- 2026-12-10 可靠性审计新增: 覆盖 AGENTS.md 里"违反必回归"的数据面纪律 ---
    (
        "CidrRoute address-family check (ipSize)",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/CidrRoute.kt",
        "if (ipSize != netBytes.size) return false",
        "if (ipSize == -1) return false",
        "*CidrRouteTest*",
    ),
    (
        "DomainStatsStore failedConnCount only INTERNAL_FAILURE",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/DomainStatsStore.kt",
        "if (kind == CloseKind.INTERNAL_FAILURE) failedConnCount++",
        "failedConnCount++",
        "*DomainStatsStoreTest*",
    ),
    (
        "ConnectivityProber zero-byte EOF attributed to TUNNEL",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/ConnectivityProber.kt",
        "HealthStep.TUNNEL,\n                    \"tunnel closed with 0B before status line",
        "HealthStep.REMOTE,\n                    \"tunnel closed with 0B before status line",
        "*ConnectivityProberTest*",
    ),
    (
        "browserAckNumber covers client FIN",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TcpPacketBuilder.kt",
        "(conn.browserSeq + 1 + conn.forwardedBytes + if (conn.clientFinSeen) 1L else 0L) and TcpStateMachine.UINT32_MASK",
        "(conn.browserSeq + 1 + conn.forwardedBytes) and TcpStateMachine.UINT32_MASK",
        "*TcpCloseBannerTest*",
    ),
    (
        "Advertised window scale shift (3, not 0)",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TcpPacketBuilder.kt",
        "private const val ADVERTISED_WSCALE_SHIFT = 3",
        "private const val ADVERTISED_WSCALE_SHIFT = 0",
        "*TcpWindowGateTest*",
    ),
    (
        "markEstablished Closed re-check guard",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TcpStateMachine.kt",
        "            if (conn.state == TcpConnection.TcpState.Closed) {\n                // 关闭流程已经跑完",
        "            if (false) {\n                // mutation: Closed guard removed",
        "*TcpEstablishedGuardTest*",
    ),
    (
        "ResourceArbiter floor-first admission",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/ResourceArbiter.kt",
        "val withinFloor = catActive < quota.minConns",
        "val withinFloor = false",
        "*ResourceArbiterTest*",
    ),
    (
        "Fake-ip counter unsigned clamp",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsFakeIp.kt",
        "    maxOf(\n"
        "        cur.toLong() and DnsInterceptor.UNSIGNED_INT_MASK,\n"
        "        maxSeen and DnsInterceptor.UNSIGNED_INT_MASK,\n"
        "        DnsInterceptor.FAKE_IP_BASE.toLong() and DnsInterceptor.UNSIGNED_INT_MASK,\n"
        "    ).toInt()",
        "    maxOf(\n"
        "        cur.toLong(),\n"
        "        maxSeen,\n"
        "        DnsInterceptor.FAKE_IP_BASE.toLong(),\n"
        "    ).toInt()",
        "*DnsInterceptorTest*",
    ),
    (
        "Stats ADD removes ad-block exception line first",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/StatsListOps.kt",
        "SuggestionDirection.ADD -> StatsRuleText.addLine(StatsRuleText.removeLine(rules, exceptLine), blockLine)",
        "SuggestionDirection.ADD -> StatsRuleText.addLine(rules, blockLine)",
        "*StatsListOpsTest*",
    ),
    (
        "Channel open budget keeps per-candidate share layer",
        "app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/ChannelOpenBudget.kt",
        "minOf(maxMs, shareMs, deadlineAtMs - nowMs)",
        "minOf(maxMs, deadlineAtMs - nowMs)",
        "*ChannelOpenBudgetTest*",
    ),
    (
        "Uplink queue-first gate blocks direct write",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TcpUplink.kt",
        "if (queuedOrFlushing && !flushPendingUpstream(conn)) return 0",
        "if (queuedOrFlushing) flushPendingUpstream(conn)",
        "*TcpUplinkFlushTest*",
    ),
    (
        "Fake-ip reuse cancels pending grace removal",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TcpFakeIpLease.kt",
        "    dnsInterceptor?.cancelFakeIpRelease(ip)\n}",
        "}",
        "*TcpWindowGateTest*",
    ),
    # --- 2026-12-23 资源泄漏波次: 并发评审 (docs/specs/next-phase/2026-12-23-concurrency-review.md)
    # 修复点对应的回归锚点。每条都要求: 变异必须能编译, 由点名用例的断言 (而非编译失败) 判红。
    (
        "SYN path must not revive a Closed connection",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TcpSynState.kt",
        "        if (conn.state == TcpConnection.TcpState.Closed) {",
        "        if (false) { // mutation: Closed guard removed",
        "*TcpSynStateRaceTest*",
    ),
    (
        "TunWriter stuck-close must close the attached stream",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TunWriter.kt",
        "            closeAttachedStream()",
        "            // mutation: stuck-close stream close removed",
        "*TunWriterTest*",
    ),
    (
        "TcpSessionScope generation gate",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TcpHandshake.kt",
        "            if (generation != this.generation || !currentJob.isActive) {",
        "            if (false) { // mutation: session generation check removed",
        "*TcpSessionScopeTest*",
    ),
    (
        "Dns cleanup task self-cancels when its owner is gone",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsInterceptor.kt",
        "                if (owner.get() == null) scheduled.cancel(false)",
        "                if (false) scheduled.cancel(false) // mutation: owner-gone self-cancel removed",
        "*DnsInterceptorSchedulerTest*",
    ),
    (
        "Failed exit startup must drop the plugin entry",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/tunnel/TunnelManager.kt",
        "                            if (exits.remove(id, entry)) {",
        "                            if (exits.remove(id, entry) && false) { // mutation: failed entry kept",
        "*TunnelManagerExitTest*",
    ),
    (
        "ServerDeleter retries the last-id clear once",
        "app/src/main/java/cn/srv0/sshinjector/domain/usecase/ServerDeleter.kt",
        "                                    if (firstFailure == null) {",
        "                                    if (firstFailure != null) { // mutation: retry branch inverted",
        "*ServerDeleterTest*",
    ),
    (
        "DomainStatsStore clear resets counters under the gate",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/DomainStatsStore.kt",
        "                trimmedTotalCount.set(0L)",
        "                if (false) trimmedTotalCount.set(0L) // mutation: counter reset skipped",
        "*DomainStatsStoreTest*",
    ),
    (
        "Socks5 handleConnectionClosed releases the permit exactly once",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/Socks5ProxyServer.kt",
        "            runStep { if (budgetHeld.compareAndSet(true, false)) budget?.release() }",
        "            runStep { budget?.release() } // mutation: ownership CAS dropped",
        "*Socks5CloseRobustnessTest*",
    ),
]


def run(
    cmd: list[str],
    cwd: Path,
    env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, cwd=cwd, env=env, text=True, capture_output=True)


def working_tree_mode() -> bool:
    """--working-tree 或 MUTATION_SMOKE_WORKING_TREE=1/true/yes 时针对当前工作树。"""
    env = os.environ.get("MUTATION_SMOKE_WORKING_TREE", "").strip().lower()
    return "--working-tree" in sys.argv[1:] or env in {"1", "true", "yes"}


def copy_working_tree(dest: Path) -> None:
    """把当前工作树 (tracked + untracked) 复制到 dest, 按 COPY_IGNORE 跳过构建产物与缓存。"""

    def ignore(_directory: str, names: list[str]) -> set[str]:
        return {name for name in names if name in COPY_IGNORE}

    shutil.copytree(ROOT, dest, ignore=ignore, symlinks=True)


def main() -> int:
    worktree = WORKTREE
    if worktree.exists():
        shutil.rmtree(worktree, ignore_errors=True)

    use_working_tree = working_tree_mode()
    if use_working_tree:
        print(f"mutation smoke: 复制当前工作树 (含未提交改动) → {worktree}")
        try:
            copy_working_tree(worktree)
        except OSError as exc:
            shutil.rmtree(worktree, ignore_errors=True)
            print(f"::error::copy working tree failed: {exc}", file=sys.stderr)
            return 1
    else:
        add = run(["git", "worktree", "add", "--detach", str(worktree), "HEAD"], ROOT)
        if add.returncode != 0:
            print(add.stderr, file=sys.stderr)
            return 1

        # 构建必需的本机配置 (gitignored)
        for name in ("local.properties", "keystore.properties"):
            src = ROOT / name
            if src.is_file():
                shutil.copy2(src, worktree / name)

    env = dict(os.environ)
    env.setdefault("JAVA_HOME", "/opt/homebrew/opt/openjdk@17")
    env["GRADLE_USER_HOME"] = env.get("GRADLE_USER_HOME", str(Path.home() / ".gradle"))

    survived: list[str] = []
    try:
        for name, rel, old, new, tests in MUTATIONS:
            path = worktree / rel
            text = path.read_text(encoding="utf-8")
            if text.count(old) != 1:
                print(
                    f"::error::mutation '{name}' cannot apply (anchor count={text.count(old)}); "
                    "production code changed — update scripts/mutation_smoke.py",
                    file=sys.stderr,
                )
                return 1
            path.write_text(text.replace(old, new), encoding="utf-8")
            try:
                result = run(
                    ["./gradlew", "testDebugUnitTest", "--rerun-tasks", f"--tests={tests}"],
                    worktree,
                    env,
                )
            finally:
                if use_working_tree:
                    # 复制树不含 .git: 用读到的原文恢复, 等价于 HEAD 模式的 git checkout
                    path.write_text(text, encoding="utf-8")
                else:
                    run(["git", "checkout", "--", rel], worktree)
            if result.returncode == 0:
                survived.append(f"{name} ({tests})")
                print(f"MUTATION SURVIVED: {name} — {tests} stayed green", file=sys.stderr)
            else:
                print(f"mutation caught: {name} — {tests} failed as expected")
    finally:
        if use_working_tree:
            shutil.rmtree(worktree, ignore_errors=True)
        else:
            run(["git", "worktree", "remove", "--force", str(worktree)], ROOT)

    if survived:
        print("::error::tests lost mutation-killing power:\n  - " + "\n  - ".join(survived), file=sys.stderr)
        return 1
    print(f"mutation smoke passed: {len(MUTATIONS)}/{len(MUTATIONS)} mutations caught")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
