#!/usr/bin/env python3
"""Prefetch Ma3d's pinned Gradle dependencies into a local Maven repository.

Why this exists: in the Phase 0 VM, Gradle's HTTP client cannot complete TLS
through the egress proxy (connection reset), while Python/curl can. This script
downloads the exact pinned artifacts (and their transitive POM dependencies)
from the official repositories (Maven Central + Gradle Plugin Portal) into
../local-maven, verifying SHA-256/SHA-1 checksums published beside each file
when available. tools/build.sh then resolves offline from that repository
when it exists. On a normal machine with direct network access this script is
unnecessary: Gradle resolves from Maven Central as usual.
"""
import hashlib
import os
import re
import sys
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path

REPOS = [
    "https://repo.maven.apache.org/maven2",
    "https://plugins.gradle.org/m2",
    "https://dl.google.com/dl/android/maven2",
]

ROOTS = [
    # Gradle Kotlin DSL plugin (build-logic) and Kotlin JVM plugin.
    ("org.gradle.kotlin.kotlin-dsl", "org.gradle.kotlin.kotlin-dsl.gradle.plugin", "5.2.0"),
    ("org.jetbrains.kotlin.jvm", "org.jetbrains.kotlin.jvm.gradle.plugin", "2.0.21"),
    ("org.jetbrains.kotlin", "kotlin-gradle-plugin", "2.0.21"),
    ("org.jetbrains.kotlin", "kotlin-stdlib", "2.0.21"),
    ("org.jetbrains.kotlin", "kotlin-test", "2.0.21"),
    ("org.jetbrains.kotlin", "kotlin-test-junit5", "2.0.21"),
    ("org.junit.jupiter", "junit-jupiter", "5.13.4"),
    ("org.junit.platform", "junit-platform-launcher", "1.13.4"),
    # Required by the Gradle Kotlin DSL plugin classpath (not in its POM deps).
    ("org.jetbrains.kotlin", "kotlin-reflect", "2.0.21"),
    ("org.jetbrains.kotlin", "kotlin-scripting-compiler-embeddable", "2.0.21"),
    ("org.jetbrains.kotlin", "kotlin-sam-with-receiver-compiler-plugin-embeddable", "2.0.21"),
    ("org.jetbrains.kotlin", "kotlin-assignment-compiler-plugin-embeddable", "2.0.21"),
    ("org.jetbrains.kotlin", "kotlin-build-tools-impl", "2.0.21"),
    ("org.jetbrains.kotlin", "kotlin-build-tools-impl", "2.2.10"),
    ("org.jetbrains.kotlin", "kotlin-daemon-embeddable", "2.2.10"),
    ("org.jetbrains.kotlin", "kotlin-scripting-compiler-embeddable", "2.2.10"),
    # Android Gradle Plugin (kmp-core androidTarget gate; plugin marker
    # is resolved even with apply false, AGP itself only when applied).
    ("com.android.library", "com.android.library.gradle.plugin", "8.5.2"),
    ("com.android.tools.build", "gradle", "8.5.2"),
    ("org.bouncycastle", "bcutil-jdk18on", "1.77"),
    ("org.jetbrains.kotlin", "kotlin-test-junit", "2.0.21"),
    ("org.junit.vintage", "junit-vintage-engine", "5.13.4"),
]

NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def fetch(url: str) -> bytes | None:
    # curl is used instead of urllib: in the Phase 0 VM, urllib gets
    # IncompleteRead on larger artifacts through the egress proxy, curl does not.
    result = subprocess.run(
        ["curl", "-fsSL", "--retry", "5", "--retry-delay", "2",
         "-A", "ma3d-prefetch/1.0", url],
        capture_output=True, timeout=300,
    )
    return result.stdout if result.returncode == 0 and result.stdout else None


