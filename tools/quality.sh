#!/usr/bin/env bash
# Stage 1b: ktlint + detekt quality gate (binaries user-level, see ma3d-state/reports/tools.md)
set -euo pipefail
if [[ "${1:-}" == "--help" ]]; then
    echo "Usage: tools/quality.sh [--format]"
    echo "Runs ktlint (check, or format with --format) and detekt over all Kotlin sources."
    exit 0
fi
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
KTLINT="${KTLINT:-$HOME/.local/bin/ktlint}"
DETEKT="${DETEKT:-$HOME/.local/bin/detekt}"
if [[ ! -x "$KTLINT" || ! -x "$DETEKT" ]]; then
    echo "quality: ktlint/detekt binaries not found under ~/.local/bin; skipping stage" >&2
    exit 0
fi
if [[ "${1:-}" == "--format" ]]; then
    "$KTLINT" --format --editorconfig=.editorconfig "**/src/**/*.kt" "*.kts" "**/*.kts" || true
fi
echo "-- ktlint --"
"$KTLINT" --editorconfig=.editorconfig "**/src/**/*.kt"
echo "-- detekt --"
"$DETEKT" --input . --config detekt.yml --excludes "**/build/**,**/tools/**" --baseline detekt-baseline.xml --report txt:build/reports/detekt.txt
echo "quality: ok"
