package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.ecs.Entity
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PrefabTest {
    private fun sampleSession(): EditorSession {
        val scene = Scene("Nivel")
        val turret =
            SceneNode(
                "Turret",
                Transform(position = Vec3(5f, 0f, 0f)),
                Entity(index = 4, generation = 0),
            )
        turret.addChild(SceneNode("Barrel"))
        turret.addChild(SceneNode("Base"))
        scene.root.addChild(turret)
        return EditorSession("Demo", scene)
    }

    @Test fun `capture is isolated from later source edits`() {
        val session = sampleSession()
        val turret = session.scene.root.children[0]
        val prefab = session.createPrefab(turret)
        assertEquals("Turret", prefab.name)
        assertEquals(3, prefab.nodeCount)
        assertEquals(listOf("Turret", "Barrel", "Base"), prefab.templateNames())

        session.moveNode(turret, Vec3(100f, 0f, 0f))
        session.deleteNode(turret.children[0])
        assertEquals(listOf("Turret", "Barrel", "Base"), prefab.templateNames())
    }

    @Test fun `instantiation renames deterministically and drops entities`() {
        val session = sampleSession()
        val prefab = session.createPrefab(session.scene.root.children[0])

        val first = session.instantiatePrefab(prefab)
        assertEquals("Turret (2)", first.name)
        assertEquals(listOf("Barrel (2)", "Base (2)"), first.children.map { it.name })
        assertEquals(Vec3(5f, 0f, 0f), first.localTransform.position)
        assertNull(first.entity)
        assertSame(first, session.primarySelection)

        val second = session.instantiatePrefab(prefab)
        assertEquals("Turret (3)", second.name)
        assertEquals(listOf("Barrel (3)", "Base (3)"), second.children.map { it.name })

        val allNames = session.hierarchy().map { it.node.name }
        assertEquals(allNames.size, allNames.toSet().size)
    }

    @Test fun `instances are independent and instantiation is undoable`() {
        val session = sampleSession()
        val prefab = session.createPrefab(session.scene.root.children[0])
        val first = session.instantiatePrefab(prefab)
        val second = session.instantiatePrefab(prefab)

        session.moveNode(first, Vec3(0f, 9f, 0f))
        assertEquals(Vec3(5f, 9f, 0f), first.localTransform.position)
        assertEquals(Vec3(5f, 0f, 0f), second.localTransform.position)
        assertEquals(
            Vec3(5f, 0f, 0f),
            session.scene.root.children[0]
                .localTransform.position,
        )

        session.undo() // undo move
        session.undo() // undo second instantiation
        assertEquals(
            listOf("Turret", "Turret (2)"),
            session.scene.root.children
                .map { it.name },
        )
        session.redo()
        assertEquals(
            listOf("Turret", "Turret (2)", "Turret (3)"),
            session.scene.root.children
                .map { it.name },
        )
        assertTrue(session.containsNode(second))
    }

    @Test fun `instantiating into a fresh scene keeps original names`() {
        val source = sampleSession()
        val prefab = source.createPrefab(source.scene.root.children[0])
        val target = EditorSession("Otro", Scene("Vacia"))
        val instance = target.instantiatePrefab(prefab)
        assertEquals("Turret", instance.name)
        assertEquals(listOf("Barrel", "Base"), instance.children.map { it.name })
    }
}
