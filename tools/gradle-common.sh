# Shared environment for Ma3d build scripts. Sourced, not executed directly.
# Resolves JAVA_HOME / Gradle / caches under the workspace when available and
# adds the offline local-Maven init script when ../local-maven exists.
ma3d_setup_env() {
    ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
    local parent
    parent="$(cd "$ROOT/.." && pwd)"

    if [[ -z "${JAVA_HOME:-}" && -x "$parent/toolchains/jdk-21/bin/java" ]]; then
        export JAVA_HOME="$parent/toolchains/jdk-21"
    fi
    if [[ -z "${JAVA_HOME:-}" ]] || { [[ ! -x "$JAVA_HOME/bin/java" ]] && [[ ! -x "$JAVA_HOME/bin/java.exe" ]]; }; then
        "$ROOT/tools/bootstrap-toolchain.sh"
        export JAVA_HOME="$parent/toolchains/jdk-21"
    fi
    export PATH="$JAVA_HOME/bin:$PATH"

    if [[ -z "${GRADLE_USER_HOME:-}" ]]; then
        if [[ -w "$parent" ]]; then
            export GRADLE_USER_HOME="$parent/caches/gradle"
        else
            export GRADLE_USER_HOME="$ROOT/.gradle-user-home"
        fi
    fi
    mkdir -p "$GRADLE_USER_HOME"
    export GRADLE_OPTS="${GRADLE_OPTS:-} -Djava.net.preferIPv4Stack=true"

    if [[ -x "$ROOT/gradlew" ]]; then
        GRADLE_CMD=("$ROOT/gradlew")
    elif [[ -x "$parent/toolchains/gradle/bin/gradle" ]]; then
        GRADLE_CMD=("$parent/toolchains/gradle/bin/gradle")
    else
        "$ROOT/tools/bootstrap-toolchain.sh"
        GRADLE_CMD=("$parent/toolchains/gradle/bin/gradle")
    fi

    GRADLE_ARGS=(--no-daemon --console=plain)
    if [[ -d "$parent/local-maven" ]]; then
        # Offline environment: make sure the wrapper distribution is seeded
        # from the verified zip before gradlew tries to download it.
        "$ROOT/tools/bootstrap-toolchain.sh" > /dev/null 2>&1
        export MA3D_LOCAL_MAVEN="$parent/local-maven"
        GRADLE_ARGS+=(--offline -I "$ROOT/tools/local-maven.init.gradle")
    fi
    cd "$ROOT"
}
