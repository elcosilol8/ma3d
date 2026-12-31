package dev.ma3d.editor.gui

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Headless render test: draws the full editor UI with ImageComposeScene and
 * verifies a real PNG comes out.
 *
 * Skiko needs its native library for the host OS/architecture. When that
 * native cannot load (unsupported platform, missing system libraries), the
 * test skips cleanly through JUnit assumptions instead of failing — the CI
 * capture job on ubuntu/windows/macos is the authoritative render check.
 */
public class CaptureRenderTest {
    @Test
    public fun rendersEditorToPngHeadlessly() {
        val directory = Files.createTempDirectory("ma3d-editor-capture-test")
        val output = directory.resolve("editor.png")
        val bytes =
            try {
                captureEditorPng(EditorGuiState(), output, width = 1280, height = 800)
            } catch (e: UnsatisfiedLinkError) {
                assumeTrue(false, "Skiko native unavailable: ${e.message}")
                return
            } catch (e: NoClassDefFoundError) {
                assumeTrue(false, "Skiko classes unavailable: ${e.message}")
                return
            } catch (e: ExceptionInInitializerError) {
                assumeTrue(false, "Skiko failed to initialise: ${e.message}")
                return
            }
        assertTrue(bytes > 10_000, "capture suspiciously small: $bytes bytes")
        val content = Files.readAllBytes(output)
        assertTrue(content.size.toLong() == bytes)
        // PNG magic number.
        val magic = listOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte())
        assertTrue(content.take(4) == magic, "output is not a PNG")
        Files.deleteIfExists(output)
        Files.deleteIfExists(directory)
    }

    @Test
    public fun captureVariantsAreWellFormed() {
        assertTrue(captureVariants.isNotEmpty())
        assertTrue(captureVariants.all { it.width > 0 && it.height > 0 })
        assertEqualsUniqueNames()
    }

    private fun assertEqualsUniqueNames() {
        val names = captureVariants.map { it.name }
        assertTrue(names.distinct().size == names.size, "duplicate capture variant names: $names")
    }
}
