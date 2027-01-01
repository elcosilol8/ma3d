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
| `dev.ma3d` | Game projects (not this repo's modules) | Binary plugin for Ma3d games: `ma3d { ... }` extension seeded from `ma3d.rot`, tasks `ma3dCheck`/`ma3dCook`/`ma3dBuild`/`ma3dRun`/`ma3dExport`/`ma3dFmt`/`ma3dTest`/`ma3dDoctor`/`ma3dInfo`/`ma3dLock`/`ma3dMigrate`/`ma3dClean` wired into `check`/`assemble`, shelling out to the Ma3d Toolchain binary. Not published to the Plugin Portal/Maven yet (no domain); composite build or local jar. See `docs/adr/0042` |
| `dev.ma3d.build.maven-publish` | Prepared, not applied yet | Maven publishing for runtime modules (ADR-0012): `dev.ma3d:*` coordinates, POM, sources/javadoc jars, conditional GPG signing and GitHub Packages / Sonatype repositories from environment credentials only; core Gradle plugins only, see `../docs/distribution.md` |

## Using dev.ma3d in a game project

```kotlin
// settings.gradle.kts
pluginManagement {
    includeBuild("../ma3d/build-logic") // until the plugin is published
}

// build.gradle.kts
plugins { id("dev.ma3d") }

ma3d {
    strict.set(true)
    run { frames.set(600) }
    export {
        target.set("windows")
        profile.set("release")
    }
}
```

`gradle build` then validates, cooks and packages the game
(`check` -> `ma3dCheck`, `assemble` -> `ma3dBuild`, both with
up-to-date checking over `ma3d.rot`, `scripts/`, `assets/`,
`tests/`). The toolchain binary is `ma3d` on PATH, `$MA3D_TOOLCHAIN`,
or `ma3d.toolchainCommand`. Defaults (name, entry, build output,
profiles) come from the project's `ma3d.rot`; extension values win.
Tests: `./gradlew -p build-logic test` (ProjectBuilder unit tests +
TestKit functional tests against a fake toolchain).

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
