package dev.ma3d.cli

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class CliTest {
    private fun tempDir(): File = Files.createTempDirectory("ma3d-cli-test").toFile()

    @Test
    public fun newCheckCookRoundTripIsDeterministic() {
        val root = tempDir()
        val created = Ma3dCli.run(listOf("new", "demo"), root)
        assertEquals(0, created.exitCode)
        val project = File(root, "demo")
        File(project, "assets/note.txt").writeText("hello ma3d")
        File(project, "assets/data.bin").writeBytes(byteArrayOf(1, 2, 3, 4))

        assertEquals(0, Ma3dCli.run(listOf("check", "demo"), root).exitCode)
        assertEquals(0, Ma3dCli.run(listOf("cook", "demo"), root).exitCode)
        val first = File(project, "cooked/manifest.txt").readText()
        assertEquals(0, Ma3dCli.run(listOf("cook", "demo"), root).exitCode)
        val second = File(project, "cooked/manifest.txt").readText()
        assertEquals(first, second)
        assertTrue(first.contains("assets=2"))
        assertTrue(first.contains("note.txt"))
    }

    @Test
    public fun checkReportsProblemsAndUnknownCommandFails() {
        val root = tempDir()
        assertEquals(1, Ma3dCli.run(listOf("check", "missing"), root).exitCode)
        assertEquals(2, Ma3dCli.run(listOf("frobnicate"), root).exitCode)
        assertEquals(0, Ma3dCli.run(listOf("help"), root).exitCode)
    }

    @Test
    public fun newRefusesExistingDirectory() {
        val root = tempDir()
        assertEquals(0, Ma3dCli.run(listOf("new", "demo"), root).exitCode)
        assertEquals(1, Ma3dCli.run(listOf("new", "demo"), root).exitCode)
    }
}
