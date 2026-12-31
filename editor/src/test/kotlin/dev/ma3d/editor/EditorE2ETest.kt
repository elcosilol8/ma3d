package dev.ma3d.editor

import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Command-layer end-to-end: build a scene, select, move, undo, redo, play,
 * mutate, stop (restore), save to disk, reload, and compare exactly.
 */
class EditorE2ETest {
    @Test fun `full editor flow`() {
        val session = EditorSession("Mi Juego")
        session.newScene("Nivel 1")

        val player =
            session.addNode(
                session.scene.root,
                "Player",
                Transform(position = Vec3(1f, 0f, 0f)),
            )
        val arm = session.addNode(player, "Arm", Transform(position = Vec3(0f, 1f, 0f)))
        val enemy = session.addNode(session.scene.root, "Enemy")
        val script = session.openScript("scripts/player.rot", "fn tick() {}")
        var hotReloads = 0
        script.addChangeListener { change ->
            if (change.kind == ScriptChangeKind.Edited) hotReloads++
        }

        assertEquals(
            listOf("Root", "Player", "Arm", "Enemy"),
            session.hierarchy().map { it.node.name },
        )

        // Select and move through the command stack.
        session.select(player)
        session.select(enemy, additive = true)
        assertEquals(2, session.selection.size)
        session.select(player)
        assertSame(player, session.primarySelection)
        assertEquals("Root/Player", session.inspector()!!.path)

        session.moveNode(player, Vec3(2f, 0f, 0f))
        assertEquals(Vec3(3f, 0f, 0f), player.localTransform.position)
        session.undo()
        assertEquals(Vec3(1f, 0f, 0f), player.localTransform.position)
        session.redo()
        assertEquals(Vec3(3f, 0f, 0f), player.localTransform.position)

        // Script edit feeds hot reload while editing.
        assertTrue(script.edit("fn tick() { avanzar() }"))
        assertTrue(script.isDirty)
        assertEquals(1, hotReloads)

        // Play, mutate freely, stop restores the pre-play scene exactly.
        val prePlay = SceneCodec.encode(session.scene)
        session.play()
        assertEquals(PlayState.Playing, session.playState)
        session.moveNode(session.scene.root.children[0], Vec3(50f, 50f, 0f))
        session.addNode(session.scene.root, "Proyectil")
        session.deleteNode(session.scene.root.children[1])
        session.stop()
        assertEquals(PlayState.Stopped, session.playState)
        assertEquals(prePlay, SceneCodec.encode(session.scene))
        assertEquals(
            listOf("Root", "Player", "Arm", "Enemy"),
            session.hierarchy().map { it.node.name },
        )

        // Save to disk and reload into a fresh session; compare exactly.
        val directory = Files.createTempDirectory("ma3d-editor-e2e")
        val file = directory.resolve("nivel1.ma3dscene")
        try {
            session.saveSceneToFile(file)
            assertFalse(session.isSceneDirty())
            val savedText = Files.readString(file)
            assertEquals(prePlay, savedText)

            val reloaded = EditorSession("Mi Juego")
            reloaded.loadSceneFromFile(file)
            assertEquals("Nivel 1", reloaded.scene.name)
            assertEquals(savedText, SceneCodec.encode(reloaded.scene))
            assertEquals(
                session.hierarchy().map { Triple(it.depth, it.path, it.node.localTransform) },
                reloaded.hierarchy().map { Triple(it.depth, it.path, it.node.localTransform) },
            )
            assertFalse(reloaded.isSceneDirty())
            assertFalse(reloaded.canUndo)

            // The reloaded scene is fully editable.
            val reloadedPlayer = reloaded.scene.root.children[0]
            reloaded.select(reloadedPlayer)
            reloaded.moveNode(reloadedPlayer, Vec3(0f, 1f, 0f))
            assertEquals(Vec3(3f, 1f, 0f), reloadedPlayer.localTransform.position)
            assertTrue(reloaded.isSceneDirty())
            assertEquals(Vec3(0f, 1f, 0f), arm.localTransform.position)
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(directory)
        }
    }
}
