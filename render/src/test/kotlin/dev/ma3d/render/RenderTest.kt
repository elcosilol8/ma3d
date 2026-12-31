package dev.ma3d.render

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Mat4
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RenderTest {
    private fun camera(): Camera =
        Camera(
            position = Vec3.ZERO,
            viewMatrix = Mat4.IDENTITY,
            projectionMatrix = Mat4.IDENTITY,
        )

    @Test fun `headless renderer records frames and draws`() {
        val renderer = HeadlessRenderer()
        val list =
            DrawListBuilder()
                .add(MeshId(1), MaterialId(1), Mat4.IDENTITY)
                .add(MeshId(2), MaterialId(1), Mat4.translation(Vec3.UNIT_X))
                .build()
        renderer.submit(FrameSubmission(0, camera(), Color.BLACK, list))
        renderer.submit(FrameSubmission(1, camera(), Color.BLACK, DrawList(emptyList())))
        assertEquals(2, renderer.submittedFrameCount)
        assertEquals(2, renderer.totalDrawCommands)
        assertEquals(1L, renderer.lastFrame()?.frameIndex)
        renderer.clear()
        assertEquals(0, renderer.submittedFrameCount)
    }

    @Test fun `draw list sort is stable by sort key`() {
        val list =
            DrawList(
                listOf(
                    DrawCommand(MeshId(1), MaterialId(0), Mat4.IDENTITY, sortKey = 2),
                    DrawCommand(MeshId(2), MaterialId(0), Mat4.IDENTITY, sortKey = 1),
                    DrawCommand(MeshId(3), MaterialId(0), Mat4.IDENTITY, sortKey = 1),
                ),
            )
        assertEquals(listOf(2L, 3L, 1L), list.sorted().commands.map { it.mesh.value })
    }

    @Test fun `scene extractor uses world matrices in traversal order`() {
        val scene = Scene("s")
        val parent = SceneNode("parent", Transform(position = Vec3(5f, 0f, 0f)))
        val cube = SceneNode("cube", Transform(position = Vec3(0f, 1f, 0f)))
        scene.root.addChild(parent)
        parent.addChild(cube)
        scene.root.addChild(SceneNode("decoration"))
        val list = SceneExtractor.extract(scene, mapOf("cube" to MeshId(7)))
        assertEquals(1, list.size)
        assertEquals(Vec3(5f, 1f, 0f), list.commands[0].modelMatrix.transformPoint(Vec3.ZERO))
    }

    @Test fun `color clamp and lerp`() {
        assertEquals(Color(1f, 0f, 0.5f, 1f), Color(2f, -1f, 0.5f).clamped())
        val mid = Color.BLACK.lerp(Color.WHITE, 0.5f)
        assertTrue(mid.r == 0.5f && mid.g == 0.5f && mid.b == 0.5f)
    }
}
