#!/usr/bin/env python3
"""Check Kotlin source file sizes against the single-responsibility budget.

Rules (docs/specs/2026-12-22-code-quality-refactor-plan.md §0.1):
  * production Kotlin files: hard limit 600 lines (default)
  * allowlisted files (with reason + expiry) may exceed temporarily
  * exits 0 in warning mode (default), 1 in --strict mode when violations exist

Allowlist entries live in scripts/file_size_allowlist.json and MUST carry a
non-empty "reason" and an "expires" date (YYYY-MM-DD). An expired entry stops
suppressing the violation, so the file becomes visible again even in warning
mode. Entries whose file is already within budget are reported as stale and
should be deleted (the list is only allowed to shrink).

Usage:
  python3 scripts/check_file_size.py [--limit 600] [--warn|--strict]
                                     [--allowlist FILE] [--self-test]
"""

from __future__ import annotations

import argparse
import json
import sys
from dataclasses import dataclass
from datetime import date
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_SOURCE = REPO_ROOT / "app" / "src" / "main" / "java"
DEFAULT_ALLOWLIST = REPO_ROOT / "scripts" / "file_size_allowlist.json"
DEFAULT_LIMIT = 600


@dataclass(frozen=True)
class AllowlistEntry:
    reason: str
    expires: date


@dataclass(frozen=True)
class Violation:
    rel_path: str
    lines: int
    limit: int
    note: str = ""


def count_lines(path: Path) -> int:
    with path.open("r", encoding="utf-8", errors="replace") as handle:
        return sum(1 for _ in handle)


def parse_allowlist(data: dict, path: Path) -> dict[str, AllowlistEntry]:
    entries: dict[str, AllowlistEntry] = {}
    for rel_path, raw in data.items():
        if not isinstance(raw, dict):
            raise SystemExit(f"[file-size] allowlist entry must be an object: {rel_path} ({path})")
        reason = raw.get("reason")
        if not isinstance(reason, str) or not reason.strip():
            raise SystemExit(f"[file-size] allowlist entry needs a non-empty 'reason': {rel_path} ({path})")
        expires_raw = raw.get("expires")
        try:
            expires = date.fromisoformat(str(expires_raw))
        except ValueError:
            raise SystemExit(
                f"[file-size] allowlist entry needs 'expires' as YYYY-MM-DD: {rel_path} ({path})"
            ) from None
        entries[rel_path] = AllowlistEntry(reason=reason.strip(), expires=expires)
    return entries


def load_allowlist(path: Path | None) -> dict[str, AllowlistEntry]:
    if path is None or not path.is_file():
        return {}
    with path.open("r", encoding="utf-8") as handle:
        data = json.load(handle)
    if not isinstance(data, dict):
        raise SystemExit(f"[file-size] allowlist must be a JSON object: {path}")
    return parse_allowlist(data, path)


def scan(
    source: Path,
    limit: int,
    allowlist: dict[str, AllowlistEntry],
    root: Path,
    today: date | None = None,
) -> list[Violation]:
    violations: list[Violation] = []
    if not source.is_dir():
        return violations
    today = today or date.today()
    for path in sorted(source.rglob("*.kt")):
        lines = count_lines(path)
        if lines <= limit:
            continue
        rel = path.relative_to(root).as_posix() if path.is_relative_to(root) else path.as_posix()
        entry = allowlist.get(rel)
        if entry is not None and entry.expires >= today:
            continue
        note = ""
        if entry is not None:
            note = f"allowlist expired {entry.expires.isoformat()} ({entry.reason})"
        violations.append(Violation(rel, lines, limit, note))
    return violations


