# Distribution: Maven runtime, toolchain/Studio, game export

Decision record: `docs/adr/0012-distribution-maven-runtime.md`.
Convention plugin: `dev.ma3d.build.maven-publish` in `build-logic/`
(prepared, not applied to any module yet).

> **Status: do not publish yet.** Emanuel decided on 2026-12-31 that Ma3d
> is **not** published to Maven -- neither Maven Central nor GitHub
> Packages -- until he buys the `ma3d.dev` domain and can claim the
> `dev.ma3d` namespace. This infrastructure is prepared and verified
> **locally only** (`publishToMavenLocal`, local staging/bundle); no
> remote publication has been executed. Until then, dependencies on Ma3d
> modules are added manually/locally (project dependencies in this repo,
> or artifacts from a local Maven repository). Remote repositories are
> not even registered unless `ma3d.publishing.remoteEnabled=true` is set
> explicitly, which happens only after the domain/namespace exists.

Ma3d ships in three different shapes, and they must not be confused:

| Shape | What it is | Channel |
|---|---|---|
| **Runtime** | The engine libraries a game runs on (Kotlin/JVM today) | Maven artifacts, `dev.ma3d:*` |
| **Toolchain + Studio** | The `ma3d` CLI (`cli/`) and the editor (`editor/`, `editor-gui/`) a developer runs | Packaged app/distribution (`installDist`, `distZip`), **not** Maven runtime artifacts |
| **Game export** | One exported game | Runtime + Rotlang bytecode + cooked assets + platform natives (below) |

## Which modules are runtime

Publishable to Maven (apply the convention to these, in this order of
dependency): `math`, `ecs`, `assets`, `rotlang`, `i18n`, `a11y`,
`telemetry`, `platform-android`, `core`, `physics`, `audio`, `animation`,
`gameplay`, `render`, `content`, `net`, `rotlang-vm`, `rotlang-stdlib`,
`render-pbr`, `platform-jvm`, `gpu-lwjgl`.

Not published as runtime: `cli` (toolchain), `editor` and `editor-gui`
(Studio), `bench`, `testkit`, everything under `samples/`, and
`android-app` (an app, not a library).

Two special cases:

- `kmp-core` does not use `dev.ma3d.build.jvm-library`; when its extra
  targets are enabled, the Kotlin Multiplatform plugin creates its own
  publications. The JVM convention below does not cover it; KMP publishing
  is a follow-up once js/wasm/native targets are proven in CI.
- `gpu-lwjgl` depends on LWJGL natives as `runtimeOnly` classifier jars
  selected per OS/arch at build time. Those classifiers do not travel in
  its POM, so a consumer (or the game export) must add the natives for the
  target platform explicitly. Publishing it as-is is fine; documenting the
  native selection for consumers is part of the export work.

## Coordinates and POM

- Coordinates: `dev.ma3d:<module>:<version>`, e.g. `dev.ma3d:core`.
  The version is the module version (`0.1.0-phase0` today, from the
  jvm-library convention) unless overridden with `-Pma3d.version=...` or
  `MA3D_VERSION`. A real release needs a real version first; `-SNAPSHOT`
  versions go to the snapshot repository, never to a Central release.
