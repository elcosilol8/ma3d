// Maven publishing convention for Ma3d runtime modules (ADR-0012).
//
// Prepared, not applied yet: no module applies this plugin today, so the
// offline build is unchanged. An integrator applies it to a runtime module
// AFTER `dev.ma3d.build.jvm-library`:
//
//     plugins {
//         id("dev.ma3d.build.jvm-library")
//         id("dev.ma3d.build.maven-publish")
//     }
//
// Only Gradle core plugins are used (`maven-publish`, `signing`,
// `java-library`), so applying this convention never resolves a new plugin
// and never touches the network by itself. Publishing only happens when a
// `publish*` task is invoked explicitly.
//
// Coordinates are `dev.ma3d:<module>:<version>`; the version comes from the
// module (today `0.1.0-phase0` via the jvm-library convention) and can be
// overridden per release with `-Pma3d.version=...` or `MA3D_VERSION`.
//
// Secrets are read from the environment only (CI secrets / secure credential
// flow), never from the repo and never from the command line:
//
//   GitHub Packages : GITHUB_TOKEN (or MA3D_GITHUB_TOKEN),
//                     username GITHUB_ACTOR / MA3D_GITHUB_USERNAME
//   Sonatype/Central: SONATYPE_USERNAME + SONATYPE_PASSWORD
//                     (or MA3D_SONATYPE_USERNAME / MA3D_SONATYPE_PASSWORD)
//   GPG signing     : SIGNING_KEY (ASCII-armored in-memory key) +
//                     SIGNING_PASSWORD, optional SIGNING_KEY_ID
//                     (MA3D_SIGNING_* spellings also accepted, as are the
//                     signingInMemoryKey* Gradle properties CI can inject
//                     via ORG_GRADLE_PROJECT_* environment variables)
//
// Emanuel's decision (2026-12-31): do NOT publish Ma3d to Maven yet --
// neither Maven Central nor GitHub Packages -- until he buys the
// ma3d.dev domain and can claim the `dev.ma3d` namespace. Until then this
// infrastructure is prepared and verified locally only
// (`publishToMavenLocal`, local staging/bundle), and dependencies are
// added manually/locally. Remote repositories are therefore registered
// only when BOTH an explicit opt-in (`-Pma3d.publishing.remoteEnabled=true`
// or `MA3D_PUBLISHING_REMOTE_ENABLED=true`, to be set once the domain and
// namespace exist) AND their credentials are present, so a stray token in
// CI cannot create remote publish tasks. The local file staging
// repository (`build/staging-deploy`) is always registered: it is the
// layout that gets zipped into a Maven Central Portal bundle.
//
// The project license is Apache-2.0 for everything (Emanuel's decision,
// 2026-12-31; LICENSE/NOTICE at the repo root), so the POM declares
// Apache-2.0 by default; it can still be overridden with
// `-Pma3d.publishing.licenseName/-Url` or `MA3D_LICENSE_NAME/-URL`. No
// developer email is invented: supply `MA3D_DEVELOPER_EMAIL` at publish
// time. `verifyCentralPublishReady` fails a Central release until the
// email, the signing key and the Sonatype credentials exist. See
// docs/distribution.md for the full flow and the open decisions.

import org.gradle.api.publish.maven.MavenPublication

plugins {
    `java-library`
    `maven-publish`
    signing
}

group = "dev.ma3d"

val repoUrl = "https://github.com/elcosilol8/ma3d"

fun setting(
    property: String,
    vararg envNames: String,
): Provider<String> {
    var provider = providers.gradleProperty(property)
    for (envName in envNames) {
        provider = provider.orElse(providers.environmentVariable(envName))
    }
    return provider
}

fun secret(vararg envNames: String): Provider<String> {
    var provider = providers.environmentVariable(envNames[0])
    for (envName in envNames.drop(1)) {
        provider = provider.orElse(providers.environmentVariable(envName))
    }
    return provider
}

