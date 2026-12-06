#!/usr/bin/env python3
"""
GitHub Actions 失败监控 + OpenCode 自动修复 watcher。

设计目标:
- 只处理同仓 main 上的失败 run（fork PR / autofix 分支不处理）
- 先归因：CI 配置 / 基础设施 / 代码问题
- 基础设施优先重跑；flaky 测试重跑一次；代码问题才交给 OpenCode
- 在独立 git worktree 修复，跑完整门禁，通过后 push autofix 分支并开 PR
- 绝不自动 merge / 绝不直接 push main

用法:
  python3 scripts/ci_autofix.py --once --dry-run
  python3 scripts/ci_autofix.py --once
  python3 scripts/ci_autofix.py --watch --interval 300

Token 读取顺序:
  GITHUB_TOKEN / GH_TOKEN 环境变量
  ~/.git-credentials 里 github.com 的 user:token
"""

from __future__ import annotations

import argparse
import base64
import fcntl
import json
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Optional

API = "https://api.github.com"
DEFAULT_REPO = "tongtf/sshinjector"
DEFAULT_WORKFLOWS = ("CI/CD", "Android Nightly")
STATE_DIR = Path.home() / ".local" / "state" / "sshinjector-ci-autofix"
STATE_FILE = STATE_DIR / "state.json"
LOCK_FILE = STATE_DIR / "watcher.lock"
LOG_FILE = STATE_DIR / "watcher.log"

MAX_LOG_CHARS = 180_000
PROMPT_LOG_CHARS = 60_000
MAX_DIFF_FILES = 25
MAX_DIFF_LINES = 800
MAX_ATTEMPTS_PER_SHA = 2

# CI 配置问题：AI 改不了（或不该改）运行时环境，只通知人。
# 只在失败步骤名/错误行里匹配，绝不在完整 job 日志里匹配（成功的 setup 步骤也会出现 sdkmanager）。
CI_CONFIG_PATTERNS = (
    "Failed to find package",
    "No compatible devices connected",
    "Failed to CreateArtifact",
    "an artifact with this name already exists",
    "-accel off",
    "Software CPU emulation",
    "emulator-boot-timeout",
)

# 基础设施/网络/资源问题：重跑一次，不让 AI 改代码。
INFRA_PATTERNS = (
    "Timeout waiting for emulator",
    "emulator: ERROR",
    "No space left on device",
    "Could not resolve",
    "Connection timed out",
    "Connection reset",
    "Temporary failure in name resolution",
    "503 Service Unavailable",
    "502 Bad Gateway",
    "429 Too Many Requests",
    "The runner has received a shutdown signal",
    "The operation was canceled",
    "Lost communication with the server",
    "Killed",
)

# 明确的代码/门禁失败：直接修，不先重跑。
DETERMINISTIC_CODE_PATTERNS = (
    "e: file:///",
    "error: ",
    "ktlint",
    "detekt",
    "Lint found",
    "coverage regression detected",
    "Execution failed for task",
    "Compilation error",
)


def log(msg: str) -> None:
    line = f"[{datetime.now().strftime('%Y-%m-%d %H:%M:%S')}] {msg}"
    print(line, flush=True)
    try:
        STATE_DIR.mkdir(parents=True, exist_ok=True)
        with LOG_FILE.open("a", encoding="utf-8") as f:
            f.write(line + "\n")
    except OSError:
        pass


def notify(title: str, message: str) -> None:
    log(f"NOTIFY: {title} — {message}")
    if sys.platform != "darwin":
        return
    try:
        subprocess.run(
            ["osascript", "-e", f'display notification {json.dumps(message)} with title {json.dumps(title)}'],
            check=False,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=10,
        )
    except Exception:
        pass


def load_token() -> str:
    for key in ("GITHUB_TOKEN", "GH_TOKEN"):
        token = os.environ.get(key)
        if token:
            return token.strip()
    creds = Path.home() / ".git-credentials"
    if creds.exists():
        for line in creds.read_text(encoding="utf-8", errors="replace").splitlines():
            if "@github.com" not in line:
                continue
            # https://user:token@github.com
            m = re.match(r"^https?://[^:]+:([^@]+)@github\.com/?$", line.strip())
            if m:
                return m.group(1)
    raise SystemExit("缺少 GitHub token: 设置 GITHUB_TOKEN，或写入 ~/.git-credentials")


