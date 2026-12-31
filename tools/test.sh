#!/usr/bin/env bash
# One-command test: runs every module's unit/contract tests.
set -euo pipefail
if [[ "${1:-}" == "--help" ]]; then
    echo "Usage: tools/test.sh [extra gradle args]"
    echo "Runs all Ma3d unit and contract tests."
    exit 0
fi
# shellcheck source=tools/gradle-common.sh
source "$(dirname "${BASH_SOURCE[0]}")/gradle-common.sh"
ma3d_setup_env
"${GRADLE_CMD[@]}" "${GRADLE_ARGS[@]}" test "$@"
