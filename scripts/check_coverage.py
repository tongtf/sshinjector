#!/usr/bin/env python3
"""覆盖率基线检查 (JaCoCo report.xml → 只升不降)。

用法:
  python3 scripts/check_coverage.py --update          # 重新生成基线 (提交前手动跑)
  python3 scripts/check_coverage.py                   # CI: 任一包行覆盖下降 > max_drop 即失败
  python3 scripts/check_coverage.py --max-drop 0.2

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


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--report", type=Path, default=DEFAULT_REPORT)
    parser.add_argument("--baseline", type=Path, default=DEFAULT_BASELINE)
    parser.add_argument("--update", action="store_true", help="把当前报告写成新基线")
    parser.add_argument("--max-drop", type=float, default=0.5, help="允许的最大下降百分点 (默认 0.5)")
    args = parser.parse_args()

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
        payload = {
            "overall_line": overall,
            "packages": dict(sorted(current.items())),
        }
        # 保留人工设定的最低门槛 (只升不降的另一个维度)
        if args.baseline.is_file():
            old = json.loads(args.baseline.read_text(encoding="utf-8"))
            if old.get("minimums"):
                payload["minimums"] = old["minimums"]
        args.baseline.parent.mkdir(parents=True, exist_ok=True)
        args.baseline.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        print(f"baseline updated: {args.baseline} ({len(current)} packages, overall {overall:.2%})")
        return 0

    if not args.baseline.is_file():
        print(
            f"::error::coverage baseline missing: {args.baseline}\n"
            "run: python3 scripts/check_coverage.py --update",
            file=sys.stderr,
        )
        return 1

    baseline = json.loads(args.baseline.read_text(encoding="utf-8"))
    base_packages: dict[str, float] = baseline.get("packages", {})
    threshold = args.max_drop / 100.0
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


if __name__ == "__main__":
    raise SystemExit(main())
