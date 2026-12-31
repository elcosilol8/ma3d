package dev.ma3d.platformjvm

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class DesktopModelsTest {
    @Test
    public fun fixedTimestepAccumulator() {
        val loop = FixedTimestepLoop(fixedDtSeconds = 1.0 / 60.0)
        assertEquals(1, loop.advance(1.0 / 60.0))
        assertEquals(0, loop.advance(1.0 / 120.0))
        assertEquals(1, loop.advance(1.0 / 120.0))
        // Huge frame is clamped (spiral of death protection).
        val steps = loop.advance(10.0)
        assertTrue(steps <= 16)
        assertTrue(loop.droppedSeconds > 9.0)
        assertTrue(loop.alpha in 0.0..1.0)
    }

    @Test
    public fun pollingWatcherDetectsChanges() {
        val dir = Files.createTempDirectory("ma3d-watch").toFile()
        try {
            val file = File(dir, "script.rot")
            file.writeText("v1")
            val watcher = PollingFileWatcher()
            watcher.watch(file)
            assertTrue(watcher.poll().isEmpty())
            file.writeText("v2-longer")
            file.setLastModified(System.currentTimeMillis() + 5000)
            assertEquals(listOf(file), watcher.poll())
            assertTrue(watcher.poll().isEmpty())
            file.delete()
            assertEquals(listOf(file), watcher.poll())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    public fun standardDirectoriesPerOs() {
        assertEquals(
            "/home/ana/.config/ma3d",
            StandardDirectories.configDir("ma3d", "/home/ana", StandardDirectories.Os.LINUX),
        )
        assertEquals(
            "/xdg/ma3d",
            StandardDirectories.configDir(
                "ma3d",
                "/home/ana",
                StandardDirectories.Os.LINUX,
                mapOf("XDG_CONFIG_HOME" to "/xdg"),
            ),
        )
        assertTrue(
            StandardDirectories
                .configDir("ma3d", "C:/Users/ana", StandardDirectories.Os.WINDOWS)
                .contains("AppData"),
        )
        assertEquals(StandardDirectories.Os.MACOS, StandardDirectories.detectOs("Mac OS X"))
        assertEquals(StandardDirectories.Os.WINDOWS, StandardDirectories.detectOs("Windows 11"))
    }

    @Test
    public fun windowStateAndKeyRepeat() {
        val window = WindowState(width = 1920, height = 1080, dpiScale = 1.5f)
        assertEquals(2880, window.framebufferWidth)
        val viewport = window.letterboxViewport(4f / 3f)
        assertEquals(1440, viewport[2])
        assertEquals(240, viewport[0])

        val repeat = KeyRepeatModel(initialDelayMs = 400, repeatIntervalMs = 50)
        repeat.keyDown(nowMs = 0)
        assertTrue(!repeat.poll(200))
        assertTrue(repeat.poll(450))
        assertTrue(!repeat.poll(470))
        assertTrue(repeat.poll(510))
        repeat.keyUp()
        assertTrue(!repeat.poll(1000))

        val clipboard = ClipboardHistory(capacity = 2)
        clipboard.push("a")
        clipboard.push("b")
        clipboard.push("c")
        assertEquals(listOf("c", "b"), clipboard.history())
    }
}