def api(
    token: str,
    method: str,
    path: str,
    body: Optional[dict[str, Any]] = None,
    raw: bool = False,
) -> Any:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(
        API + path,
        data=data,
        method=method,
        headers={
            "Authorization": f"Bearer {token}",
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "sshinjector-ci-autofix",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            payload = resp.read()
            if raw:
                return payload.decode("utf-8", errors="replace")
            return json.loads(payload.decode("utf-8"))
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", errors="replace")[:500]
        raise RuntimeError(f"GitHub API {method} {path} -> {e.code}: {detail}") from e


def load_state() -> dict[str, Any]:
    if not STATE_FILE.exists():
        return {"runs": {}}
    try:
        return json.loads(STATE_FILE.read_text(encoding="utf-8"))
    except Exception:
        return {"runs": {}}


def save_state(state: dict[str, Any]) -> None:
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    tmp = STATE_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    tmp.replace(STATE_FILE)


def truncate_middle(text: str, limit: int) -> str:
    """日志截断必须保留尾部：错误/最终失败通常出现在最后。"""
    if len(text) <= limit:
        return text
    half = max(1, limit // 2)
    return text[:half] + "\n...(log truncated)...\n" + text[-half:]


def redact(text: str) -> str:
    text = re.sub(r"ghp_[A-Za-z0-9]{20,}", "ghp_<redacted>", text)
    text = re.sub(r"github_pat_[A-Za-z0-9_]{20,}", "github_pat_<redacted>", text)
    text = re.sub(r"(?i)(password|passwd|token|secret)\s*[=:]\s*\S+", r"\1=<redacted>", text)
    return text


def run_cmd(
    args: list[str],
    cwd: Path,
    *,
    timeout: int,
    env: Optional[dict[str, str]] = None,
    check: bool = False,
) -> subprocess.CompletedProcess[str]:
    result = subprocess.run(
        args,
        cwd=cwd,
        env=env,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        timeout=timeout,
        check=False,
    )
    if check and result.returncode != 0:
        raise RuntimeError(f"{' '.join(args)} 失败:\n{result.stdout[-4000:]}")
    return result


def list_failed_runs(
    token: str,
    repo: str,
    workflows: tuple[str, ...],
    since_days: int,
    min_created_ts: float = 0.0,
) -> list[dict[str, Any]]:
    cutoff = datetime.now(timezone.utc) - timedelta(days=since_days)
    runs: list[dict[str, Any]] = []
    for page in (1, 2):
        data = api(
            token,
            "GET",
            f"/repos/{repo}/actions/runs?per_page=50&page={page}&exclude_pull_requests=true",
        )
        for run in data.get("workflow_runs", []):
            if run.get("name") not in workflows:
                continue
            if run.get("status") != "completed" or run.get("conclusion") != "failure":
                continue
            if run.get("head_branch") != "main":
                continue
            created = datetime.fromisoformat(run["created_at"].replace("Z", "+00:00"))
            if created < cutoff or created.timestamp() < min_created_ts:
                continue
            head_repo = (run.get("head_repository") or {}).get("full_name")
            if head_repo and head_repo != repo:
                continue
            runs.append(run)
    runs.sort(key=lambda r: r["created_at"])
    return runs


def job_logs(token: str, repo: str, job_id: int) -> str:
    # GitHub 的 logs endpoint 会 302 到 blob storage；urllib 默认重定向会丢掉
    # Authorization（表现为 S3 401 InvalidAuthenticationInfo）。curl -L 会保留 header。
    url = f"{API}/repos/{repo}/actions/jobs/{job_id}/logs"
    curl = shutil.which("curl")
    if curl:
        result = subprocess.run(
            [
                curl,
                "-sL",
                "--max-time",
                "120",
                "-H",
                f"Authorization: Bearer {token}",
                "-H",
                "Accept: application/vnd.github+json",
                "-H",
                "X-GitHub-Api-Version: 2022-11-28",
                url,
            ],
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            timeout=180,
        )
        text = result.stdout
        if result.returncode == 0 and not text.lstrip().startswith(("<?xml", '{"message"')):
            return redact(text)
    try:
        return redact(api(token, "GET", f"/repos/{repo}/actions/jobs/{job_id}/logs", raw=True))
    except Exception as e:
        return f"(无法下载日志: {e})"


def failure_signals(logs: str) -> str:
    """只保留错误相关行，避免成功步骤里的关键词造成误归类。"""
    tokens = (
        "##[error]",
        "error:",
        "e: ",
        "FAILED",
        "failed with exit code",
        "Timeout",
        "No space",
        "Exception",
        "Caused by",
        "Could not",
        "Unable to",
        "No compatible",
        "Failed to find package",
        "Software CPU",
        "artifact",
        "coverage regression",
        "AssertionError",
    )
    lines = [line for line in logs.splitlines() if any(t in line for t in tokens)]
    return "\n".join(lines[-400:])


def classify(run: dict[str, Any], jobs: list[dict[str, Any]], logs: str) -> str:
    """返回 ci_config / infra / code。"""
    failed_steps = [
        step.get("name", "")
        for job in jobs
        for step in job.get("steps", [])
        if step.get("conclusion") == "failure"
    ]
    combined = "\n".join(failed_steps) + "\n" + failure_signals(logs)

    if any(p in combined for p in CI_CONFIG_PATTERNS):
        return "ci_config"
    if any(p in combined for p in INFRA_PATTERNS):
        return "infra"
    return "code"


def rerun_failed_jobs(token: str, repo: str, run_id: int) -> None:
    api(token, "POST", f"/repos/{repo}/actions/runs/{run_id}/rerun-failed-jobs", body={})


def prepare_worktree(repo_dir: Path, sha: str, run_id: int) -> Path:
    worktree = Path("/tmp") / f"sshinjector-autofix-{run_id}"
    if worktree.exists():
        run_cmd(["git", "worktree", "remove", "--force", str(worktree)], repo_dir, timeout=120)
        shutil.rmtree(worktree, ignore_errors=True)
    # 先取 main（失败 run 的 sha 一定可达）；直接 fetch 任意 sha 在某些服务器配置下会被拒。
    run_cmd(["git", "fetch", "origin", "main"], repo_dir, timeout=600, check=True)
    exists = run_cmd(["git", "cat-file", "-e", f"{sha}^{{commit}}"], repo_dir, timeout=60)
    if exists.returncode != 0:
        run_cmd(["git", "fetch", "origin", sha], repo_dir, timeout=600, check=True)
    run_cmd(["git", "worktree", "add", "--detach", str(worktree), sha], repo_dir, timeout=600, check=True)
    return worktree


def cleanup_worktree(repo_dir: Path, worktree: Path) -> None:
    try:
        run_cmd(["git", "worktree", "remove", "--force", str(worktree)], repo_dir, timeout=120)
    except Exception:
        pass
    shutil.rmtree(worktree, ignore_errors=True)


def build_prompt(run: dict[str, Any], job_name: str, log_path: Path, repo: str) -> str:
    return f"""你是 SSHInjector 的 CI 自动修复 agent。

仓库: https://github.com/{repo}
失败 run: {run['html_url']}
失败 job: {job_name}
失败提交: {run['head_sha']}
完整日志已保存到: {log_path}

任务:
1. 先读项目根目录 AGENTS.md，再读上面的失败日志，定位**根因**。
2. 只修复导致 CI 失败的生产代码或真正写错的测试。
3. 严禁以下行为:
   - 删除/跳过测试、加 @Ignore、Assume、弱化断言、放宽覆盖门槛
   - 为了让测试通过而改 scripts/check_*.py / 基线文件
   - 改 .github/workflows（CI 配置类失败应由 watcher 通知人工处理）
   - 直接改 main / 执行 git push / 创建 PR（watcher 会做）
4. 修改后必须运行并通过:
   JAVA_HOME=${{JAVA_HOME:-/opt/homebrew/opt/openjdk@17}} ./gradlew testDebugUnitTest ktlintCheck detekt lintDebug
5. 最后用一段话汇报: 根因、改了哪些文件、门禁输出摘要。

如果判断失败原因是基础设施/网络/CI 配置而不是代码，请不要改代码，直接说明原因。
"""


def run_gates(worktree: Path, include_coverage: bool) -> tuple[bool, str]:
    java_home = os.environ.get("JAVA_HOME") or "/opt/homebrew/opt/openjdk@17"
    env = dict(os.environ)
    env["JAVA_HOME"] = java_home
    env["PATH"] = f"{java_home}/bin:" + env.get("PATH", "")
    # 与 CI 一致: detekt + lint 不放进同一个 Gradle invocation（会 OOM runner）。
    output = ""
    for task in ("testDebugUnitTest", "ktlintCheck", "detekt", "lintDebug"):
        result = run_cmd(["./gradlew", "--console=plain", task], worktree, timeout=45 * 60, env=env)
        output += f"\n$ ./gradlew {task}\n{result.stdout}"
        if result.returncode != 0:
            return False, output[-6000:]
    baseline = run_cmd(["python3", "scripts/check_test_baseline.py"], worktree, timeout=300, env=env)
    output += "\n" + baseline.stdout
    if baseline.returncode != 0:
        return False, output[-6000:]
    if include_coverage:
        cov = run_cmd(
            ["./gradlew", "--console=plain", "createDebugUnitTestCoverageReport", "-Pcoverage"],
            worktree,
            timeout=45 * 60,
            env=env,
        )
        output += "\n" + cov.stdout
        if cov.returncode != 0:
            return False, output[-6000:]
        check = run_cmd(["python3", "scripts/check_coverage.py"], worktree, timeout=300, env=env)
        output += "\n" + check.stdout
        if check.returncode != 0:
            return False, output[-6000:]
    return True, output[-6000:]


def diff_size(worktree: Path) -> tuple[int, int]:
    run_cmd(["git", "add", "-A"], worktree, timeout=120, check=True)
    numstat = run_cmd(["git", "diff", "--cached", "--numstat"], worktree, timeout=120, check=True).stdout
    files = lines = 0
    for row in numstat.splitlines():
        parts = row.split("\t")
        if len(parts) < 3:
            continue
        try:
            files += 1
            lines += int(parts[0]) + int(parts[1])
        except ValueError:
            continue
    return files, lines


def create_pr(token: str, repo: str, run: dict[str, Any], branch: str, job_name: str, gates: str) -> str:
    body = f"""自动修复 CI 失败。

- Run: {run['html_url']}
- Job: {job_name}
- Base commit: `{run['head_sha']}`
- 修复分支: `{branch}`

门禁结果摘要:
```text
{gates[-3000:]}
```

> 由 `scripts/ci_autofix.py` 生成；**不会自动 merge**，请人工 review。"""
    pr = api(
        token,
        "POST",
        f"/repos/{repo}/pulls",
        body={
            "title": f"fix(ci): autofix {job_name} for {run['head_sha'][:7]}",
            "head": branch,
            "base": "main",
            "body": body,
            "draft": False,
        },
    )
    return pr["html_url"]


def fix_run(
    token: str,
    repo: str,
    repo_dir: Path,
    run: dict[str, Any],
    jobs: list[dict[str, Any]],
    logs: str,
    log_path: Path,
    args: argparse.Namespace,
) -> str:
    failed_job = next((j for j in jobs if j.get("conclusion") == "failure"), jobs[0])
    job_name = failed_job.get("name", "unknown")
    sha = run["head_sha"]

    log(f"准备 worktree: {sha[:7]} ({run['html_url']})")
    worktree = prepare_worktree(repo_dir, sha, run["id"])
    try:
        prompt = build_prompt(run, job_name, log_path, repo)
        cmd = [
            "opencode",
            "run",
            "--auto",
            "--title",
            f"CI autofix {run['id']} {job_name}",
            "--prompt",
            prompt,
        ]
        if args.model:
            cmd[3:3] = ["--model", args.model]
        if args.agent:
            cmd[3:3] = ["--agent", args.agent]
        log("调用 OpenCode 修复…")
        agent = run_cmd(cmd, worktree, timeout=args.agent_timeout_minutes * 60)
        agent_log = STATE_DIR / f"agent-{run['id']}.log"
        agent_log.write_text(agent.stdout, encoding="utf-8")
        if agent.returncode != 0:
            return f"agent 退出码 {agent.returncode}，见 {agent_log}"
        if "不要改代码" in agent.stdout and not run_cmd(["git", "status", "--porcelain"], worktree, timeout=60).stdout.strip():
            return "agent 判断为基础设施/CI 配置问题，未改代码"

        ok, gates = run_gates(worktree, args.coverage)
        if not ok:
            return "门禁未通过:\n" + gates
        files, lines = diff_size(worktree)
        if files == 0:
            return "agent 没有产生代码改动"
        if files > MAX_DIFF_FILES or lines > MAX_DIFF_LINES:
            return f"diff 过大 ({files} 文件 / {lines} 行)，拒绝提交"
        if args.dry_run:
            return f"dry-run: 门禁通过，diff {files} 文件 / {lines} 行（未 push）"

        branch = f"autofix/ci-{run['id']}-{re.sub(r'[^A-Za-z0-9_.-]+', '-', job_name)[:30]}"
        run_cmd(["git", "checkout", "-B", branch], worktree, timeout=120, check=True)
        run_cmd(
            ["git", "-c", "user.name=ci-autofix", "-c", "user.email=ci-autofix@users.noreply.github.com",
             "commit", "-m", f"fix(ci): autofix {job_name} for {sha[:7]}"],
            worktree,
            timeout=300,
            check=True,
        )
        run_cmd(["git", "push", "-u", "origin", f"HEAD:refs/heads/{branch}"], worktree, timeout=600, check=True)
        pr_url = create_pr(token, repo, run, branch, job_name, gates)
        return f"已创建 PR: {pr_url}"
    finally:
        cleanup_worktree(repo_dir, worktree)


def process_run(
    token: str,
    repo: str,
    repo_dir: Path,
    run: dict[str, Any],
    state: dict[str, Any],
    args: argparse.Namespace,
) -> bool:
    run_id = str(run["id"])
    rec = state.setdefault("runs", {}).setdefault(
        run_id,
        {"sha": run["head_sha"], "attempt": 0, "rerun_done": False, "status": "new"},
    )
    if rec.get("status") in ("fixed", "ci_config", "manual", "no_changes"):
        return False
    # 刚触发重跑时，GitHub 可能仍返回旧的 completed/failure 快照；15 分钟内不要重复触发。
    if rec.get("status") == "rerun_pending":
        rerun_at = rec.get("rerun_at", 0)
        if time.time() - rerun_at < 15 * 60:
            return False
    if rec.get("attempt", 0) >= MAX_ATTEMPTS_PER_SHA:
        rec["status"] = "manual"
        save_state(state)
        notify("CI autofix 停止", f"run {run_id} 已达最大尝试次数，请人工处理 {run['html_url']}")
        return False

    jobs = api(token, "GET", f"/repos/{repo}/actions/runs/{run['id']}/jobs").get("jobs", [])
    failed = [j for j in jobs if j.get("conclusion") == "failure"]
    if not failed:
        rec["status"] = "manual"
        save_state(state)
        return False

    full_logs = "\n\n".join(
        f"===== job: {j.get('name')} ({j.get('id')}) =====\n" + job_logs(token, repo, j["id"]) for j in failed
    )
    # 分类必须用**完整日志**: 截断可能把中间的错误段 (例如 emulator boot 失败) 丢掉。
    kind = classify(run, jobs, full_logs)
    logs = truncate_middle(full_logs, MAX_LOG_CHARS)
    log_path = STATE_DIR / f"failure-{run_id}.log"
    # 给 agent 的文件同时带"错误行摘要"，避免中间段被截断后丢失根因。
    log_path.write_text(
        "===== failure signals =====\n" + failure_signals(full_logs) + "\n\n===== truncated full log =====\n" + logs,
        encoding="utf-8",
    )
    log(f"run {run_id} 归类: {kind} ({run['name']} / {', '.join(j.get('name','?') for j in failed)})")

    if args.dry_run:
        log(f"[dry-run] 不会重跑/调用 agent/推送。日志: {log_path}")
        return False

    if kind == "ci_config":
        rec["status"] = "ci_config"
        save_state(state)
        notify("CI 配置问题（不自动改代码）", f"{run['name']} {run['html_url']}")
        return False

    if kind == "infra":
        if not rec.get("rerun_done"):
            rerun_failed_jobs(token, repo, run["id"])
            rec["rerun_done"] = True
            rec["status"] = "rerun_pending"
            rec["rerun_at"] = time.time()
            save_state(state)
            notify("CI 基础设施失败，已触发重跑", f"{run['name']} {run['html_url']}")
            return True
        rec["status"] = "manual"
        save_state(state)
        notify("CI 基础设施失败重跑仍失败", f"请人工检查 {run['html_url']}")
        return False

    # code 类：测试断言失败先重跑一次，排除 flaky；编译/lint/覆盖率直接修。
    deterministic = any(p in failure_signals(logs) for p in DETERMINISTIC_CODE_PATTERNS)
    if not deterministic and not rec.get("rerun_done"):
        rerun_failed_jobs(token, repo, run["id"])
        rec["rerun_done"] = True
        rec["status"] = "rerun_pending"
        rec["rerun_at"] = time.time()
        save_state(state)
        notify("CI 测试失败，先重跑一次排除 flaky", f"{run['html_url']}")
        return True

    rec["attempt"] = rec.get("attempt", 0) + 1
    rec["status"] = "fixing"
    save_state(state)
    try:
        result = fix_run(token, repo, repo_dir, run, jobs, logs, log_path, args)
        rec["status"] = "fixed" if result.startswith("已创建 PR:") else ("no_changes" if "没有产生" in result else "manual")
        rec["result"] = result
        save_state(state)
        notify("CI autofix 结果", f"{run['name']}: {result[:180]}")
        return result.startswith("已创建 PR:")
    except Exception as e:
        rec["status"] = "manual"
        rec["result"] = f"{type(e).__name__}: {e}"
        save_state(state)
        notify("CI autofix 异常", f"{type(e).__name__}: {e}")
        return False


def poll_once(token: str, repo: str, repo_dir: Path, args: argparse.Namespace, state: dict[str, Any]) -> None:
    # 首次启动不回填历史失败（否则会把已经修过的旧 run 再修一遍）。
    # dry-run 不写 state，便于离线查看分类；真实运行才建立 started_at。
    started_at = state.get("started_at", 0.0)
    min_created = max(0.0, started_at - 10 * 60) if started_at else 0.0
    runs = list_failed_runs(token, repo, tuple(args.workflow), args.since_days, min_created)
    log(f"发现 {len(runs)} 个最近失败 run")
    fixes = 0
    for run in runs:
        if fixes >= args.max_fixes_per_poll:
            break
        try:
            if process_run(token, repo, repo_dir, run, state, args):
                fixes += 1
        except Exception as e:
            log(f"处理 run {run.get('id')} 失败: {type(e).__name__}: {e}")
            state.setdefault("runs", {}).setdefault(str(run.get("id")), {})["status"] = "manual"
            save_state(state)
    save_state(state)


def main() -> None:
    parser = argparse.ArgumentParser(description="GitHub Actions failure watcher + OpenCode autofix")
    parser.add_argument("--repo", default=DEFAULT_REPO)
    parser.add_argument("--repo-dir", default=str(Path(__file__).resolve().parents[1]))
    parser.add_argument("--workflow", action="append", default=None, help="可重复；默认 CI/CD + Android Nightly")
    parser.add_argument("--once", action="store_true", help="只轮询一次（launchd 用这个）")
    parser.add_argument("--watch", action="store_true", help="常驻循环")
    parser.add_argument("--interval", type=int, default=300)
    parser.add_argument("--since-days", type=int, default=2)
    parser.add_argument("--max-fixes-per-poll", type=int, default=1)
    parser.add_argument("--agent-timeout-minutes", type=int, default=45)
    parser.add_argument("--model", default=None)
    parser.add_argument("--agent", default=None)
    parser.add_argument("--coverage", action="store_true", help="额外跑覆盖率门禁（慢）")
    parser.add_argument("--dry-run", action="store_true", help="只分析/跑 agent，不 push/开 PR/重跑")
    args = parser.parse_args()
    if not args.workflow:
        args.workflow = list(DEFAULT_WORKFLOWS)
    if not args.once and not args.watch:
        args.once = True

    repo_dir = Path(args.repo_dir).resolve()
    if not (repo_dir / ".git").exists():
        raise SystemExit(f"--repo-dir 不是 git 仓库: {repo_dir}")

    token = load_token()
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    with LOCK_FILE.open("w") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            log("已有 watcher 在运行，退出")
            return
        state = load_state()
        if not args.dry_run and "started_at" not in state:
            state["started_at"] = time.time()
            save_state(state)
        while True:
            try:
                poll_once(token, args.repo, repo_dir, args, state)
            except Exception as e:
                log(f"轮询异常: {type(e).__name__}: {e}")
                notify("CI autofix 轮询异常", f"{type(e).__name__}: {e}")
            if args.once:
                break
            time.sleep(args.interval)


if __name__ == "__main__":
    main()
