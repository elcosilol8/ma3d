package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.ecs.Entity
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SceneCodecTest {
    private fun trickyScene(): Scene {
        val scene = Scene("Nivel \"uno\" \\ fin")
        val player =
            SceneNode(
                "Jugador ñandú",
                Transform(
                    position = Vec3(-0.0f, 1.5f, 0.0001f),
                    rotation = Quat(0f, 0.7071068f, 0f, 0.7071068f),
                    scale = Vec3(2f, 1f, 0.5f),
                ),
                Entity(index = 3, generation = 1),
            )
        player.addChild(SceneNode("brazo\nizquierdo", Transform(position = Vec3(0f, -0.0f, 0f))))
        scene.root.addChild(player)
        scene.root.addChild(SceneNode("  con espacios  "))
        return scene
    }

    private fun structure(scene: Scene): List<String> {
        val rows = mutableListOf<String>()
        scene.root.walk { node, depth ->
            val t = node.localTransform
            rows.add(
                "$depth|${node.name}|${t.position}|${t.rotation}|${t.scale}|${node.entity}",
            )
        }
        return rows
    }

    @Test fun `round trip is exact including names entity and negative zero`() {
        val scene = trickyScene()
        val text = SceneCodec.encode(scene)
        val decoded = SceneCodec.decode(text)
        assertEquals(scene.name, decoded.name)
        assertEquals(structure(scene), structure(decoded))
        assertEquals(text, SceneCodec.encode(decoded))
        val position =
            decoded.root.children[0]
                .localTransform.position
        assertEquals((-0.0f).toRawBits(), position.x.toRawBits())
        assertTrue(text.startsWith("ma3d-scene 1\n"))
        assertTrue(text.endsWith("end\n"))
    }

    @Test fun `encoding is deterministic`() {
        val scene = trickyScene()
        assertEquals(SceneCodec.encode(scene), SceneCodec.encode(scene))
        assertEquals(
            SceneCodec.encode(scene),
            SceneCodec.encode(SceneCodec.decode(SceneCodec.encode(scene))),
        )
    }

    @Test fun `comments blank lines and crlf are tolerated on read`() {
        val text = SceneCodec.encode(trickyScene())
        val decorated = "# comentario\r\n\r\n" + text.replace("\n", "\r\n") + "# fin\r\n"
        assertEquals(structure(trickyScene()), structure(SceneCodec.decode(decorated)))
    }

    @Test fun `future version is rejected at line 1`() {
        val text = SceneCodec.encode(trickyScene()).replaceFirst("ma3d-scene 1", "ma3d-scene 99")
        val error = assertFailsWith<SceneFormatException> { SceneCodec.decode(text) }
        assertEquals(1, error.line)
        assertTrue(error.message!!.contains("newer"))
    }

    @Test fun `corrupt transform reports its line`() {
        val lines = SceneCodec.encode(trickyScene()).lines().toMutableList()
        // Line 4 (index 3) is the Player node; break its first position float.
        lines[3] = lines[3].replaceFirst("-0.0", "no-es-numero")
        val error =
            assertFailsWith<SceneFormatException> {
                SceneCodec.decode(lines.joinToString("\n"))
            }
        assertEquals(4, error.line)
    }

    @Test fun `structural corruption reports lines`() {
        val valid = SceneCodec.encode(trickyScene())

        assertFailsWith<SceneFormatException> { SceneCodec.decode("") }
        assertFailsWith<SceneFormatException> { SceneCodec.decode("scene \"x\"\nend\n") }
        assertFailsWith<SceneFormatException> {
            SceneCodec.decode(valid.replace("end\n", ""))
        }
        val afterEnd =
            assertFailsWith<SceneFormatException> {
                SceneCodec.decode(valid + "node 1 \"Extra\" 0.0 0.0 0.0 0.0 0.0 0.0 1.0 1.0 1.0 1.0 -\n")
            }
        assertEquals(valid.lines().size, afterEnd.line)
        assertFailsWith<SceneFormatException> {
            SceneCodec.decode(valid.replaceFirst("scene ", "escena "))
        }
        assertFailsWith<SceneFormatException> {
            SceneCodec.decode(valid.replaceFirst("\"Root\"", "\"Raiz\""))
        }
    }

    @Test fun `depth jump duplicate root nan and zero quat are rejected`() {
        val header = "ma3d-scene 1\nscene \"S\"\n"
        val root = "node 0 \"Root\" 0.0 0.0 0.0 0.0 0.0 0.0 1.0 1.0 1.0 1.0 -\n"
        val jump =
            assertFailsWith<SceneFormatException> {
                SceneCodec.decode(
                    header + root +
                        "node 2 \"Hondo\" 0.0 0.0 0.0 0.0 0.0 0.0 1.0 1.0 1.0 1.0 -\nend\n",
                )
            }
        assertEquals(4, jump.line)
        assertFailsWith<SceneFormatException> {
            SceneCodec.decode(header + root + root + "end\n")
        }
        assertFailsWith<SceneFormatException> {
            SceneCodec.decode(
                header + root +
                    "node 1 \"N\" NaN 0.0 0.0 0.0 0.0 0.0 1.0 1.0 1.0 1.0 -\nend\n",
            )
        }
        assertFailsWith<SceneFormatException> {
            SceneCodec.decode(
                header + root +
                    "node 1 \"N\" 0.0 0.0 0.0 0.0 0.0 0.0 0.0 1.0 1.0 1.0 -\nend\n",
            )
        }
        assertFailsWith<SceneFormatException> {
            SceneCodec.decode(
                header + root +
                    "node 1 \"sin cerrar 0.0 0.0 0.0 0.0 0.0 0.0 1.0 1.0 1.0 1.0 -\nend\n",
            )
        }
    }

    @Test fun `encoding a non-finite transform fails instead of writing garbage`() {
        val scene = Scene("S")
        scene.root.addChild(
            SceneNode("Roto", Transform(position = Vec3(Float.POSITIVE_INFINITY, 0f, 0f))),
        )
        assertFailsWith<IllegalArgumentException> { SceneCodec.encode(scene) }
    }
}
