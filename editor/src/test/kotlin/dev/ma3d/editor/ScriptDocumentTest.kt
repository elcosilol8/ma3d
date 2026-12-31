package dev.ma3d.editor

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ScriptDocumentTest {
    @Test fun `edit dirty flag counter and hot reload events`() {
        val document = ScriptDocument("scripts/player.rot", "fn start() {}")
        val events = mutableListOf<ScriptChange>()
        document.addChangeListener { events.add(it) }

        assertFalse(document.isDirty)
        assertEquals(0, document.changeCount)
        assertFalse(document.edit("fn start() {}"))
        assertTrue(events.isEmpty())

        assertTrue(document.edit("fn start() { mover() }"))
        assertTrue(document.isDirty)
        assertEquals(1, document.changeCount)
        assertTrue(document.edit("fn start() { mover(); saltar() }"))
        assertEquals(2, document.changeCount)

        document.markSaved()
        assertFalse(document.isDirty)
        assertEquals(2, document.changeCount)
        document.markSaved()

        document.loadText("fn start() {}")
        assertFalse(document.isDirty)
        assertEquals(3, document.changeCount)

        assertEquals(
            listOf(
                ScriptChangeKind.Edited,
                ScriptChangeKind.Edited,
                ScriptChangeKind.Saved,
                ScriptChangeKind.Loaded,
            ),
            events.map { it.kind },
        )
        assertEquals(listOf(1, 2, 2, 3), events.map { it.changeCount })
        assertEquals(listOf(true, true, false, false), events.map { it.isDirty })
        assertTrue(events.all { it.path == "scripts/player.rot" })
    }

    @Test fun `removed listener stops receiving events`() {
        val document = ScriptDocument("a.rot")
        var received = 0
        val listener: (ScriptChange) -> Unit = { received++ }
        document.addChangeListener(listener)
        document.edit("uno")
        assertTrue(document.removeChangeListener(listener))
        document.edit("dos")
        assertEquals(1, received)
    }

    @Test fun `save and load round trip through a file`() {
        val directory = Files.createTempDirectory("ma3d-script-test")
        val file = directory.resolve("nested/player.rot")
        try {
            val document = ScriptDocument("scripts/player.rot", "fn tick() { } // ñ\n")
            document.edit("fn tick() { avanzar() } // ñ\n")
            assertTrue(document.isDirty)
            document.saveToFile(file)
            assertFalse(document.isDirty)
            assertEquals("fn tick() { avanzar() } // ñ\n", Files.readString(file))

            val reloaded = ScriptDocument("scripts/player.rot")
            reloaded.loadFromFile(file)
            assertEquals(document.text, reloaded.text)
            assertFalse(reloaded.isDirty)
            assertEquals(1, reloaded.changeCount)
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(file.parent)
            Files.deleteIfExists(directory)
        }
    }

    @Test fun `session tracks scripts and guards closing dirty ones`() {
        val session = EditorSession()
        val player = session.openScript("scripts/player.rot", "fn start() {}")
        val enemy = session.openScript("scripts/enemy.rot")
        assertSame(player, session.openScript("scripts/player.rot", "otro texto"))
        assertEquals("fn start() {}", player.text)
        assertEquals(listOf("scripts/enemy.rot", "scripts/player.rot"), session.scriptPaths())
        assertSame(enemy, session.script("scripts/enemy.rot"))
        assertNull(session.script("scripts/ghost.rot"))

        player.edit("fn start() { mover() }")
        assertFalse(session.closeScript("scripts/player.rot"))
        player.markSaved()
        assertTrue(session.closeScript("scripts/player.rot"))
        assertNull(session.script("scripts/player.rot"))

        enemy.edit("sucio")
        assertTrue(session.closeScript("scripts/enemy.rot", force = true))
        assertFalse(session.closeScript("scripts/enemy.rot", force = true))
    }
}