class Prefetcher:
    def __init__(self, dest: Path):
        self.dest = dest
        self.done: set[tuple[str, str, str]] = set()
        self.failed: list[str] = []
        self.downloaded = 0

    def path_for(self, group: str, artifact: str, version: str, filename: str) -> Path:
        return self.dest / group.replace(".", "/") / artifact / version / filename

    def download(self, group: str, artifact: str, version: str, filename: str) -> bytes | None:
        target = self.path_for(group, artifact, version, filename)
        if target.exists() and target.stat().st_size > 0:
            return target.read_bytes()
        rel = f"{group.replace('.', '/')}/{artifact}/{version}/{filename}"
        for repo in REPOS:
            data = fetch(f"{repo}/{rel}")
            if data is None:
                continue
            self.verify(repo, rel, data)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(data)
            self.downloaded += 1
            return data
        return None

    def verify(self, repo: str, rel: str, data: bytes) -> None:
        for algo in ("sha256", "sha1"):
            raw = fetch(f"{repo}/{rel}.{algo}")
            if raw is None:
                continue
            expected = raw.decode(errors="ignore").split()[0].strip().lower()
            actual = hashlib.new(algo, data).hexdigest()
            if expected != actual:
                raise SystemExit(f"Checksum mismatch ({algo}) for {rel}: {expected} != {actual}")
            return

    def resolve(self, group: str, artifact: str, version: str) -> None:
        key = (group, artifact, version)
        if key in self.done:
            return
        self.done.add(key)
        pom_name = f"{artifact}-{version}.pom"
        pom = self.download(group, artifact, version, pom_name)
        if pom is None:
            self.failed.append(f"{group}:{artifact}:{version} (pom)")
            return
        # Gradle .module metadata is deliberately not prefetched: POM-only
        # resolution keeps the offline repository predictable (variants in
        # .module files can reference classifier artifacts this resolver
        # does not model). Gradle falls back to the POM when .module is absent.
        deps, packaging = self.parse_pom(pom, group, artifact, version)
        if packaging != "pom":
            jar = self.download(group, artifact, version, f"{artifact}-{version}.jar")
            if jar is None:
                # Some artifacts ship only metadata; record but keep going.
                self.failed.append(f"{group}:{artifact}:{version} (jar)")
        for dep in deps:
            self.resolve(*dep)

    def parse_pom(self, pom: bytes, group: str, artifact: str, version: str):
        try:
            root = ET.fromstring(pom)
        except ET.ParseError:
            return [], "jar"

        def text(elem, path):
            node = elem.find(path, NS)
            return node.text.strip() if node is not None and node.text else None

        props = {
            "project.groupId": group,
            "project.artifactId": artifact,
            "project.version": version,
            "pom.groupId": group,
            "pom.version": version,
        }
        parent = root.find("m:parent", NS)
        managed: dict[tuple[str, str], str] = {}
        if parent is not None:
            pg, pa, pv = text(parent, "m:groupId"), text(parent, "m:artifactId"), text(parent, "m:version")
            if pg and pa and pv:
                parent_pom = self.download(pg, pa, pv, f"{pa}-{pv}.pom")
                self.done.add((pg, pa, pv))
                if parent_pom is not None:
                    parent_deps, _ = self.parse_pom(parent_pom, pg, pa, pv)
                    # Parent properties/managed versions are re-read below via a
                    # shallow merge: store them on the instance keyed by child.
                    managed.update(getattr(self, "_last_managed", {}))
                    props.update(getattr(self, "_last_props", {}))
        props_node = root.find("m:properties", NS)
        if props_node is not None:
            for child in props_node:
                tag = child.tag.split("}")[-1]
                if child.text:
                    props[tag] = child.text.strip()

        def subst(value: str | None) -> str | None:
            if value is None:
                return None
            for _ in range(5):
                new = re.sub(r"\$\{([^}]+)\}", lambda m: props.get(m.group(1), m.group(0)), value)
                if new == value:
                    break
                value = new
            return value

        dm = root.find("m:dependencyManagement/m:dependencies", NS)
        if dm is not None:
            for dep in dm.findall("m:dependency", NS):
                dg, da = subst(text(dep, "m:groupId")), subst(text(dep, "m:artifactId"))
                dv, scope, dtype = subst(text(dep, "m:version")), text(dep, "m:scope"), text(dep, "m:type")
                if scope == "import" and dtype == "pom" and dg and da and dv:
                    bom = self.download(dg, da, dv, f"{da}-{dv}.pom")
                    self.done.add((dg, da, dv))
                    if bom is not None:
                        self.parse_pom(bom, dg, da, dv)
                        managed.update(getattr(self, "_last_managed", {}))
                elif dg and da and dv:
                    managed[(dg, da)] = dv
        self._last_managed = managed
        self._last_props = props

        packaging = text(root, "m:packaging") or "jar"
        deps = []
        deps_node = root.find("m:dependencies", NS)
        if deps_node is not None:
            for dep in deps_node.findall("m:dependency", NS):
                scope = text(dep, "m:scope") or "compile"
                if scope in ("test", "provided", "system"):
                    continue
                dg, da = subst(text(dep, "m:groupId")), subst(text(dep, "m:artifactId"))
                dv = subst(text(dep, "m:version")) or managed.get((dg, da))
                if dg and da and dv and "${" not in dv:
                    # Strip version ranges to their lower bound when simple.
                    dv = dv.strip("[]()").split(",")[0].strip()
                    deps.append((dg, da, dv))
        return deps, packaging


def main() -> int:
    if "--help" in sys.argv:
        print(__doc__)
        return 0
    dest = Path(os.environ.get("MA3D_LOCAL_MAVEN", Path(__file__).resolve().parents[2] / "local-maven"))
    dest.mkdir(parents=True, exist_ok=True)
    prefetcher = Prefetcher(dest)
    for root in ROOTS:
        print(f"resolving {root[0]}:{root[1]}:{root[2]}")
        prefetcher.resolve(*root)
    print(f"downloaded {prefetcher.downloaded} files into {dest}")
    print(f"resolved {len(prefetcher.done)} modules")
    if prefetcher.failed:
        print("missing (recorded, build will tell if any matter):")
        for item in prefetcher.failed:
            print(f"  - {item}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
