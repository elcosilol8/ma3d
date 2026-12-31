#!/usr/bin/env bash
# Local equivalent of CI stages 1-3 (lint/format, compile, unit tests)
# plus the deterministic sample check and the line-count report.
set -euo pipefail
if [[ "${1:-}" == "--help" ]]; then
    echo "Usage: tools/ci-local.sh"
    echo "Stage 1 style, stage 2 compile, stage 3 tests, sample hash x2, line count."
    exit 0
fi
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
echo "== Stage 1: style check =="
python3 "$ROOT/tools/style-check.py"
echo "== Stage 1b: ktlint + detekt =="
"$ROOT/tools/quality.sh"
echo "== Stage 2: compile =="
"$ROOT/tools/build.sh"
echo "== Stage 3: tests =="
"$ROOT/tools/test.sh"
echo "== Sample determinism (two runs, same seed) =="
OUT1="$("$ROOT/tools/run-sample.sh" --seed 42 --ticks 600 | grep '^stateHash=')"
OUT2="$("$ROOT/tools/run-sample.sh" --seed 42 --ticks 600 | grep '^stateHash=')"
echo "run1 $OUT1"
echo "run2 $OUT2"
if [[ "$OUT1" != "$OUT2" ]]; then
    echo "FAIL: sample hash differs between runs" >&2
    exit 1
fi
echo "== Line count =="
python3 "$ROOT/tools/count-lines.py"
echo "CI local: all stages passed"