- The POM carries name (`Ma3d <module>`), description (module
  `description` if set, otherwise the convention's per-module default),
  project URL, organization, a generic `ma3d` developer entry, and SCM
  pointing at `github.com/elcosilol8/ma3d`.
- Sources jar and javadoc jar are attached (`withSourcesJar()` /
  `withJavadocJar()`). Modules are Kotlin-only today, so the javadoc jar
  is currently near-empty; real API documentation needs Dokka, which is a
  new plugin dependency the integrator must pin in the version catalog
  first. It is not smuggled in by this convention.
- Only Gradle core plugins are used (`maven-publish`, `signing`,
  `java-library`). Applying the convention resolves nothing new and keeps
  the offline local build working; publishing happens only when a
  `publish*` task is run explicitly.

### Open decisions before any public release

These are Emanuel's to make; the convention deliberately does not invent
them, and `verifyCentralPublishReady` fails until they exist:

1. **License.** Decided: Apache-2.0 for everything (engine, Rotlang,
   Studio, toolchain), so the POM carries it by default (overridable via
   `-Pma3d.publishing.licenseName/-Url` or `MA3D_LICENSE_NAME/-URL`).
   `LICENSE` and `NOTICE` are at the repo root.
2. **Developer email.** Central requires a developer email in the POM.
   None is invented here; supply it via `MA3D_DEVELOPER_EMAIL` (or
   `-Pma3d.publishing.developerEmail`) at publish time.
3. **Domain/namespace (the current blocker).** Emanuel will buy the
   `ma3d.dev` domain and claim the `dev.ma3d` namespace (Central verifies
   ownership via a DNS TXT record) before any publication; until then
   nothing is published anywhere and dependencies stay manual/local.

## Applying the convention to a runtime module

```kotlin
plugins {
    id("dev.ma3d.build.jvm-library")
    id("dev.ma3d.build.maven-publish")
}
```

Order matters: `jvm-library` sets group/version first, then the
publishing convention reads them. Optionally set `description` in the
module to override the default POM description. That is the whole
integration; no repository or credential configuration lives in modules.

Useful tasks per module:

```bash
./gradlew :math:verifyPublishingConfig   # effective config, no secret values
./gradlew :math:publishToMavenLocal      # local ~/.m2, unsigned without a key
./gradlew :math:centralBundle            # staging layout + Central bundle zip
./gradlew :math:verifyCentralPublishReady
```

## Repositories and credentials

Remote repositories are registered **only when remote publishing is
explicitly opted into** (`-Pma3d.publishing.remoteEnabled=true` or
`MA3D_PUBLISHING_REMOTE_ENABLED=true` -- not before the `ma3d.dev`
domain/namespace exists, per the status note above) **and** their
credentials are in the environment, so normal builds do not even create
the remote publish tasks and cannot publish by accident. Secrets come from CI secrets / the
secure credential flow into environment variables; never from the repo,
never from chat, never as command-line arguments.

| Repository | When registered | Credentials (environment) |
|---|---|---|
| `centralStaging` (file, `build/staging-deploy`) | Always | none; local Maven layout for the Central bundle |
| `gitHubPackages` (`maven.pkg.github.com/elcosilol8/ma3d`) | remote opt-in **and** `GITHUB_TOKEN` present | `GITHUB_TOKEN` (or `MA3D_GITHUB_TOKEN`); username `GITHUB_ACTOR` / `MA3D_GITHUB_USERNAME` |
| `mavenCentralSnapshots` (`central.sonatype.com/repository/maven-snapshots/`) | remote opt-in **and** Sonatype credentials present | `SONATYPE_USERNAME` + `SONATYPE_PASSWORD` (or `MA3D_SONATYPE_*`) |
| `centralRemote` (explicit staging URL) | remote opt-in, Sonatype credentials **and** `MA3D_CENTRAL_STAGING_URL` set | same Sonatype pair |

GPG signing is likewise conditional: with `SIGNING_KEY` (ASCII-armored
in-memory key) + `SIGNING_PASSWORD` in the environment (optional
`SIGNING_KEY_ID`; `MA3D_SIGNING_*` spellings and the
`signingInMemoryKey*` Gradle properties injected via
`ORG_GRADLE_PROJECT_*` also work), every publication is signed. Without a
key, local and staging publishes are unsigned and no signing task runs.

### GitHub Packages (prepared, not in use)

GitHub Packages was the prior channel in ADR-0012, but Emanuel's later
decision overrides it: no GitHub Packages publication either until the
`ma3d.dev` domain/namespace exists. The repository stays prepared behind
the remote opt-in; once that decision changes, a token with
`write:packages` (in CI, the workflow `GITHUB_TOKEN`) enables:

```bash
MA3D_PUBLISHING_REMOTE_ENABLED=true GITHUB_TOKEN=... \
  ./gradlew :math:publishMavenJavaPublicationToGitHubPackagesRepository
```

Note GitHub Packages versions are immutable and it is not a SNAPSHOT
repository in practice: publish real versions there, and expect consumers
to need a token even to read.

### Maven Central flow

Central releases no longer go through the legacy OSSRH staging deploy;
they are uploaded as a signed bundle to the Central Portal. Prepared flow:

1. Emanuel buys the `ma3d.dev` domain, claims the `dev.ma3d` namespace,
   provides Sonatype credentials through the secure credential flow, and
   the remaining open decision above (developer email) is settled. Only
   then is `ma3d.publishing.remoteEnabled=true` set. The public key of the signing key is
   published to a keyserver.
2. CI (never a laptop with repo-stored secrets) injects
   `SONATYPE_USERNAME`, `SONATYPE_PASSWORD`, `SIGNING_KEY`,
   `SIGNING_PASSWORD`, `MA3D_LICENSE_NAME/-URL` and
   `MA3D_DEVELOPER_EMAIL` as secrets/environment.
3. `./gradlew <module>:verifyCentralPublishReady` gates the release: it
   fails listing anything missing, including a `-SNAPSHOT` version.
4. `./gradlew <module>:centralBundle` publishes into
   `build/staging-deploy` (signed, with sources/javadoc jars and Gradle
   module metadata) and zips it as
   `build/distributions/ma3d-<module>-<version>-central-bundle.zip`
   without `maven-metadata.xml`.
5. The bundle is uploaded to the Central Portal Publisher API
   (`central.sonatype.com/api/v1/publisher/upload`, bearer token derived
   from the Sonatype credentials), validated, and released from the
   Portal. Aggregating all runtime modules into a single bundle and the
   upload step itself belong in the CI publish job (root build / workflow),
   which is integrator work outside `build-logic/`.
6. `-SNAPSHOT` versions instead publish directly:
   `./gradlew :math:publishMavenJavaPublicationToMavenCentralSnapshotsRepository`
   with `-Pma3d.version=<next>-SNAPSHOT`.

If a legacy staging endpoint is ever mandated, set
`MA3D_CENTRAL_STAGING_URL` and the `centralRemote` repository appears,
gated by `verifyCentralPublishReady`.

## Game export contents

An exported game packages exactly (ADR-0012):

- the **runtime** artifacts above (from Maven or the local build),
- the game's **Rotlang bytecode** (compiled, not sources),
- **cooked assets** (the deterministic cook output, e.g. the CLI cook
  manifest and cooked payloads),
- **platform natives** for the target OS/arch (e.g. LWJGL classifier jars
  from `gpu-lwjgl`, Android `.so` libraries later).

It never contains the toolchain (`cli`), Studio (`editor`, `editor-gui`),
sources of the engine, or test/bench/sample modules. The export step
itself (assembling that layout per platform) is toolchain work; this
document fixes the contract it must satisfy.
