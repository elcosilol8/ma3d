# build-logic

Convention plugins for every Ma3d module, included from the root build via
`includeBuild("build-logic")` in `settings.gradle.kts`. This build reads the
same version catalog as the main build (`../gradle/libs.versions.toml`), so
plugin and library versions are pinned in exactly one place.

## Plugins

| Plugin id | State | What it does |
|---|---|---|
| `dev.ma3d.build.jvm-library` | Applied by all modules | `java-library` + Kotlin JVM, JDK 21 toolchain, explicit API, warnings as errors, JUnit Platform test config |
| `dev.ma3d.build.quality` | Prepared, not applied yet | Registers `ktlintCheck`, `detektCheck` and `qualityCheck` Exec tasks over the pinned user-level binaries; skips when a binary is absent, mirroring `tools/quality.sh` |
| `dev.ma3d.build.maven-publish` | Prepared, not applied yet | Maven publishing for runtime modules (ADR-0012): `dev.ma3d:*` coordinates, POM, sources/javadoc jars, conditional GPG signing and GitHub Packages / Sonatype repositories from environment credentials only; core Gradle plugins only, see `../docs/distribution.md` |

## Adding a convention

1. Add `src/main/kotlin/dev.ma3d.build.<name>.gradle.kts`.
2. Read versions from `libs.versions.toml`; never hard-code a version here.
3. Apply it from the modules that need it, or leave it prepared and say so
   in the table above and in the plugin file header.
4. Verify with `./tools/build.sh` (style check + assemble) before committing.

## Related files

- `../gradle/libs.versions.toml` — every external library/plugin/tool version.
- `../mise.toml` — prepared toolchain pins and task shortcuts for mise users.
- `../.github/workflows/ci.yml` — prepared remote CI, mirrors `tools/ci-local.sh`.
