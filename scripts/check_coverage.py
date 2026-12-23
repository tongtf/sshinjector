#!/usr/bin/env python3
"""覆盖率基线检查 (JaCoCo report.xml → 只升不降)。

用法:
  python3 scripts/check_coverage.py --update          # 重新生成基线 (提交前手动跑)
  python3 scripts/check_coverage.py                   # CI: 任一包行覆盖下降 > max_drop 即失败
  python3 scripts/check_coverage.py --max-drop 0.2
  python3 scripts/check_coverage.py --self-test       # 合成 JaCoCo XML + 基线自检门禁逻辑

为什么按包而不是全局: 全局一个数字会被"新增大量低覆盖 UI 代码"稀释, 也会被
"删掉高覆盖测试、补低覆盖测试"对冲。按包才能让 domain/vpn 的下降直接变红。
"""
from __future__ import annotations

import argparse
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

DEFAULT_REPORT = Path("app/build/reports/coverage/test/debug/report.xml")
DEFAULT_BASELINE = Path("scripts/coverage-baseline.json")


def line_ratio(counter: ET.Element | None) -> float | None:
    if counter is None:
        return None
    missed = int(counter.get("missed", "0"))
    covered = int(counter.get("covered", "0"))
    total = missed + covered
    return None if total == 0 else covered / total


def parse_report(path: Path) -> tuple[dict[str, float], float | None]:
    root = ET.parse(path).getroot()
    packages: dict[str, float] = {}
    for pkg in root.findall("package"):
        name = (pkg.get("name") or "").replace("/", ".")
        counter = pkg.find("counter[@type='LINE']")
        ratio = line_ratio(counter)
        if ratio is not None:
            packages[name] = round(ratio, 4)
    overall = line_ratio(root.find("counter[@type='LINE']"))
    return packages, (round(overall, 4) if overall is not None else None)


def evaluate_gate(
    baseline: dict,
    current: dict[str, float],
    overall: float | None,
    max_drop: float,
) -> tuple[list[str], list[str]]:
    """纯判定 (不打印/不退出): 返回 (failures, missing)。"""
    base_packages: dict[str, float] = baseline.get("packages", {})
    threshold = max_drop / 100.0
    failures: list[str] = []
    missing: list[str] = []

    for name, base in base_packages.items():
        cur = current.get(name)
        if cur is None:
            missing.append(name)
            continue
        if cur < base - threshold:
            failures.append(f"{name}: {base:.2%} -> {cur:.2%} (下降 {(base - cur) * 100:.2f}pp)")

    # 绝对下限: 防止"新增大量未覆盖代码"稀释比例后 ratchet 仍然通过
    for name, floor in baseline.get("minimums", {}).items():
        cur = current.get(name)
        if cur is None:
            if name not in missing:
                missing.append(name)
            continue
        if cur < float(floor):
            failures.append(f"{name}: {cur:.2%} 低于绝对下限 {float(floor):.2%}")

    # 整体下限: overall_line 以前只写不读, 这里补上唯一的总覆盖门禁 (只升不降)
    overall_minimum = baseline.get("overall_minimum")
    if overall_minimum is not None:
        if overall is None:
            failures.append(f"整体: 报告缺少 LINE 计数, 无法校验 overall_minimum {float(overall_minimum):.2%}")
        elif overall < float(overall_minimum):
            failures.append(f"整体: {overall:.2%} 低于 overall_minimum {float(overall_minimum):.2%}")
    return failures, missing


