package dev.ma3d.renderpbr

import dev.ma3d.render.Color
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CpuGpuExecutorTest {
    private class Scene(
        val width: Int = 32,
        val height: Int = 32,
    ) {
        val registry = GpuResourceRegistry()
        val color =
            registry.createTexture(
                TextureDesc(width, height, GpuFormat.RGBA8_UNORM, setOf(TextureUsage.COLOR_ATTACHMENT, TextureUsage.SAMPLED)),
            )
        val depth =
            registry.createTexture(
                TextureDesc(width, height, GpuFormat.DEPTH32_FLOAT, setOf(TextureUsage.DEPTH_ATTACHMENT)),
            )
        val pass =
            registry.createRenderPass(
                RenderPassDesc(listOf(AttachmentDesc(GpuFormat.RGBA8_UNORM), AttachmentDesc(GpuFormat.DEPTH32_FLOAT))),
            )
        val framebuffer = registry.createFramebuffer(pass, listOf(color, depth), width, height)
        val vs = registry.createShader(ShaderModuleDesc(ShaderStage.VERTEX, glslSource = "void main(){}"))
        val fs = registry.createShader(ShaderModuleDesc(ShaderStage.FRAGMENT, glslSource = "void main(){}"))
        val layout = VertexLayout.packed(listOf(GpuFormat.RGB32_FLOAT, GpuFormat.RG32_FLOAT, GpuFormat.RGBA32_FLOAT))

        // Locations: 0 position, 1 uv, 2 color in this layout; executor default reads color at 3,
        // so tests register explicit shaders or use the layout below instead.
        val pipeline =
            registry.createGraphicsPipeline(
                GraphicsPipelineDesc(
                    shaders = mapOf(ShaderStage.VERTEX to vs, ShaderStage.FRAGMENT to fs),
                    vertexLayout = layout,
                    descriptorLayouts = emptyList(),
                    renderPass = pass,
                    raster = RasterState(cullMode = CullMode.NONE),
                    label = "tri",
                ),
            )
        val executor = CpuGpuExecutor(registry)

        init {
            executor.registerShaders(
                "tri",
                CpuVertexShader { attributes, _, _ ->
                    val p = attributes.getValue(0)
                    ShadedVertex(
                        dev.ma3d.math.Vec4(p[0], p[1], p[2], 1f),
                        mapOf("color" to attributes.getValue(2)),
                    )
                },
                CpuFragmentShader { varyings, _, _ ->
                    val c = varyings.getValue("color")
                    Color(c[0], c[1], c[2], c[3])
                },
            )
        }

        fun uploadTriangle(vertices: FloatArray): BufferHandle {
            val buffer = registry.createBuffer(BufferDesc(vertices.size * 4L, setOf(BufferUsage.VERTEX)))
            executor.buffers.writeFloats(buffer, 0, vertices)
            return buffer
        }

        fun frame(
            buffer: BufferHandle,
            vertexCount: Int,
            clear: Color = Color.BLACK,
        ): GpuCommandBuffer =
            GpuCommandBuilder()
                .beginPass(pass, framebuffer, listOf(clear))
                .bindPipeline(pipeline)
                .add(GpuCommand.BindVertexBuffers(0, listOf(buffer)))
                .viewport(width.toFloat(), height.toFloat())
                .scissor(width, height)
                .draw(vertexCount)
                .endPass()
                .build()
    }

    private fun vertex(
        x: Float,
        y: Float,
        z: Float,
        color: Color,
    ): FloatArray = floatArrayOf(x, y, z, 0f, 0f, color.r, color.g, color.b, color.a)

    @Test fun `rasterizes a triangle with interpolated color and depth`() {
        val scene = Scene()
        val buffer =
            scene.uploadTriangle(
                vertex(-0.5f, -0.5f, 0f, Color.RED) +
                    vertex(0.5f, -0.5f, 0f, Color.GREEN) +
                    vertex(0f, 0.5f, 0f, Color.BLUE),
            )
        val report = scene.executor.execute(scene.frame(buffer, 3))
        assertEquals(1, report.drawCalls)
        assertEquals(1, report.trianglesRasterized)
        assertTrue(report.fragmentsShaded > 50, "fragments ${report.fragmentsShaded}")
        val center = scene.executor.textures.texel(scene.color, 16, 16)
        assertTrue(center.r > 0.1f && center.g > 0.1f && center.b > 0.1f, "center $center")
        val corner = scene.executor.textures.texel(scene.color, 0, 0)
        assertEquals(Color.BLACK, corner)
        val depth =
            scene.executor.textures
                .texel(scene.depth, 16, 16)
                .r
        assertTrue(depth in 0.49f..0.51f, "depth $depth")
    }

    @Test fun `depth test keeps the nearer triangle regardless of order`() {
        val scene = Scene()
        val near = vertex(-1f, -1f, -0.5f, Color.RED) + vertex(1f, -1f, -0.5f, Color.RED) + vertex(0f, 1f, -0.5f, Color.RED)
        val far = vertex(-1f, -1f, 0.5f, Color.GREEN) + vertex(1f, -1f, 0.5f, Color.GREEN) + vertex(0f, 1f, 0.5f, Color.GREEN)
        val buffer = scene.uploadTriangle(near + far)
        val report = scene.executor.execute(scene.frame(buffer, 6))
        assertEquals(2, report.trianglesRasterized)
        assertTrue(report.fragmentsDepthRejected > 0)
        val center = scene.executor.textures.texel(scene.color, 16, 16)
        assertTrue(center.r > 0.9f && center.g < 0.1f, "center $center")
    }

    @Test fun `indexed indirect and instanced draws`() {
        val scene = Scene()
        val quad =
            vertex(-0.5f, -0.5f, 0f, Color.WHITE) + vertex(0.5f, -0.5f, 0f, Color.WHITE) +
                vertex(0.5f, 0.5f, 0f, Color.WHITE) + vertex(-0.5f, 0.5f, 0f, Color.WHITE)
        val vertices = scene.uploadTriangle(quad)
        val indices = scene.registry.createBuffer(BufferDesc(24, setOf(BufferUsage.INDEX)))
        val indexData = intArrayOf(0, 1, 2, 0, 2, 3)
        val indexBytes = ByteArray(24)
        indexData.forEachIndexed { i, value ->
            indexBytes[i * 4] = value.toByte()
        }
        scene.executor.buffers.write(indices, 0, indexBytes)
        val indirect = scene.registry.createBuffer(BufferDesc(64, setOf(BufferUsage.INDIRECT)))
        scene.executor.buffers.write(indirect, 0, IndirectIndexedArgs(6, instanceCount = 2).pack())
        val frame =
            GpuCommandBuilder()
                .beginPass(scene.pass, scene.framebuffer, listOf(Color.BLACK))
                .bindPipeline(scene.pipeline)
                .add(GpuCommand.BindVertexBuffers(0, listOf(vertices)))
                .add(GpuCommand.BindIndexBuffer(indices))
                .viewport(32f, 32f)
                .scissor(32, 32)
                .add(GpuCommand.DrawIndirect(indirect, indexed = true, stride = IndirectIndexedArgs.STRIDE_BYTES))
                .endPass()
                .build()
        val report = scene.executor.execute(frame)
        assertEquals(1, report.drawCalls)
        assertEquals(4, report.trianglesRasterized)
        assertTrue(
            scene.executor.textures
                .texel(scene.color, 16, 16)
                .r > 0.9f,
        )
    }

    @Test fun `compute dispatch copies fill and mip generation`() {
        val scene = Scene(16, 16)
        val cs = scene.registry.createShader(ShaderModuleDesc(ShaderStage.COMPUTE, glslSource = "void main(){}"))
        val compute =
            scene.registry.createComputePipeline(
                ComputePipelineDesc(cs, emptyList(), workgroupSize = Triple(4, 4, 1), label = "fill"),
            )
        val storage = scene.registry.createBuffer(BufferDesc(256, setOf(BufferUsage.STORAGE, BufferUsage.TRANSFER_DST)))
        scene.executor.registerComputeKernel("fill") { x, y, _, buffers, _ ->
            buffers.writeFloats(storage, (y * 4 + x) * 4, floatArrayOf((x + y).toFloat()))
        }
        val frame =
            GpuCommandBuilder()
                .bindCompute(compute)
                .dispatch(1, 1)
                .add(GpuCommand.FillBuffer(storage, 128, 16, 0x3F800000))
                .build()
        val report = scene.executor.execute(frame)
        assertEquals(16L, report.computeInvocations)
        assertEquals(6f, scene.executor.buffers.readFloat(storage, (3 * 4 + 3) * 4))
        assertEquals(1f, scene.executor.buffers.readFloat(storage, 128))

        val texture =
            scene.registry.createTexture(
                TextureDesc.fullChain(4, 4, GpuFormat.RGBA8_UNORM, setOf(TextureUsage.SAMPLED, TextureUsage.TRANSFER_DST)),
            )
        scene.executor.textures.clear(texture, Color(0.5f, 0.25f, 0f, 1f))
        scene.executor.execute(GpuCommandBuffer(listOf(GpuCommand.GenerateMipmaps(texture))))
        val mip = scene.executor.textures.texel(texture, 0, 0, mip = 2)
        assertEquals(0.5f, mip.r, 1e-6f)
        val sampled = scene.executor.textures.sample(texture, 0.5f, 0.5f)
        assertEquals(0.25f, sampled.g, 1e-6f)
    }

    @Test fun `alpha blending and scissor are honored`() {
        val scene = Scene(16, 16)
        val translucent = Color(1f, 0f, 0f, 0.5f)
        val tri = vertex(-1f, -1f, 0f, translucent) + vertex(1f, -1f, 0f, translucent) + vertex(0f, 1f, 0f, translucent)
        val buffer = scene.uploadTriangle(tri)
        val blendPipeline =
            scene.registry.createGraphicsPipeline(
                GraphicsPipelineDesc(
                    shaders = mapOf(ShaderStage.VERTEX to scene.vs, ShaderStage.FRAGMENT to scene.fs),
                    vertexLayout = scene.layout,
                    descriptorLayouts = emptyList(),
                    renderPass = scene.pass,
                    blend = BlendState.ALPHA,
                    depthStencil = DepthStencilState(depthTest = false, depthWrite = false),
                    raster = RasterState(cullMode = CullMode.NONE),
                    label = "tri",
                ),
            )
        val frame =
            GpuCommandBuilder()
                .beginPass(scene.pass, scene.framebuffer, listOf(Color(0f, 0f, 1f)))
                .bindPipeline(blendPipeline)
                .add(GpuCommand.BindVertexBuffers(0, listOf(buffer)))
                .viewport(16f, 16f)
                .scissor(8, 16)
                .draw(3)
                .endPass()
                .build()
        scene.executor.execute(frame)
        val inside = scene.executor.textures.texel(scene.color, 4, 12)
        assertTrue(inside.r in 0.45f..0.55f && inside.b in 0.45f..0.55f, "inside $inside")
        val outsideScissor = scene.executor.textures.texel(scene.color, 12, 12)
        assertEquals(Color(0f, 0f, 1f), outsideScissor)
    }

    @Test fun `executor refuses invalid buffers and graph shaders shade pixels`() {
        val scene = Scene(8, 8)
        assertFailsWith<IllegalArgumentException> {
            scene.executor.execute(GpuCommandBuffer(listOf(GpuCommand.Draw(3))))
        }
        val vertexProgram =
            ShaderProgram(
                stage = ShaderStage.VERTEX,
                inputs = listOf(ShaderIo("aPosition", ShaderType.VEC3, 0)),
                outputs = listOf(ShaderIo("vColor", ShaderType.VEC3, 0)),
                body =
                    listOf(
                        ShaderStatement.AssignOutput(
                            "gl_Position",
                            ShaderExpr.Construct(ShaderType.VEC4, listOf(ref("aPosition", ShaderType.VEC3), floatLit(1f))),
                        ),
                        ShaderStatement.AssignOutput("vColor", vec3Lit(0f, 1f, 0f)),
                    ),
            )
        val fragmentProgram =
            ShaderProgram(
                stage = ShaderStage.FRAGMENT,
                inputs = listOf(ShaderIo("vColor", ShaderType.VEC3, 0)),
                outputs = listOf(ShaderIo("outColor", ShaderType.VEC4, 0)),
                body =
                    listOf(
                        ShaderStatement.AssignOutput(
                            "outColor",
                            ShaderExpr.Construct(ShaderType.VEC4, listOf(ref("vColor", ShaderType.VEC3), floatLit(1f))),
                        ),
                    ),
            )
        val (vertexShader, fragmentShader) = CpuGpuExecutor.graphShaders(vertexProgram, fragmentProgram)
        scene.executor.registerShaders("tri", vertexShader, fragmentShader)
        val tri = vertex(-1f, -1f, 0f, Color.WHITE) + vertex(1f, -1f, 0f, Color.WHITE) + vertex(0f, 1f, 0f, Color.WHITE)
        val buffer = scene.uploadTriangle(tri)
        scene.executor.execute(scene.frame(buffer, 3))
        val center = scene.executor.textures.texel(scene.color, 4, 4)
        assertTrue(center.g > 0.9f && center.r < 0.1f, "center $center")
    }
}
