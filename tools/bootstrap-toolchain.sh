#!/usr/bin/env bash
# Installs the pinned JDK 21 + Gradle toolchain user-level under ../toolchains
# (never system-wide), verifying official SHA-256 checksums. Idempotent:
# existing verified installs are reused.
set -euo pipefail

if [[ "${1:-}" == "--help" ]]; then
    echo "Usage: tools/bootstrap-toolchain.sh"
    echo "Downloads pinned Temurin JDK 21.0.13.1+2 and Gradle 8.14.3 into ../toolchains."
    exit 0
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TOOLCHAINS="$(cd "$ROOT/.." && pwd)/toolchains"
DOWNLOADS="$TOOLCHAINS/downloads"
mkdir -p "$DOWNLOADS"

JDK_FILE="OpenJDK21U-jdk_x64_linux_hotspot_21.0.13.1_2.tar.gz"
JDK_URL="https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13.1%2B2/$JDK_FILE"
JDK_SHA256="bb8a93f9ae6e7a693b2b721e85dbeff26ae1a77447985a8d7afcdd9c7cf6222"
GRADLE_FILE="gradle-8.14.3-bin.zip"
GRADLE_URL="https://services.gradle.org/distributions/$GRADLE_FILE"
GRADLE_SHA256="bd71102213493060956ec229d946beee57158dbd89d0e62b91bca0fa2c5f3531"

verify_sha256() {
    local file="$1" expected="$2"
    python3 - "$file" "$expected" << 'PY'
import hashlib, pathlib, sys
data = pathlib.Path(sys.argv[1]).read_bytes()
actual = hashlib.sha256(data).hexdigest()
if actual != sys.argv[2]:
    raise SystemExit(f"SHA-256 mismatch for {sys.argv[1]}: {actual} != {sys.argv[2]}")
print(f"sha256 ok: {sys.argv[1]}")
PY
}

if [[ ! -x "$TOOLCHAINS/jdk-21/bin/java" ]]; then
    if [[ ! -f "$DOWNLOADS/$JDK_FILE" ]]; then
        echo "Downloading Temurin JDK 21.0.13.1+2 ..."
        curl -fL --retry 3 -o "$DOWNLOADS/$JDK_FILE" "$JDK_URL"
    fi
    verify_sha256 "$DOWNLOADS/$JDK_FILE" "$JDK_SHA256"
    mkdir -p "$TOOLCHAINS/jdk-21.0.13.1"
    tar -xzf "$DOWNLOADS/$JDK_FILE" -C "$TOOLCHAINS/jdk-21.0.13.1" --strip-components=1
    ln -sfn jdk-21.0.13.1 "$TOOLCHAINS/jdk-21"
fi

if [[ ! -x "$TOOLCHAINS/gradle/bin/gradle" ]]; then
    if [[ ! -f "$DOWNLOADS/$GRADLE_FILE" ]]; then
        echo "Downloading Gradle 8.14.3 ..."
        curl -fL --retry 3 -o "$DOWNLOADS/$GRADLE_FILE" "$GRADLE_URL"
    fi
    verify_sha256 "$DOWNLOADS/$GRADLE_FILE" "$GRADLE_SHA256"
    unzip -q -o "$DOWNLOADS/$GRADLE_FILE" -d "$TOOLCHAINS"
    ln -sfn gradle-8.14.3 "$TOOLCHAINS/gradle"
fi

# Seed the Gradle wrapper distribution cache from the verified zip, so
# ./gradlew works offline in environments where Java cannot download it.
# The hash directory is MD5(distributionUrl) in base 36, per Gradle wrapper.
if [[ -f "$ROOT/gradle/wrapper/gradle-wrapper.properties" && -f "$DOWNLOADS/$GRADLE_FILE" ]]; then
    GRADLE_USER_HOME="${GRADLE_USER_HOME:-$(cd "$ROOT/.." && pwd)/caches/gradle}"
    export GRADLE_USER_HOME
    python3 - "$ROOT" "$GRADLE_USER_HOME" "$DOWNLOADS/$GRADLE_FILE" << 'PYEOF'
import hashlib, pathlib, shutil, sys
root, gradle_home, zip_path = map(pathlib.Path, sys.argv[1:4])
props = (root / "gradle/wrapper/gradle-wrapper.properties").read_text()
url = next(line.split("=", 1)[1].replace("\\:", ":").strip()
           for line in props.splitlines() if line.startswith("distributionUrl="))
digest = hashlib.md5(url.encode()).digest()
value = int.from_bytes(digest, "big")
digits = "0123456789abcdefghijklmnopqrstuvwxyz"
encoded = ""
while value:
    value, rem = divmod(value, 36)
    encoded = digits[rem] + encoded
dist_dir = gradle_home / "wrapper/dists/gradle-8.14.3-bin" / (encoded or "0")
dist_dir.mkdir(parents=True, exist_ok=True)
target = dist_dir / "gradle-8.14.3-bin.zip"
if not (dist_dir / "gradle-8.14.3-bin.zip.ok").exists():
    shutil.copyfile(zip_path, target)
    for stale in dist_dir.glob("*.part"):
        stale.unlink()
    print(f"seeded wrapper distribution cache: {target}")
PYEOF
fi

export JAVA_HOME="$TOOLCHAINS/jdk-21"
"$JAVA_HOME/bin/java" -version
"$TOOLCHAINS/gradle/bin/gradle" --version | head -n 5
echo "Toolchain ready under $TOOLCHAINS"
