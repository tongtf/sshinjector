# CI 失败自动监控 + OpenCode 自动修复

脚本：`scripts/ci_autofix.py`
launchd 模板：`scripts/com.tongtf.sshinjector.ci-autofix.plist.example`

## 安全边界

- 只处理 **同仓 main** 上、`CI/CD` / `Android Nightly` 的失败 run。
- 只创建 `autofix/ci-*` 分支并开 PR，**不自动 merge、不直接 push main**。
- 基础设施/CI 配置失败不交给 AI 改代码：
  - `sdkmanager` / `Failed to find package` / `No compatible devices` / artifact 409 / emulator accel 等 → 只通知人工。
  - emulator boot 超时、网络 5xx、磁盘满等 → 自动重跑一次。
- 测试断言失败先重跑一次排除 flaky；编译/lint/覆盖率失败直接进入修复。
- 同一失败 run 最多一次修复；修复后必须在本机跑完：
  `testDebugUnitTest` / `ktlintCheck` / `detekt` / `lintDebug` / 测试基线。
- diff 上限默认 25 文件 / 800 行；超出拒绝提交。
- Agent 被明确禁止：删测试、加 `@Ignore`、弱化断言、改覆盖率基线、改 `.github/workflows`。

## Token

优先级：

1. `GITHUB_TOKEN` / `GH_TOKEN` 环境变量
2. `~/.git-credentials` 中 `github.com` 的 `user:token`

token 只需要：

- Actions: read（下载 job 日志）
- Contents: write（push autofix 分支）
- Pull requests: write（创建 PR）

不要给 `admin` / `workflow` 权限。

## 手动运行

```bash
# 只分类，不重跑、不调 agent、不推送（建议先跑这个）
python3 scripts/ci_autofix.py --once --dry-run

# 处理一个失败 run（会调 OpenCode，可能 10-30 分钟）
python3 scripts/ci_autofix.py --once

# 额外跑覆盖率门禁（更慢）
python3 scripts/ci_autofix.py --once --coverage

# 指定模型/agent
python3 scripts/ci_autofix.py --once --model <provider/model> --agent build
```

状态与日志：

```text
~/.local/state/sshinjector-ci-autofix/state.json
~/.local/state/sshinjector-ci-autofix/watcher.log
~/.local/state/sshinjector-ci-autofix/failure-<run_id>.log
~/.local/state/sshinjector-ci-autofix/agent-<run_id>.log
```

## launchd（macOS）

```bash
mkdir -p ~/.local/state/sshinjector-ci-autofix
sed -e "s#__REPO_DIR__#$HOME/workspace/sshinjector#g" \
    -e "s#__HOME__#$HOME#g" \
    scripts/com.tongtf.sshinjector.ci-autofix.plist.example \
    > ~/Library/LaunchAgents/com.tongtf.sshinjector.ci-autofix.plist

launchctl unload ~/Library/LaunchAgents/com.tongtf.sshinjector.ci-autofix.plist 2>/dev/null || true
launchctl load ~/Library/LaunchAgents/com.tongtf.sshinjector.ci-autofix.plist

launchctl list | grep sshinjector
tail -f ~/.local/state/sshinjector-ci-autofix/watcher.log
```

`StartInterval=300` 表示每 5 分钟轮询。脚本内部用 `watcher.lock` 防止重叠执行。

## 工作流

```text
GitHub run failure
  → 下载 failed job 日志
  → 分类
      ci_config → 通知，退出
      infra     → rerun-failed-jobs 一次
      code      → 测试失败先 rerun 一次；编译/lint 直接修
  → git worktree add /tmp/sshinjector-autofix-<run>
  → opencode run --auto（读 AGENTS.md + 失败日志）
  → 独立跑 4 个门禁 + 测试基线
  → diff 大小检查
  → commit + push autofix/ci-<run>-<job>
  → GitHub API 创建 PR（人工 review）
```

## 已知限制

- OpenCode 默认需要本机已登录/配置模型；launchd 环境不继承交互 shell 的全部变量，必要时在 plist 的
  `EnvironmentVariables` 里补模型 provider 的 key。
- 如果失败是 **CI 配置**（例如 ABI/emulator/artifact 名字冲突），脚本只通知；这类改动仍需人审，
  避免机器人为了“修绿”而改掉门禁。
- 自动修复只覆盖 `main`；PR 分支的 CI 失败不会触发（避免在 autofix 分支上递归修复）。
- 不自动关闭/复用旧 PR；同一 run 状态记录在 `state.json`，清空该文件可重新处理。
