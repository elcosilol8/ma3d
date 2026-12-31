#!/usr/bin/env bash
# Runs the headless hello-engine sample (deterministic; prints state hash).
set -euo pipefail
if [[ "${1:-}" == "--help" ]]; then
    echo "Usage: tools/run-sample.sh [--seed N] [--ticks N]"
    exit 0
fi
# shellcheck source=tools/gradle-common.sh
source "$(dirname "${BASH_SOURCE[0]}")/gradle-common.sh"
ma3d_setup_env
if [[ $# -gt 0 ]]; then
    "${GRADLE_CMD[@]}" "${GRADLE_ARGS[@]}" :samples:hello-engine:run --args="$*"
else
    "${GRADLE_CMD[@]}" "${GRADLE_ARGS[@]}" :samples:hello-engine:run
fi
