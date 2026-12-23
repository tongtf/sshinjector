#!/usr/bin/env python3
"""Check package layering direction in main sources.

Rules (docs/specs/2026-12-22-code-quality-refactor-plan.md §0.1):
  * domain/** must not import ui.* or implementation details of data.*
  * ui/** must not import Room DAOs / entities

Only real `import` statements are inspected (KDoc / comments are ignored).
Usage:
  python3 scripts/check_layering.py [--warn|--strict] [--self-test]
"""

from __future__ import annotations

import argparse
import re
import sys
from dataclasses import dataclass
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_SOURCE = REPO_ROOT / "app" / "src" / "main" / "java"
PKG_ROOT = "cn.srv0.sshinjector"

IMPORT_RE = re.compile(r"^\s*import\s+([A-Za-z0-9_.*]+)")

# (source relative prefix under the base package, forbidden import prefixes)
RULES: list[tuple[str, tuple[str, ...]]] = [
    (
        "domain/",
        (
            f"{PKG_ROOT}.ui.",
            f"{PKG_ROOT}.data.local.dao.",
            f"{PKG_ROOT}.data.local.entity.",
            f"{PKG_ROOT}.data.local.preferences.",
            f"{PKG_ROOT}.data.remote.tunnel.",
            "androidx.room.",
        ),
    ),
    (
        "ui/",
        (
            f"{PKG_ROOT}.data.local.dao.",
            f"{PKG_ROOT}.data.local.entity.",
            "androidx.room.",
        ),
    ),
]


@dataclass(frozen=True)
class Finding:
    rel_path: str
    line: int
    import_name: str
    rule: str


def layer_of(rel_pkg_path: str) -> str | None:
    for layer, _ in RULES:
        if rel_pkg_path.startswith(layer):
            return layer
    return None


def check_file(path: Path, base_pkg: Path, root: Path) -> list[Finding]:
    rel_pkg = path.relative_to(base_pkg).as_posix()
    layer = layer_of(rel_pkg)
    if layer is None:
        return []
    forbidden = next(prefixes for name, prefixes in RULES if name == layer)
    findings: list[Finding] = []
    with path.open("r", encoding="utf-8", errors="replace") as handle:
        for lineno, line in enumerate(handle, 1):
            match = IMPORT_RE.match(line)
            if not match:
                continue
            imported = match.group(1)
            for prefix in forbidden:
                if imported.startswith(prefix):
                    findings.append(
                        Finding(
                            rel_path=path.relative_to(root).as_posix(),
                            line=lineno,
                            import_name=imported,
                            rule=f"{layer} must not import {prefix}*",
                        )
                    )
                    break
    return findings


def scan(source: Path, root: Path) -> list[Finding]:
    base_pkg = source / Path(*PKG_ROOT.split("."))
    if not base_pkg.is_dir():
        return []
    findings: list[Finding] = []
    for path in sorted(source.rglob("*.kt")):
        if not path.is_relative_to(base_pkg):
            continue
        findings.extend(check_file(path, base_pkg, root))
    return findings


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, default=DEFAULT_SOURCE)
    parser.add_argument("--strict", action="store_true")
    parser.add_argument("--warn", dest="strict", action="store_false", help="warning mode (default)")
    parser.set_defaults(strict=False)
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args(argv)

    if args.self_test:
        return run_self_test()

    findings = scan(args.source, REPO_ROOT)
    if findings:
        print(f"[layering] {len(findings)} forbidden import(s):")
        for item in findings:
            print(f"  {item.rel_path}:{item.line}  {item.import_name}  ({item.rule})")
        return 1 if args.strict else 0
    print("[layering] OK: domain/ui import boundaries respected")
    return 0


def run_self_test() -> int:
    import tempfile

    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        source = root / "src"
        base = source / Path(*PKG_ROOT.split("."))
        files = {
            base / "domain" / "Bad.kt": (
                f"package {PKG_ROOT}.domain\n"
                f"import {PKG_ROOT}.ui.viewmodel.LogLevel\n"
                f"import {PKG_ROOT}.data.local.dao.ServerDao\n"
                "// import cn.srv0.sshinjector.ui.viewmodel.Fake\n"
                "import cn.srv0.sshinjector.domain.model.ServerConfig\n"
                "import android.util.Log\n"
            ),
            base / "domain" / "Good.kt": (
                f"package {PKG_ROOT}.domain\n"
                "import android.content.Context\n"
                "import cn.srv0.sshinjector.domain.obs.LogLevel\n"
            ),
            base / "ui" / "BadUi.kt": (
                f"package {PKG_ROOT}.ui\n"
                f"import {PKG_ROOT}.data.local.entity.ServerEntity\n"
                "import androidx.room.Dao\n"
            ),
            base / "ui" / "GoodUi.kt": (
                f"package {PKG_ROOT}.ui\n"
                "import android.net.Uri\n"
                f"import {PKG_ROOT}.domain.model.ServerConfig\n"
            ),
            base / "data" / "Anything.kt": (
                f"package {PKG_ROOT}.data\n"
                f"import {PKG_ROOT}.ui.viewmodel.LogLevel\n"
            ),
        }
        for path, content in files.items():
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
        findings = scan(source, root)
        got = sorted((Path(f.rel_path).name, f.import_name) for f in findings)
        expected = sorted(
            [
                ("Bad.kt", f"{PKG_ROOT}.ui.viewmodel.LogLevel"),
                ("Bad.kt", f"{PKG_ROOT}.data.local.dao.ServerDao"),
                ("BadUi.kt", f"{PKG_ROOT}.data.local.entity.ServerEntity"),
                ("BadUi.kt", "androidx.room.Dao"),
            ]
        )
        assert got == expected, f"self-test mismatch: {got} != {expected}"
    print("[layering] self-test OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
