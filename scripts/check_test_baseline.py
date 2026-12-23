#!/usr/bin/env python3
"""单测数量基线检查。

目的: 防止"删用例 / 加 @Ignore / 过滤掉文件"让 CI 变绿 —— 这类改动不会让
`failures == 0` 变红, 但会让防线静默缩小。基线只允许**上调** (新增测试后
跑 `--update` 并提交), 删除用例必须显式改基线, 评审可见。

用法:
  python3 scripts/check_test_baseline.py              # CI: 与基线比较
  python3 scripts/check_test_baseline.py --update     # 重新生成基线 (提交前手动跑)
  python3 scripts/check_test_baseline.py --self-test  # 合成 JUnit XML + 基线自检门禁逻辑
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


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--results", type=Path, default=DEFAULT_RESULTS)
    parser.add_argument("--baseline", type=Path, default=DEFAULT_BASELINE)
    parser.add_argument("--update", action="store_true")
    parser.add_argument("--self-test", action="store_true", help="用合成 JUnit XML + 基线自检门禁逻辑")
    args = parser.parse_args(argv)

    if args.self_test:
        return run_self_test()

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


def run_self_test() -> int:
    import io
    import tempfile
    from contextlib import redirect_stderr, redirect_stdout

    def junit_xml(tests: int, skipped: int = 0, failures: int = 0, errors: int = 0) -> str:
        return (
            '<?xml version="1.0" encoding="UTF-8"?>\n'
            f'<testsuite name="cn.srv0.sshinjector.SyntheticTest" tests="{tests}" '
            f'skipped="{skipped}" failures="{failures}" errors="{errors}" time="0.01">\n'
            "</testsuite>\n"
        )

    def run_gate(files: dict[str, str], baseline: dict | None) -> tuple[int, str, str]:
        with tempfile.TemporaryDirectory() as tmp:
            results = Path(tmp) / "results"
            results.mkdir()
            for name, content in files.items():
                (results / name).write_text(content, encoding="utf-8")
            baseline_path = Path(tmp) / "baseline.json"
            if baseline is not None:
                baseline_path.write_text(json.dumps(baseline), encoding="utf-8")
            out, err = io.StringIO(), io.StringIO()
            with redirect_stdout(out), redirect_stderr(err):
                code = main(["--results", str(results), "--baseline", str(baseline_path)])
            return code, out.getvalue(), err.getvalue()

    # 1. 用例数 >= min_tests -> 通过 (相等是边界, 必须放行)
    code, out, err = run_gate({"TEST-A.xml": junit_xml(5)}, {"min_tests": 5})
    assert code == 0 and "test baseline ok: 5 tests (>= 5)" in out, (code, out, err)

    # 2. 用例数 < min_tests -> 失败, 两个数字都要出现
    code, _, err = run_gate({"TEST-A.xml": junit_xml(4)}, {"min_tests": 5})
    assert code == 1 and "unit test count dropped: 4 < baseline 5" in err, (code, err)

    # 3. skipped > 0 -> 失败, 哪怕总数仍 >= 基线 (@Ignore/Assume 的形态)
    code, _, err = run_gate({"TEST-A.xml": junit_xml(5, skipped=1)}, {"min_tests": 1})
    assert code == 1 and "1 unit tests were skipped" in err, (code, err)

    # 4. 多个 XML 文件必须求和 (单个文件都不够, 合计够 -> 通过; 合计差 1 -> 失败)
    files = {"TEST-A.xml": junit_xml(2), "TEST-B.xml": junit_xml(3)}
    code, out, err = run_gate(files, {"min_tests": 5})
    assert code == 0 and "test baseline ok: 5 tests" in out, (code, out, err)
    code, _, err = run_gate(files, {"min_tests": 6})
    assert code == 1 and "5 < baseline 6" in err, (code, err)

    # 5. 畸形 XML -> 无法识别 testsuite, 零结果必须明确失败而不是静默通过
    code, _, err = run_gate({"TEST-BROKEN.xml": '<testsuite tests="9" OOPS'}, {"min_tests": 1})
    assert code == 1 and "no unit test results found" in err, (code, err)

    # 6. 零用例 -> 失败 (空目录与 tests="0" 同口径)
    code, _, err = run_gate({"TEST-EMPTY.xml": junit_xml(0)}, {"min_tests": 0})
    assert code == 1 and "no unit test results found" in err, (code, err)

    # 7. failures/errors > 0 -> 失败, 且先于数量比较 (基线再低也救不回来)
    code, _, err = run_gate({"TEST-A.xml": junit_xml(10, failures=1, errors=2)}, {"min_tests": 1})
    assert code == 1 and "unit tests failed: failures=1 errors=2" in err, (code, err)

    print("[test-baseline] self-test OK")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
