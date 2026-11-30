#!/usr/bin/env python3
"""单测数量基线检查。

目的: 防止"删用例 / 加 @Ignore / 过滤掉文件"让 CI 变绿 —— 这类改动不会让
`failures == 0` 变红, 但会让防线静默缩小。基线只允许**上调** (新增测试后
跑 `--update` 并提交), 删除用例必须显式改基线, 评审可见。
"""
from __future__ import annotations

import argparse
import glob
import json
import re
import sys
from pathlib import Path

DEFAULT_RESULTS = Path("app/build/test-results/testDebugUnitTest")
DEFAULT_BASELINE = Path("scripts/test-baseline.json")


def collect(results_dir: Path) -> tuple[int, int, int, int]:
    files = glob.glob(str(results_dir / "TEST-*.xml"))
    total = skipped = failures = errors = 0
    for path in files:
        text = Path(path).read_text(encoding="utf-8", errors="replace")[:2000]
        match = re.search(r'<testsuite\b[^>]*>', text)
        if not match:
            continue
        tag = match.group(0)

        def attr(name: str) -> int:
            hit = re.search(r'%s="(\d+)"' % name, tag)
            return int(hit.group(1)) if hit else 0

        total += attr("tests")
        skipped += attr("skipped")
        failures += attr("failures")
        errors += attr("errors")
    return total, skipped, failures, errors


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--results", type=Path, default=DEFAULT_RESULTS)
    parser.add_argument("--baseline", type=Path, default=DEFAULT_BASELINE)
    parser.add_argument("--update", action="store_true")
    args = parser.parse_args()

    total, skipped, failures, errors = collect(args.results)
    if total == 0:
        print("::error::no unit test results found", file=sys.stderr)
        return 1
    if failures or errors:
        print(f"::error::unit tests failed: failures={failures} errors={errors}", file=sys.stderr)
        return 1
    if skipped:
        print(f"::error::{skipped} unit tests were skipped (deleted/@Ignore/Assume)", file=sys.stderr)
        return 1

    if args.update:
        args.baseline.parent.mkdir(parents=True, exist_ok=True)
        args.baseline.write_text(json.dumps({"min_tests": total}, indent=2) + "\n", encoding="utf-8")
        print(f"baseline updated: {args.baseline} (min_tests={total})")
        return 0

    if not args.baseline.is_file():
        print(
            f"::error::test baseline missing: {args.baseline}\n"
            "run: python3 scripts/check_test_baseline.py --update",
            file=sys.stderr,
        )
        return 1

    minimum = int(json.loads(args.baseline.read_text(encoding="utf-8")).get("min_tests", 0))
    if total < minimum:
        print(
            f"::error::unit test count dropped: {total} < baseline {minimum}. "
            "删除用例必须显式更新 scripts/test-baseline.json 并说明原因。",
            file=sys.stderr,
        )
        return 1
    print(f"test baseline ok: {total} tests (>= {minimum}), 0 skipped")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