def build_baseline_payload(old: dict, current: dict[str, float], overall: float | None) -> dict:
    """--update 的纯逻辑: overall_minimum 只升不降, minimums 原样保留。"""
    # 整体下限只升不降: 报告低于旧下限时保留旧值, 否则 update 会变成"降门"
    overall_minimum = old.get("overall_minimum")
    if overall is not None:
        overall_minimum = overall if overall_minimum is None else max(float(overall_minimum), overall)
    payload: dict = {"overall_line": overall}
    if overall_minimum is not None:
        payload["overall_minimum"] = overall_minimum
    payload["packages"] = dict(sorted(current.items()))
    # 保留人工设定的最低门槛 (只升不降的另一个维度)
    if old.get("minimums"):
        payload["minimums"] = old["minimums"]
    return payload


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--report", type=Path, default=DEFAULT_REPORT)
    parser.add_argument("--baseline", type=Path, default=DEFAULT_BASELINE)
    parser.add_argument("--update", action="store_true", help="把当前报告写成新基线")
    parser.add_argument("--max-drop", type=float, default=0.5, help="允许的最大下降百分点 (默认 0.5)")
    parser.add_argument("--self-test", action="store_true", help="用合成 JaCoCo XML + 基线自检门禁逻辑")
    args = parser.parse_args(argv)

    if args.self_test:
        return run_self_test()

    if not args.report.is_file():
        print(
            f"::error::coverage report not found: {args.report}\n"
            "run: ./gradlew createDebugUnitTestCoverageReport -Pcoverage",
            file=sys.stderr,
        )
        return 1

    current, overall = parse_report(args.report)
    if not current:
        print("::error::coverage report has no LINE counters", file=sys.stderr)
        return 1

    if args.update:
        old: dict = {}
        if args.baseline.is_file():
            old = json.loads(args.baseline.read_text(encoding="utf-8"))
        payload = build_baseline_payload(old, current, overall)
        args.baseline.parent.mkdir(parents=True, exist_ok=True)
        args.baseline.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        overall_text = f"{overall:.2%}" if overall is not None else "n/a"
        print(f"baseline updated: {args.baseline} ({len(current)} packages, overall {overall_text})")
        return 0

    if not args.baseline.is_file():
        print(
            f"::error::coverage baseline missing: {args.baseline}\n"
            "run: python3 scripts/check_coverage.py --update",
            file=sys.stderr,
        )
        return 1

    baseline = json.loads(args.baseline.read_text(encoding="utf-8"))
    failures, missing = evaluate_gate(baseline, current, overall, args.max_drop)

    if failures:
        print("::error::coverage regression detected", file=sys.stderr)
        for line in failures:
            print(f"  - {line}", file=sys.stderr)
        print(
            "如果这是有意的 (删除代码/重构), 跑 `python3 scripts/check_coverage.py --update` 并提交基线。",
            file=sys.stderr,
        )
        return 1

    if missing:
        print("::error::packages in baseline are missing from the report", file=sys.stderr)
        for name in missing:
            print(f"  - {name}", file=sys.stderr)
        return 1

    print(f"coverage ok: {len(current)} packages, overall {overall:.2%}")
    return 0


