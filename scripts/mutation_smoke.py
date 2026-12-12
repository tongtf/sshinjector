#!/usr/bin/env python3
"""变异冒烟测试 (mutation smoke)。

对**已提交的 HEAD** 在临时 worktree 里定点改坏若干处关键生产逻辑, 断言对应用例必须变红。
与 PIT 的区别: 不追求覆盖率/全量变异, 只验证"这几条最贵的防线真的在拦人"。
适合 nightly / 手动, 不放在 PR 快路径。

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
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsInterceptor.kt",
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
        "app/src/main/java/cn/srv0/sshinjector/domain/usecase/VpnController.kt",
        "            ).run()",
        "            )",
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
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TcpStateMachine.kt",
        "(conn.browserSeq + 1 + conn.forwardedBytes + if (conn.clientFinSeen) 1L else 0L) and UINT32_MASK",
        "(conn.browserSeq + 1 + conn.forwardedBytes) and UINT32_MASK",
        "*TcpCloseBannerTest*",
    ),
    (
        "Advertised window scale shift (3, not 0)",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TcpStateMachine.kt",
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
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/DnsInterceptor.kt",
        "maxOf(cur.toLong() and UNSIGNED_INT_MASK, maxSeen, FAKE_IP_BASE.toLong() and UNSIGNED_INT_MASK).toInt()",
        "maxOf(cur.toLong(), maxSeen, FAKE_IP_BASE.toLong()).toInt()",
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
        "app/src/main/java/cn/srv0/sshinjector/data/remote/ssh/JschSshClient.kt",
        "minOf(maxMs, shareMs, deadlineAtMs - nowMs)",
        "minOf(maxMs, deadlineAtMs - nowMs)",
        "*ChannelOpenBudgetTest*",
    ),
    (
        "Uplink queue-first gate blocks direct write",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TcpStateMachine.kt",
        "if (queuedOrFlushing && !flushPendingUpstream(conn)) return 0",
        "if (queuedOrFlushing) flushPendingUpstream(conn)",
        "*TcpUplinkFlushTest*",
    ),
    (
        "Fake-ip reuse cancels pending grace removal",
        "app/src/main/java/cn/srv0/sshinjector/domain/vpn/TcpStateMachine.kt",
        "        dnsInterceptor?.cancelFakeIpRelease(ip)\n    }",
        "    }",
        "*TcpWindowGateTest*",
    ),
]


def run(
    cmd: list[str],
    cwd: Path,
    env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, cwd=cwd, env=env, text=True, capture_output=True)


def main() -> int:
    worktree = Path("/tmp/sshinjector-mutation-smoke")
    if worktree.exists():
        shutil.rmtree(worktree, ignore_errors=True)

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
                run(["git", "checkout", "--", rel], worktree)
            if result.returncode == 0:
                survived.append(f"{name} ({tests})")
                print(f"MUTATION SURVIVED: {name} — {tests} stayed green", file=sys.stderr)
            else:
                print(f"mutation caught: {name} — {tests} failed as expected")
    finally:
        run(["git", "worktree", "remove", "--force", str(worktree)], ROOT)

    if survived:
        print("::error::tests lost mutation-killing power:\n  - " + "\n  - ".join(survived), file=sys.stderr)
        return 1
    print(f"mutation smoke passed: {len(MUTATIONS)}/{len(MUTATIONS)} mutations caught")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
