package dev.ma3d.gradle

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class Wave6BuildModelTest {
    @Test
    public fun taskGraphOrderAndAffected() {
        val graph = Ma3dTaskGraph.standard()
        val order = graph.executionOrder(listOf("ma3dExport")).map { it.name }
        assertEquals(
            listOf("ma3dCheck", "ma3dCook", "ma3dBuild", "ma3dExport"),
            order,
        )
        val affected = graph.affectedBy(setOf("assets/hero.png")).map { it.name }
        assertTrue("ma3dCook" in affected)
        assertTrue("ma3dBuild" in affected)
        assertTrue("ma3dExport" in affected)
        assertFalse("ma3dFmt" in affected)
        val cyclic =
            Ma3dTaskGraph(
                listOf(
                    Ma3dTaskNode("a", dependsOn = listOf("b")),
                    Ma3dTaskNode("b", dependsOn = listOf("a")),
                ),
            )
        assertFailsWith<IllegalArgumentException> { cyclic.executionOrder(listOf("a")) }
    }

    @Test
    public fun fingerprintsAndUpToDate() {
        val dir = Files.createTempDirectory("ma3d-fingerprint").toFile()
        File(dir, "assets").mkdirs()
        File(dir, "assets/hero.png").writeBytes(byteArrayOf(1, 2, 3))
        File(dir, "cooked").mkdirs()
        val node = Ma3dTaskGraph.standard().node("ma3dCook")
        val fingerprint = Ma3dFingerprints.inputsFingerprint(dir, node.inputs)
        assertTrue(Ma3dFingerprints.checkUpToDate(node, dir, fingerprint).upToDate)
        File(dir, "assets/hero.png").writeBytes(byteArrayOf(9, 9, 9))
        val stale = Ma3dFingerprints.checkUpToDate(node, dir, fingerprint)
        assertFalse(stale.upToDate)
        assertTrue(stale.reason.contains("changed"))
        assertFalse(Ma3dFingerprints.checkUpToDate(node, dir, null).upToDate)
        val runNode = Ma3dTaskGraph.standard().node("ma3dRun")
        assertFalse(Ma3dFingerprints.checkUpToDate(runNode, dir, fingerprint).upToDate)
    }

    @Test
    public fun dslValidation() {
        val problems =
            Ma3dDslValidation.validate(
                projectName = "My Game",
                entry = "src/main.kt",
                toolchainCommand = emptyList(),
                exportTarget = "amiga",
                exportProfile = "turbo",
            )
        val errors = problems.filter { it.severity == Ma3dDslProblem.Severity.ERROR }
        assertEquals(4, errors.size)
        assertTrue(problems.any { it.suggestion?.contains("my-game") == true })
        val clean =
            Ma3dDslValidation.validate(
                projectName = "my-game",
                entry = "scripts/main.rot",
                toolchainCommand = listOf("ma3d"),
                exportTarget = "android-arm64",
                exportProfile = "release",
            )
        assertTrue(clean.isEmpty(), "problems: $clean")
    }

    @Test
    public fun versionCatalogParsing() {
        val catalog =
            VersionCatalog.parse(
                """
                [versions]
                kotlin = "2.0.21"
                junit = "5.11.0"

                [libraries]
                kotlin-stdlib = { module = "org.jetbrains.kotlin:kotlin-stdlib", version.ref = "kotlin" }
                junit-jupiter = { group = "org.junit.jupiter", name = "junit-jupiter", version.ref = "junit" }
                broken = { module = "com.example:broken", version.ref = "missing" }
                plain = "com.example:plain:1.2.3"

                [plugins]
                kotlin-jvm = { id = "org.jetbrains.kotlin.jvm", version.ref = "kotlin" }
                """.trimIndent(),
            )
        assertEquals("2.0.21", catalog.versions["kotlin"])
        assertEquals(
            "org.jetbrains.kotlin:kotlin-stdlib:2.0.21",
            catalog.libraries.getValue("kotlin-stdlib").coordinate(catalog),
        )
        assertEquals("com.example:plain:1.2.3", catalog.libraries.getValue("plain").coordinate(catalog))
        assertEquals("org.jetbrains.kotlin.jvm", catalog.plugins.getValue("kotlin-jvm").id)
        assertEquals(listOf("broken -> versions.missing"), catalog.danglingVersionRefs())
    }

    @Test
    public fun miseTomlGeneration() {
        val text = MiseToml.generate(javaVersion = "21", kotlinVersion = "2.0.21")
        assertTrue(text.contains("[tools]"))
        assertTrue(text.contains("java = \"temurin-21\""))
        assertTrue(MiseToml.pinsJava(text, "21"))
        assertFalse(MiseToml.pinsJava(text, "17"))
    }
}