def run_self_test() -> int:
    import io
    import tempfile
    from contextlib import redirect_stderr, redirect_stdout

    def counts(ratio: float) -> tuple[int, int]:
        covered = round(ratio * 1000)
        return 1000 - covered, covered

    def jacoco_xml(packages: dict[str, float], overall: float | None) -> str:
        lines = ['<?xml version="1.0" encoding="UTF-8"?>', '<report name="self-test">']
        for name, ratio in packages.items():
            missed, covered = counts(ratio)
            lines.append(f'  <package name="{name.replace(".", "/")}">')
            lines.append(f'    <counter type="LINE" missed="{missed}" covered="{covered}"/>')
            lines.append("  </package>")
        if overall is not None:
            missed, covered = counts(overall)
            lines.append(f'  <counter type="LINE" missed="{missed}" covered="{covered}"/>')
        lines.append("</report>")
        return "\n".join(lines) + "\n"

    def run_gate(
        packages: dict[str, float],
        overall: float | None,
        baseline: dict | None,
        *extra: str,
    ) -> tuple[int, str, str]:
        with tempfile.TemporaryDirectory() as tmp:
            report = Path(tmp) / "report.xml"
            baseline_path = Path(tmp) / "baseline.json"
            report.write_text(jacoco_xml(packages, overall), encoding="utf-8")
            if baseline is not None:
                baseline_path.write_text(json.dumps(baseline), encoding="utf-8")
            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = main(["--report", str(report), "--baseline", str(baseline_path), *extra])
            return code, out.getvalue(), err.getvalue()

    baseline = {
        "overall_line": 0.6,
        "overall_minimum": 0.5,
        "packages": {"pkg.a": 0.8, "pkg.b": 0.7},
        "minimums": {"pkg.b": 0.6},
    }

    # 1. 全部达标 (整体高于下限, 包在容差内) -> 通过
    code, out, err = run_gate({"pkg.a": 0.8, "pkg.b": 0.7}, 0.6, baseline)
    assert code == 0 and "coverage ok" in out, (code, out, err)

    # 2. 单包下降超过容差 -> 失败且点名该包; --max-drop 放宽后同一报告通过
    code, _, err = run_gate({"pkg.a": 0.7, "pkg.b": 0.7}, 0.6, baseline)
    assert code == 1 and "pkg.a" in err and "下降" in err, (code, err)
    code, out, _ = run_gate({"pkg.a": 0.7, "pkg.b": 0.7}, 0.6, baseline, "--max-drop", "20")
    assert code == 0 and "coverage ok" in out, (code, out)

    # 3. 低于绝对下限 (0.7 -> 0.699 只降 0.1pp, 在容差内, 只可能是下限失败)
    floor_baseline = {"overall_minimum": 0.1, "packages": {"pkg.a": 0.7}, "minimums": {"pkg.a": 0.7}}
    code, _, err = run_gate({"pkg.a": 0.699}, 0.6, floor_baseline)
    assert code == 1 and "pkg.a" in err and "低于绝对下限" in err, (code, err)

    # 4. 整体低于 overall_minimum -> 失败并带整体消息
    code, _, err = run_gate({"pkg.a": 0.8, "pkg.b": 0.7}, 0.49, baseline)
    assert code == 1 and "整体" in err and "overall_minimum" in err, (code, err)

    # 5. 旧基线没有 overall_minimum -> 行为不变: 只看包, 整体多低都不管
    legacy = {"overall_line": 0.6, "packages": {"pkg.a": 0.8}}
    code, out, err = run_gate({"pkg.a": 0.8}, 0.1, legacy)
    assert code == 0 and "coverage ok" in out, (code, out, err)
    code, _, err = run_gate({"pkg.a": 0.5}, 0.6, legacy)
    assert code == 1 and "pkg.a" in err and "下降" in err, (code, err)

    # 6. 报告缺少根 LINE 计数但基线有整体下限 -> 明确失败, 不是崩溃/静默通过
    code, _, err = run_gate({"pkg.a": 0.8, "pkg.b": 0.7}, None, baseline)
    assert code == 1 and "整体" in err and "缺少 LINE 计数" in err, (code, err)

    # 7. --update: overall_minimum 只升不降, minimums 与全部包条目保留
    with tempfile.TemporaryDirectory() as tmp:
        report = Path(tmp) / "report.xml"
        baseline_path = Path(tmp) / "baseline.json"
        baseline_path.write_text(
            json.dumps(
                {
                    "overall_line": 0.55,
                    "overall_minimum": 0.5,
                    "packages": {"pkg.a": 0.1, "pkg.stale": 0.2},
                    "minimums": {"pkg.a": 0.6},
                }
            ),
            encoding="utf-8",
        )

        def update(packages: dict[str, float], overall: float | None) -> dict:
            report.write_text(jacoco_xml(packages, overall), encoding="utf-8")
            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = main(["--report", str(report), "--baseline", str(baseline_path), "--update"])
            assert code == 0, (code, out.getvalue(), err.getvalue())
            return json.loads(baseline_path.read_text(encoding="utf-8"))

        raised = update({"pkg.a": 0.8, "pkg.b": 0.7}, 0.6)
        assert raised["overall_minimum"] == 0.6, raised  # 0.5 -> 0.6 上调
        assert raised["minimums"] == {"pkg.a": 0.6}, raised  # 人工下限原样保留
        assert raised["packages"] == {"pkg.a": 0.8, "pkg.b": 0.7}, raised

        kept = update({"pkg.a": 0.8}, 0.4)
        assert kept["overall_minimum"] == 0.6, kept  # 报告更低也不下调
        assert kept["minimums"] == {"pkg.a": 0.6}, kept

        # 报告缺根 LINE 计数: 不得把已有整体下限丢掉 (也不得崩)
        no_overall = update({"pkg.a": 0.8}, None)
        assert no_overall["overall_minimum"] == 0.6, no_overall

        # 没有整体下限的旧基线: 用报告值补上
        baseline_path.write_text(json.dumps({"packages": {"pkg.a": 0.5}}), encoding="utf-8")
        seeded = update({"pkg.a": 0.7}, 0.55)
        assert seeded["overall_minimum"] == 0.55, seeded

    print("[coverage] self-test OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
