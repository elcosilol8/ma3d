// Quality convention, prepared but not applied to modules yet.
// ktlint and detekt run today as user-level binaries via tools/quality.sh
// (versions pinned in gradle/libs.versions.toml). Applying this plugin to a
// project registers the same checks as Gradle tasks, so CI can call
// `./gradlew qualityCheck` once the binaries are provisioned there.
// Tasks skip themselves when the binary is absent, mirroring quality.sh.

val ktlintBin =
    providers
        .environmentVariable("KTLINT")
        .orElse("${System.getProperty("user.home")}/.local/bin/ktlint")
val detektBin =
    providers
        .environmentVariable("DETEKT")
        .orElse("${System.getProperty("user.home")}/.local/bin/detekt")

tasks.register<Exec>("ktlintCheck") {
    group = "verification"
    description = "Runs ktlint over Kotlin sources (skips if binary absent)."
    onlyIf { file(ktlintBin.get()).canExecute() }
    workingDir = rootDir
    commandLine(ktlintBin.get(), "--editorconfig=.editorconfig", "**/src/**/*.kt")
}

tasks.register<Exec>("detektCheck") {
    group = "verification"
    description = "Runs detekt with detekt.yml (skips if binary absent)."
    onlyIf { file(detektBin.get()).canExecute() }
    workingDir = rootDir
    commandLine(
        detektBin.get(),
        "--input",
        ".",
        "--config",
        "detekt.yml",
        "--excludes",
        "**/build/**,**/tools/**",
    )
}

tasks.register("qualityCheck") {
    group = "verification"
    description = "ktlint + detekt quality gate."
    dependsOn("ktlintCheck", "detektCheck")
}