def stale_allowlist_entries(
    source: Path, limit: int, allowlist: dict[str, AllowlistEntry], root: Path
) -> list[tuple[str, AllowlistEntry]]:
    """Entries that no longer suppress anything (file split, deleted or under budget)."""
    stale: list[tuple[str, AllowlistEntry]] = []
    for rel_path, entry in sorted(allowlist.items()):
        path = root / rel_path
        if not path.is_file():
            stale.append((rel_path, entry))
        elif count_lines(path) <= limit:
            stale.append((rel_path, entry))
    return stale


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, default=DEFAULT_SOURCE)
    parser.add_argument("--limit", type=int, default=DEFAULT_LIMIT)
    parser.add_argument("--allowlist", type=Path, default=DEFAULT_ALLOWLIST)
    parser.add_argument("--strict", action="store_true")
    parser.add_argument("--warn", dest="strict", action="store_false", help="warning mode (default)")
    parser.set_defaults(strict=False)
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args(argv)

    if args.self_test:
        return run_self_test()

    allowlist = load_allowlist(args.allowlist)
    active = sorted((rel, e) for rel, e in allowlist.items() if e.expires >= date.today())
    if active:
        print(f"[file-size] {len(active)} allowlisted file(s) may exceed {args.limit} lines until expiry:")
        for rel_path, entry in active:
            print(f"  expires {entry.expires.isoformat()}  {rel_path}  ({entry.reason})")
    stale = stale_allowlist_entries(args.source, args.limit, allowlist, REPO_ROOT)
    if stale:
        print(f"[file-size] WARNING: {len(stale)} stale allowlist entr(ies) - remove them:")
        for rel_path, entry in stale:
            print(f"  {rel_path}  (expires {entry.expires.isoformat()})")

    violations = scan(args.source, args.limit, allowlist, REPO_ROOT)
    if violations:
        print(f"[file-size] {len(violations)} file(s) exceed {args.limit} lines:")
        for item in violations:
            suffix = f"  [{item.note}]" if item.note else ""
            print(f"  {item.lines:5d} lines  {item.rel_path}{suffix}")
        if args.strict:
            print("[file-size] strict mode: failing")
            return 1
        print("[file-size] warning mode: not failing (strict after the remaining splits)")
        return 0
    print(f"[file-size] OK: no Kotlin file (main sources) exceeds {args.limit} lines")
    return 0


def run_self_test() -> int:
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        source = root / "src"
        source.mkdir()
        (source / "Small.kt").write_text("x\n" * 10, encoding="utf-8")
        (source / "Big.kt").write_text("x\n" * 11, encoding="utf-8")
        (source / "Allowed.kt").write_text("x\n" * 20, encoding="utf-8")
        (source / "Expired.kt").write_text("x\n" * 30, encoding="utf-8")
        (source / "Ignored.txt").write_text("x\n" * 100, encoding="utf-8")
        allow = {
            "src/Allowed.kt": AllowlistEntry("test", date(2099, 1, 1)),
            "src/Expired.kt": AllowlistEntry("test", date(2000, 1, 1)),
        }
        today = date(2026, 12, 22)
        found = scan(source, 10, allow, root, today)
        assert [v.rel_path for v in found] == ["src/Big.kt", "src/Expired.kt"], found
        assert found[0].lines == 11 and found[0].note == "", found
        assert found[1].note.startswith("allowlist expired"), found
        # at limit 20 the valid allowlist entry still suppresses; the expired one does not
        assert [v.rel_path for v in scan(source, 20, allow, root, today)] == ["src/Expired.kt"]
        # comment-only / import-only lines still count: line budget is total file length
        assert scan(source, 30, allow, root, today) == [], "allowlist or high limit misbehaved"
        # stale entries: Allowed.kt is under budget at 20 -> must be reported for removal
        stale = stale_allowlist_entries(source, 20, allow, root)
        assert [rel for rel, _ in stale] == ["src/Allowed.kt"], stale

        good = {"a.kt": {"reason": "why", "expires": "2027-01-31"}}
        parsed = parse_allowlist(good, Path("test.json"))
        assert parsed["a.kt"] == AllowlistEntry("why", date(2027, 1, 31)), parsed
        for bad in (
            {"a.kt": {}},
            {"a.kt": {"reason": "why"}},
            {"a.kt": {"reason": "", "expires": "2027-01-31"}},
            {"a.kt": {"reason": "why", "expires": "not-a-date"}},
            {"a.kt": "why"},
        ):
            try:
                parse_allowlist(bad, Path("test.json"))
            except SystemExit:
                pass
            else:
                raise AssertionError(f"malformed allowlist accepted: {bad}")
    print("[file-size] self-test OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
