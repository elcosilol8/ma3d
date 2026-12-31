#!/usr/bin/env python3
"""Phase 0 minimal style checker (declared deviation from ktlint, ADR-0002).

Enforces, for every .kt/.kts file outside build outputs:
- no tab characters, no trailing whitespace, final newline present
- line length <= 120 characters
- no TODO/FIXME without a registry reference like TODO(MA3D-123)
- package declaration matches the directory under src/main|test/kotlin
Exits non-zero and prints every violation when any check fails.
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SKIP_DIRS = {"build", ".gradle", ".gradle-user-home", ".git"}
MAX_LINE = 120
TODO_RE = re.compile(r"\b(TODO|FIXME)\b(?!\s*\(\s*MA3D-\d+\s*\))")
PACKAGE_RE = re.compile(r"^package\s+([\w.]+)", re.MULTILINE)


def expected_package(path: Path) -> str | None:
    parts = path.parts
    for marker in ("main", "test"):
        if marker in parts:
            idx = parts.index(marker)
            if idx + 1 < len(parts) and parts[idx + 1] == "kotlin":
                return ".".join(parts[idx + 2:-1])
    return None


def main() -> int:
    if "--help" in sys.argv:
        print(__doc__)
        return 0
    violations: list[str] = []
    checked = 0
    for path in sorted(ROOT.rglob("*")):
        if not path.is_file() or path.suffix not in (".kt", ".kts"):
            continue
        if any(p in SKIP_DIRS for p in path.parts):
            continue
        checked += 1
        rel = path.relative_to(ROOT)
        text = path.read_text(encoding="utf-8", errors="replace")
        if text and not text.endswith("\n"):
            violations.append(f"{rel}: missing final newline")
        for number, line in enumerate(text.splitlines(), 1):
            if "\t" in line:
                violations.append(f"{rel}:{number}: tab character")
            if line != line.rstrip():
                violations.append(f"{rel}:{number}: trailing whitespace")
            if len(line) > MAX_LINE:
                violations.append(f"{rel}:{number}: line too long ({len(line)} > {MAX_LINE})")
            if TODO_RE.search(line):
                violations.append(f"{rel}:{number}: TODO/FIXME without registry reference")
        if path.suffix == ".kt":
            expected = expected_package(path)
            match = PACKAGE_RE.search(text)
            if expected and match and match.group(1) != expected:
                violations.append(f"{rel}: package {match.group(1)} != directory {expected}")
            if expected and not match:
                violations.append(f"{rel}: missing package declaration")
    if violations:
        print(f"style-check: {len(violations)} violation(s) in {checked} files")
        for violation in violations:
            print(f"  {violation}")
        return 1
    print(f"style-check: ok ({checked} Kotlin files)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