val versionOverride = setting("ma3d.version", "MA3D_VERSION")
val licenseName =
    setting("ma3d.publishing.licenseName", "MA3D_LICENSE_NAME")
        .orElse("Apache License, Version 2.0")
val licenseUrl =
    setting("ma3d.publishing.licenseUrl", "MA3D_LICENSE_URL")
        .orElse("https://www.apache.org/licenses/LICENSE-2.0")
val developerEmail = setting("ma3d.publishing.developerEmail", "MA3D_DEVELOPER_EMAIL")

val remotePublishingEnabled =
    setting("ma3d.publishing.remoteEnabled", "MA3D_PUBLISHING_REMOTE_ENABLED")
        .map { it.toBoolean() }
        .orElse(false)
        .get()

val githubUsername =
    setting("ma3d.publishing.githubUsername", "GITHUB_ACTOR", "MA3D_GITHUB_USERNAME")
        .orElse("elcosilol8")
val githubToken = secret("GITHUB_TOKEN", "MA3D_GITHUB_TOKEN")

val sonatypeUsername = secret("SONATYPE_USERNAME", "MA3D_SONATYPE_USERNAME")
val sonatypePassword = secret("SONATYPE_PASSWORD", "MA3D_SONATYPE_PASSWORD")
val centralSnapshotUrl =
    setting(
        "ma3d.publishing.centralSnapshotUrl",
        "MA3D_CENTRAL_SNAPSHOT_URL",
    ).orElse("https://central.sonatype.com/repository/maven-snapshots/")
val centralStagingUrl = setting("ma3d.publishing.centralStagingUrl", "MA3D_CENTRAL_STAGING_URL")

val signingKey =
    providers
        .gradleProperty("signingInMemoryKey")
        .orElse(secret("SIGNING_KEY", "MA3D_SIGNING_KEY"))
val signingPassword =
    providers
        .gradleProperty("signingInMemoryKeyPassword")
        .orElse(secret("SIGNING_PASSWORD", "MA3D_SIGNING_PASSWORD"))
val signingKeyId =
    providers
        .gradleProperty("signingInMemoryKeyId")
        .orElse(secret("SIGNING_KEY_ID", "MA3D_SIGNING_KEY_ID"))

// Fallback POM descriptions for the known runtime modules, used only when
// the module does not set `description` itself. Toolchain/Studio modules
// (cli, editor, editor-gui, bench, testkit, samples) are not published to
// Maven at all; see docs/distribution.md.
val moduleDescriptions =
    mapOf(
        "math" to "Ma3d math: vectors, quaternions and matrices, pure and deterministic.",
        "ecs" to "Ma3d ECS: entity/world storage with deterministic queries.",
        "core" to "Ma3d core: scene hierarchy, fixed-step clock and deterministic jobs.",
        "render" to "Ma3d render: draw-list submission contract and recording backend.",
        "render-pbr" to "Ma3d PBR: CPU Cook-Torrance reference renderer.",
        "physics" to "Ma3d physics: shapes, collisions and rigid bodies.",
        "audio" to "Ma3d audio: PCM clips, spatial gain/pan and deterministic mixer.",
        "animation" to "Ma3d animation: skeletons, pose blending and clip sampling.",
        "gameplay" to "Ma3d gameplay: locomotion, pickups and HUD model.",
        "content" to "Ma3d content: OBJ/glTF import and texture/audio decoding.",
        "assets" to "Ma3d assets: stable asset IDs, content hashes and catalog.",
        "rotlang" to "Rotlang host API: typed values and checked host calls.",
        "rotlang-vm" to "Rotlang VM: lexer, parser, checker, bytecode compiler and sandboxed VM.",
        "rotlang-stdlib" to "Rotlang standard library host functions.",
        "platform-jvm" to "Ma3d JVM platform adapter: input and window.",
        "platform-android" to "Ma3d Android platform models: lifecycle, touch and permissions.",
        "net" to "Ma3d net: input frames, snapshots/deltas and loopback transport.",
        "i18n" to "Ma3d i18n: EN/ES strings and pseudo-locale.",
        "a11y" to "Ma3d accessibility: UI audit and contrast checks.",
        "telemetry" to "Ma3d telemetry: consent-gated events, off by default.",
        "gpu-lwjgl" to "Ma3d native GPU backend on LWJGL (GLFW/OpenGL/Vulkan).",
        "kmp-core" to "Ma3d KMP core: platform-neutral deterministic primitives.",
    )

