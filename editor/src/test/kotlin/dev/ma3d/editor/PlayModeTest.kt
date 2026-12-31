package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.ecs.Entity
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayModeTest {
    private fun sampleSession(): EditorSession {
        val scene = Scene("Nivel")
        val player =
            SceneNode(
                "Player",
                Transform(position = Vec3(1f, 2f, 3f)),
                Entity(index = 7, generation = 2),
            )
        player.addChild(SceneNode("Arm"))
        scene.root.addChild(player)
        scene.root.addChild(SceneNode("Enemy"))
        return EditorSession("Demo", scene)
    }

    @Test fun `invalid transitions are rejected`() {
        val session = sampleSession()
        assertEquals(PlayState.Stopped, session.playState)
        assertFailsWith<IllegalStateException> { session.stop() }
        session.play()
        assertEquals(PlayState.Playing, session.playState)
        assertFailsWith<IllegalStateException> { session.play() }
        assertFailsWith<IllegalStateException> { session.openScene(Scene("Otra")) }
        assertFailsWith<IllegalStateException> { session.loadSceneText(session.saveSceneText()) }
        assertFailsWith<IllegalStateException> { session.newScene("Otra") }
        session.stop()
        assertEquals(PlayState.Stopped, session.playState)
        assertFailsWith<IllegalStateException> { session.stop() }
    }

    @Test fun `stop restores snapshot after play mutations`() {
        val session = sampleSession()
        val before = session.saveSceneText()

        session.play()
        val player = session.scene.root.children[0]
        session.moveNode(player, Vec3(10f, 0f, 0f))
        session.addNode(session.scene.root, "Spawned")
        session.deleteNode(session.scene.root.children[1])
        session.renameNode(player, "Hero")
        assertEquals(
            listOf("Hero", "Spawned"),
            session.scene.root.children
                .map { it.name },
        )

        session.stop()
        assertEquals(before, SceneCodec.encode(session.scene))
        assertEquals(
            listOf("Player", "Enemy"),
            session.scene.root.children
                .map { it.name },
        )
        val restored = session.scene.root.children[0]
        assertEquals(Vec3(1f, 2f, 3f), restored.localTransform.position)
        assertEquals(Entity(7, 2), restored.entity)
        assertEquals(listOf("Arm"), restored.children.map { it.name })
        assertTrue(session.selection.isEmpty())
        assertFalse(session.isSceneDirty())
    }

    @Test fun `undo history does not cross play boundaries`() {
        val session = sampleSession()
        val player = session.scene.root.children[0]
        session.moveNode(player, Vec3.ONE)
        assertTrue(session.canUndo)

        session.play()
        assertFalse(session.canUndo)
        assertFalse(session.canRedo)
        session.moveNode(session.scene.root.children[0], Vec3.ONE)
        assertTrue(session.canUndo)
        session.undo()
        assertEquals(
            Vec3(2f, 3f, 4f),
            session.scene.root.children[0]
                .localTransform.position,
        )

        session.stop()
        assertFalse(session.canUndo)
        assertEquals(
            Vec3(2f, 3f, 4f),
            session.scene.root.children[0]
                .localTransform.position,
        )
    }

    @Test fun `play stop play again snapshots the restored scene`() {
        val session = sampleSession()
        session.play()
        session.moveNode(session.scene.root.children[0], Vec3(100f, 0f, 0f))
        session.stop()
        session.play()
        assertEquals(
            Vec3(1f, 2f, 3f),
            session.scene.root.children[0]
                .localTransform.position,
        )
        session.stop()
        assertEquals(
            Vec3(1f, 2f, 3f),
            session.scene.root.children[0]
                .localTransform.position,
        )
    }
}
