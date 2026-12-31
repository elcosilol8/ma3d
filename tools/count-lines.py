#!/usr/bin/env python3
"""Ma3d line-count tool (Phase 0 form of Part IV section 4.1.6).

Counts physical Kotlin lines (.kt production/test by source set, .kts build
logic as Part IV), excluding build outputs, generated and vendored code.
Prints the master budget table (section 0.1), the Phase 0 envelope, and
per-module actuals with blank/comment columns so padding stays visible.
"""
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

# Module -> budget part. Tests of a module count toward the module's part.
MODULE_PART = {
    "math": "I", "ecs": "I", "core": "I", "render": "I", "assets": "I",
    "render-pbr": "I", "physics": "I", "audio": "I", "animation": "I",
    "platform-jvm": "I", "platform-android": "I", "net": "I", "content": "I",
    "rotlang": "II", "rotlang-vm": "II", "rotlang-stdlib": "II",
    "editor": "III", "gameplay": "III",
    "testkit": "IV", "build-logic": "IV", "cli": "IV", "bench": "IV",
    "i18n": "IV", "a11y": "IV", "telemetry": "IV",
    "samples/hello-engine": "III", "samples/vertical-slice": "III",
    "samples/ui-hud": "III",
}
BUDGET = {  # part: (production, tests, total) from section 0.1
    "I": (171_000, 89_000, 260_000),
    "II": (91_000, 49_000, 140_000),
    "III": (135_000, 65_000, 200_000),
    "IV": (65_000, 35_000, 100_000),
}
TOTAL_BUDGET = 700_000
SKIP_DIRS = {"build", ".gradle", ".gradle-user-home", ".git", "generated", "vendor"}


def classify(path: Path) -> tuple[str, str, str] | None:
    """Returns (module, part, kind) where kind is production|test|build."""
    rel = path.relative_to(ROOT)
    parts = rel.parts
    if any(p in SKIP_DIRS for p in parts):
        return None
    if path.suffix == ".kts":
        for module in MODULE_PART:
            mod_parts = tuple(module.split("/"))
            if parts[: len(mod_parts)] == mod_parts:
                return module, "IV", "build"
        return "(root)", "IV", "build"
    if path.suffix != ".kt":
        return None
    for module, part in MODULE_PART.items():
        mod_parts = tuple(module.split("/"))
        if parts[: len(mod_parts)] == mod_parts:
            rest = parts[len(mod_parts):]
            kind = "test" if "test" in rest else "production"
            return module, part, kind
    return "(other)", "IV", "production"


def count_file(path: Path) -> tuple[int, int, int]:
    total = blank = comment = 0
    in_block = False
    for line in path.read_text(encoding="utf-8", errors="replace").splitlines():
        total += 1
        stripped = line.strip()
        if not stripped:
            blank += 1
        elif in_block:
            comment += 1
            if "*/" in stripped:
                in_block = False
        elif stripped.startswith("//"):
            comment += 1
        elif stripped.startswith("/*"):
            comment += 1
            if "*/" not in stripped[2:]:
                in_block = True
    return total, blank, comment


def main() -> int:
    if "--help" in sys.argv:
        print(__doc__)
        return 0
    # module -> [production, test, build, blank, comment]
    per_module: dict[str, list[int]] = {}
    per_part: dict[str, list[int]] = {p: [0, 0, 0] for p in BUDGET}
    for path in sorted(ROOT.rglob("*")):
        if not path.is_file() or path.suffix not in (".kt", ".kts"):
            continue
        info = classify(path)
        if info is None:
            continue
        module, part, kind = info
        total, blank, comment = count_file(path)
        row = per_module.setdefault(module, [0, 0, 0, 0, 0])
        idx = {"production": 0, "test": 1, "build": 2}[kind]
        row[idx] += total
        row[3] += blank
        row[4] += comment
        # Build-logic .kts counts toward Part IV production per section 0.2.
        per_part[part][0 if kind in ("production", "build") else 1] += total
        per_part[part][2] += total

    print("Ma3d line count (Kotlin physical lines; generated/vendored excluded)")
    print()
    print(f"{'Module':<24} {'Part':<5} {'Prod':>8} {'Test':>8} {'Build':>8} {'Total':>8} {'Blank':>7} {'Comment':>8}")
    print("-" * 84)
    grand = [0, 0, 0, 0, 0]
    for module in sorted(per_module):
        row = per_module[module]
        part = MODULE_PART.get(module, "IV")
        total = row[0] + row[1] + row[2]
        print(f"{module:<24} {part:<5} {row[0]:>8,} {row[1]:>8,} {row[2]:>8,} {total:>8,} {row[3]:>7,} {row[4]:>8,}")
        for i in range(5):
            grand[i] += row[i]
    grand_total = grand[0] + grand[1] + grand[2]
    print("-" * 84)
    print(f"{'TOTAL':<24} {'':<5} {grand[0]:>8,} {grand[1]:>8,} {grand[2]:>8,} {grand_total:>8,} {grand[3]:>7,} {grand[4]:>8,}")
    print()
    print("Master budget (Part IV section 0.1) vs actual")
    print(f"{'Part':<8} {'Budget prod':>12} {'Actual prod':>12} {'Budget test':>12} {'Actual test':>12} {'Budget total':>13} {'Actual total':>13}")
    print("-" * 88)
    for part in ("I", "II", "III", "IV"):
        bp, bt, btotal = BUDGET[part]
        ap, at, atotal = per_part[part]
        print(f"{part:<8} {bp:>12,} {ap:>12,} {bt:>12,} {at:>12,} {btotal:>13,} {atotal:>13,}")
    print(f"{'TOTAL':<8} {462_000:>12,} {sum(v[0] for v in per_part.values()):>12,} "
          f"{238_000:>12,} {sum(v[1] for v in per_part.values()):>12,} {700_000:>13,} {grand_total:>13,}")
    print()
    gap = TOTAL_BUDGET - grand_total
    print(f"Total envelope: {TOTAL_BUDGET:,} lines; actual {grand_total:,}; "
          f"gap {gap:,} ({grand_total / TOTAL_BUDGET:.1%} of envelope). "
          "The envelope is a scope plan, not a quota: no padding was added to close it.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