java {
    withSourcesJar()
    withJavadocJar()
}

// Runtime modules are Kotlin-only today, so the Javadoc tool has no Java
// sources to document and must not fail the build. The javadoc jar still
// ships (Maven Central requires one); real API docs need Dokka, which is a
// separate, not-yet-cached plugin decision for the integrator.
tasks.withType<Javadoc>().configureEach {
    isFailOnError = false
    (options as StandardJavadocDocletOptions).apply {
        addStringOption("Xdoclint:none", "-quiet")
        encoding = "UTF-8"
    }
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
            groupId = "dev.ma3d"
            artifactId = project.name
            version = versionOverride.orElse(providers.provider { project.version.toString() }).get()

            pom {
                name.set("Ma3d ${project.name}")
                description.set(
                    providers.provider {
                        project.description
                            ?: moduleDescriptions[project.name]
                            ?: "Ma3d runtime module ${project.name}."
                    },
                )
                url.set(repoUrl)
                licenses {
                    license {
                        name.set(licenseName)
                        url.set(licenseUrl)
                        distribution.set("repo")
                    }
                }
                developers {
                    developer {
                        id.set("ma3d")
                        name.set("Ma3d")
                        url.set(repoUrl)
                        email.set(developerEmail)
                    }
                }
                organization {
                    name.set("Ma3d")
                    url.set(repoUrl)
                }
                scm {
                    connection.set("scm:git:git://github.com/elcosilol8/ma3d.git")
                    developerConnection.set("scm:git:ssh://git@github.com/elcosilol8/ma3d.git")
                    url.set(repoUrl)
                }
            }
        }
    }

    repositories {
        // Always present, purely local: the Maven-layout staging area whose
        // contents become the Central Portal bundle (see `centralBundle`).
        maven {
            name = "centralStaging"
            url =
                layout.buildDirectory
                    .dir("staging-deploy")
                    .get()
                    .asFile
                    .toURI()
        }
        // Prior channel (ADR-0012): only with a token in the environment.
        if (remotePublishingEnabled && githubToken.isPresent) {
            maven {
                name = "gitHubPackages"
                url = uri("https://maven.pkg.github.com/elcosilol8/ma3d")
                credentials {
                    username = githubUsername.get()
                    password = githubToken.get()
                }
            }
        }
        if (remotePublishingEnabled && sonatypeUsername.isPresent && sonatypePassword.isPresent) {
            // SNAPSHOTs go straight to the Central Portal snapshot repo.
            maven {
                name = "mavenCentralSnapshots"
                url = uri(centralSnapshotUrl.get())
                credentials {
                    username = sonatypeUsername.get()
                    password = sonatypePassword.get()
                }
            }
            // A remote staging endpoint (legacy OSSRH-style) is only wired
            // when explicitly configured; Central releases normally ship as
            // a signed bundle uploaded to the Central Portal instead.
            if (centralStagingUrl.isPresent) {
                maven {
                    name = "centralRemote"
                    url = uri(centralStagingUrl.get())
                    credentials {
                        username = sonatypeUsername.get()
                        password = sonatypePassword.get()
                    }
                }
            }
        }
    }
}

// Sign only when a key was injected; without one, local/staging publishes
// stay unsigned and no signing task enters the graph.
if (signingKey.isPresent) {
    signing {
        if (signingKeyId.isPresent) {
            useInMemoryPgpKeys(signingKeyId.get(), signingKey.get(), signingPassword.orNull)
        } else {
            useInMemoryPgpKeys(signingKey.get(), signingPassword.orNull)
        }
        sign(publishing.publications)
    }
}

