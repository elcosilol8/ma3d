#!/usr/bin/env python3
"""Build a Ma3d delivery zip per mega-prompt section 7.

Usage: tools/make-delivery.py <name> <base-commit> [output-dir]

Collects files added/modified since <base-commit> (working tree included),
writes README.md, PROMPT.md, MANIFEST.sha256, files/ at repo-relative paths
and evidence/ placeholders the integrator fills with verification output.
Deletions are listed in the README; a zip cannot carry a deletion.
"""
import hashlib
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def git(*args: str) -> str:
    return subprocess.run(
        ["git", "-C", str(ROOT), *args],
        capture_output=True, text=True, check=True,
    ).stdout


def main() -> int:
    if len(sys.argv) < 3 or "--help" in sys.argv:
        print(__doc__)
        return 0 if "--help" in sys.argv else 2
    name, base = sys.argv[1], sys.argv[2]
    out_dir = Path(sys.argv[3]) if len(sys.argv) > 3 else ROOT.parent / "ma3d-deliveries"
    out_dir.mkdir(parents=True, exist_ok=True)

    changed = git("diff", "--name-status", base).splitlines()
    untracked = git("ls-files", "--others", "--exclude-standard").splitlines()
    entries = []
    deletions = []
    for line in changed:
        status, _, path = line.partition("\t")
        if status.startswith("D"):
            deletions.append(path)
        elif path:
            entries.append((status, path))
    for path in untracked:
        if "/build/" not in path and not path.startswith("build/"):
            entries.append(("A", path))
    entries = sorted(set(entries), key=lambda e: e[1])

    zip_path = out_dir / f"ma3d-{name}.zip"
    manifest_lines = []
    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as archive:
        for status, path in entries:
            source = ROOT / path
            if not source.is_file():
                continue
            data = source.read_bytes()
            archive.writestr(f"files/{path}", data)
            digest = hashlib.sha256(data).hexdigest()
            manifest_lines.append(f"{digest}  files/{path}")
        readme = [
            f"# Ma3d delivery: {name}",
            "",
            f"Base commit: {base}",
            f"Files: {len(manifest_lines)} added/modified, {len(deletions)} deleted",
            "",
            "## Files",
            "",
        ]
        readme += [f"- {status} `{path}`" for status, path in entries]
        if deletions:
            readme += ["", "## Deletions (apply manually)", ""]
            readme += [f"- `{path}`" for path in deletions]
        readme += [
            "",
            "## Verification",
            "",
            "See evidence/ for test, count and benchmark output quoted by the",
            "integrator. Known limits are in docs/honest-limits.md inside files/.",
            "",
        ]
        prompt = [
            f"# Apply Ma3d delivery {name}",
            "",
            f"Start from a clean checkout at {base}. Copy every file under",
            "files/ to its repo-relative destination, apply the deletions",
            "listed in README.md, then run:",
            "",
            "```bash",
            "./tools/ci-local.sh",
            "```",
            "",
            "Accept only if the full suite is green and the sample state hash",
            "matches the evidence bundle. Do not weaken tests or goldens to",
            "make it pass.",
            "",
        ]
        archive.writestr("README.md", "\n".join(readme))
        archive.writestr("PROMPT.md", "\n".join(prompt))
        archive.writestr("MANIFEST.sha256", "\n".join(manifest_lines) + "\n")
        archive.writestr("evidence/.gitkeep", "")
    print(f"wrote {zip_path} ({len(manifest_lines)} files, {len(deletions)} deletions)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
