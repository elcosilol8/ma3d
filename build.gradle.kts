// Root project: module conventions live in build-logic.
// This file intentionally declares no production code.
tasks.register("verifyAll") {
    group = "verification"
    description = "Runs style check, compilation and tests for every module."
    dependsOn(":styleCheck")
    subprojects.forEach { dependsOn("${it.path}:check") }
}

tasks.register<Exec>("styleCheck") {
    group = "verification"
    description = "Runs the Phase 0 minimal style checker (see docs/adr/0002-style-check.md)."
    workingDir = rootDir
    commandLine("python3", "tools/style-check.py")
}
