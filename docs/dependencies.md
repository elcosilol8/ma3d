# Dependencies

Every external dependency is pinned in `gradle/libs.versions.toml` (single
source of versions) or in `tools/bootstrap-toolchain.sh` (toolchain).
No GPL or unlicensed code is used. No third-party source is vendored.

## Toolchain (downloaded user-level, checksum-verified)

| Tool | Version | License | Source | SHA-256 |
|---|---|---|---|---|
| Eclipse Temurin JDK | 21.0.13.1+2 LTS | GPL-2.0 with Classpath Exception (OpenJDK) | github.com/adoptium/temurin21-binaries | `bb8a93f9ae6e7a693b2b721e85dbeff26ae1a77447985a8d7afcdd9c7cf6222` |
| Gradle | 8.14.3 | Apache-2.0 | services.gradle.org | `bd71102213493060956ec229d946beee57158dbd89d0e62b91bca0fa2c5f3531` |

The JDK is a build/runtime tool, not linked into Ma3d's own code.

## Build and test dependencies (Maven Central / Gradle Plugin Portal)

| Dependency | Version | License | Why |
|---|---|---|---|
| Kotlin Gradle plugin (`org.jetbrains.kotlin.jvm`) | 2.0.21 | Apache-2.0 | Compiles all modules; version pinned in the catalog. |
| Kotlin standard library | 2.0.21 | Apache-2.0 | Runtime for every module. |
| kotlin-test | 2.0.21 | Apache-2.0 | Test assertions, one assertion library only. |
| JUnit Jupiter | 5.13.4 | EPL-2.0 | JVM test runner (JUnit Platform). |
| JUnit Platform Launcher | 1.13.4 | EPL-2.0 | Test runtime launcher required by Gradle. |
| Gradle Kotlin DSL plugin | 5.2.0 (bundled with Gradle 8.14.3) | Apache-2.0 | `build-logic` convention plugin authoring. |

Transitive dependencies of the above (for example the Kotlin compiler
embeddable, JUnit Platform engine/commons, OpenTest4J, ApiGuardian) are
resolved by Gradle from the same official repositories at the versions the
pinned artifacts declare. In the Phase 0 VM they were prefetched into
`../local-maven` by `tools/prefetch-deps.py`, which verifies the published
SHA-256/SHA-1 checksum of every file it downloads.

## Deliberately not adopted yet

Libraries-first remains the rule, but Phase 0 contracts are small enough that
no engine library (LWJGL, JOML, Compose, coroutines, serialization) is
justified yet. Each adoption in Phase 1+ needs its own ADR with license and
KMP-target verification recorded here.

Kotlin is pinned to 2.0.21, the version embedded in Gradle 8.14.3:
Kotlin Gradle plugin 2.2.10 fails precompiled-script-plugin accessor
generation on Gradle 8.14.3 (`StartParameterInternal.getIsolatedProjects`
missing). Revisit when Gradle is upgraded; record the pair together.