tasks.register("verifyPublishingConfig") {
    group = "publishing"
    description = "Prints the effective Maven publishing configuration (never secret values)."
    doLast {
        val publication = publishing.publications.getByName("mavenJava") as MavenPublication
        println("coordinates: ${publication.groupId}:${publication.artifactId}:${publication.version}")
        println("repositories: ${publishing.repositories.names.joinToString()}")
        println(
            "remote publishing: " +
                if (remotePublishingEnabled) "OPTED IN" else "off (Emanuel: no Maven publication until ma3d.dev)",
        )
        println("signing: ${if (signingKey.isPresent) "in-memory GPG key present" else "off (no key in environment)"}")
        println("license: ${licenseName.get()} (${licenseUrl.get()})")
        println("developer email: ${if (developerEmail.isPresent) "set" else "NOT SET (MA3D_DEVELOPER_EMAIL)"}")
        println("github packages token: ${if (githubToken.isPresent) "present" else "absent"}")
        println(
            "sonatype credentials: " +
                if (sonatypeUsername.isPresent && sonatypePassword.isPresent) "present" else "absent",
        )
    }
}

val verifyCentralPublishReady =
    tasks.register("verifyCentralPublishReady") {
        group = "publishing"
        description = "Fails unless everything a Maven Central release needs is configured."
        doLast {
            val publication = publishing.publications.getByName("mavenJava") as MavenPublication
            val missing = mutableListOf<String>()
            if (!remotePublishingEnabled) {
                missing += "remote publishing opt-in (ma3d.publishing.remoteEnabled=true, " +
                    "only after the ma3d.dev domain/namespace exists)"
            }
            if (!licenseName.isPresent || !licenseUrl.isPresent) {
                missing += "license (ma3d.publishing.licenseName/-Url or MA3D_LICENSE_NAME/-URL)"
            }
            if (!developerEmail.isPresent) {
                missing += "developer email (MA3D_DEVELOPER_EMAIL)"
            }
            if (!signingKey.isPresent) {
                missing += "GPG signing key (SIGNING_KEY + SIGNING_PASSWORD)"
            }
            if (!sonatypeUsername.isPresent || !sonatypePassword.isPresent) {
                missing += "Sonatype credentials (SONATYPE_USERNAME + SONATYPE_PASSWORD)"
            }
            if (publication.version.endsWith("-SNAPSHOT")) {
                missing += "release version (current ${publication.version} is a SNAPSHOT)"
            }
            check(missing.isEmpty()) {
                "Not ready to publish ${publication.groupId}:${publication.artifactId} to Maven Central; missing: " +
                    missing.joinToString("; ")
            }
            println("Central release configuration complete for ${publication.groupId}:${publication.artifactId}:${publication.version}")
        }
    }

// The remote Central staging publish (when configured) is gated; the local
// staging/bundle tasks stay usable for inspection before credentials exist.
tasks
    .matching { it.name == "publishMavenJavaPublicationToCentralRemoteRepository" }
    .configureEach { dependsOn(verifyCentralPublishReady) }

// Zips the local staging layout into the bundle the Central Portal
// Publisher API expects. Per-module today; aggregating every runtime
// module into one bundle is an integrator/root-build task.
tasks.register<Zip>("centralBundle") {
    group = "publishing"
    description = "Packages build/staging-deploy as a Maven Central Portal bundle zip."
    dependsOn("publishMavenJavaPublicationToCentralStagingRepository")
    from(layout.buildDirectory.dir("staging-deploy"))
    exclude("**/maven-metadata*.xml", "**/maven-metadata*.xml.*")
    archiveFileName.set(
        providers.provider {
            val publication = publishing.publications.getByName("mavenJava") as MavenPublication
            "ma3d-${publication.artifactId}-${publication.version}-central-bundle.zip"
        },
    )
    destinationDirectory.set(layout.buildDirectory.dir("distributions"))
}
