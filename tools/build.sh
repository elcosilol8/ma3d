#!/usr/bin/env bash
# One-command build: style check + compile/assemble every module.
set -euo pipefail
if [[ "${1:-}" == "--help" ]]; then
    echo "Usage: tools/build.sh [extra gradle args]"
    echo "Runs the style check and assembles all Ma3d modules."
    exit 0
fi
# shellcheck source=tools/gradle-common.sh
source "$(dirname "${BASH_SOURCE[0]}")/gradle-common.sh"
ma3d_setup_env
"${GRADLE_CMD[@]}" "${GRADLE_ARGS[@]}" styleCheck assemble "$@"
