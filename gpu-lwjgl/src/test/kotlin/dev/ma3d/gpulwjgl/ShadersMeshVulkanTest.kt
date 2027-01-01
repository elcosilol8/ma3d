package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import dev.ma3d.render.Mesh
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.IndexType
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.ShaderStage
import org.lwjgl.vulkan.VK10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class ShadersMeshVulkanTest {
    @Test
    public fun builtinShadersValidate() {
        for (program in BuiltinProgram.entries) {
            val vertex = GlslShaders.sourceFor(program, ShaderStage.VERTEX)
            val fragment = GlslShaders.sourceFor(program, ShaderStage.FRAGMENT)
            assertEquals(
                emptyList(),
                GlslReflector.validate(vertex, ShaderStage.VERTEX),
                "$program vertex problems",
            )
            assertEquals(
                emptyList(),
                GlslReflector.validate(fragment, ShaderStage.FRAGMENT),
                "$program fragment problems",
            )
            assertEquals(GlVersion(3, 3), GlslPreprocessor.declaredVersion(vertex))
        }
    }

    @Test
    public fun pbrReflectionFindsUniformsAndAttributes() {
        val reflection =
            GlslReflector.reflectProgram(GlslShaders.PBR_VERTEX, GlslShaders.PBR_FRAGMENT)
        assertTrue(reflection.hasUniform("uModel"))
        assertTrue(reflection.hasUniform("uAlbedoMap"))
        assertEquals(4, reflection.uniform("uLightDir")?.arraySize)
        assertEquals("vec3", reflection.uniform("uLightDir")?.type)
        assertEquals(listOf("uAlbedoMap", "uShadowAtlas"), reflection.samplers.map { it.name })
        assertEquals(listOf(0, 1, 2, 3, 4), reflection.attributes.map { it.location })
        assertEquals(listOf("fragColor"), reflection.outputs)
    }

    @Test
    public fun preprocessorInjectsDefinesAfterVersion() {
        val source = GlslPreprocessor.withDefines(GlslShaders.PBR_FRAGMENT, mapOf("MAX_LIGHTS" to "4", "DEBUG" to ""))
        val lines = source.lines()
        assertEquals("#version 330 core", lines[0])
        assertTrue(lines[1].startsWith("#define DEBUG"))
        assertTrue(lines[2].startsWith("#define MAX_LIGHTS 4"))
        assertFailsWith<IllegalArgumentException> {
            GlslPreprocessor.withDefines(GlslShaders.PBR_FRAGMENT, mapOf("not valid!" to "1"))
        }
        val noVersion = GlslPreprocessor.ensureVersion("void main() {}")
        assertTrue(noVersion.startsWith("#version 330 core"))
    }

    @Test
    public fun reflectorValidationCatchesProblems() {
        val bad = "uniform vec3 uColor;\nuniform float uColor;\n"
        val problems = GlslReflector.validate(bad, ShaderStage.FRAGMENT)
        assertTrue(problems.any { it.contains("#version") })
        assertTrue(problems.any { it.contains("main") })
        assertTrue(problems.any { it.contains("conflicting") })
        assertTrue(problems.any { it.contains("no output") })
    }

    @Test
    public fun vertexPackingLayout() {
        val mesh = Mesh.cube(size = 2f)
        val packed = PackedMesh.of(mesh)
        assertEquals(mesh.vertices.size, packed.vertexCount)
        assertEquals(mesh.indices.size, packed.indexCount)
        assertEquals(IndexType.UINT16, packed.indexType)
        assertEquals(mesh.vertices.size * VertexPacking.BYTES_PER_VERTEX, packed.vertexBytes.size)
        assertEquals(mesh.indices.size * 2, packed.indexBytes.size)
        assertEquals(60, VertexPacking.STANDARD_LAYOUT.stride)
        assertEquals(
            listOf(0, 12, 24, 32, 44),
            VertexPacking.STANDARD_LAYOUT.attributes.map { it.offsetBytes },
        )
        // First vertex position round-trips through the packed floats.
        val floats = VertexPacking.packVertices(mesh.vertices)
        assertEquals(mesh.vertices[0].position.x, floats[0])
        assertEquals(mesh.vertices[0].position.y, floats[1])
        assertEquals(mesh.vertices[0].color.a, floats[14])
    }

    @Test
    public fun indexTypeSelection() {
        assertEquals(IndexType.UINT16, VertexPacking.indexTypeFor(65536))
        assertEquals(IndexType.UINT32, VertexPacking.indexTypeFor(65537))
        val bytes = VertexPacking.packIndices(listOf(0, 1, 65535), IndexType.UINT16)
        assertEquals(6, bytes.size)
        assertFailsWith<IllegalArgumentException> {
            VertexPacking.packIndices(listOf(65536), IndexType.UINT16)
        }
    }

    @Test
    public fun matrixColumnMajorConversion() {
        val translation = Mat4.translation(Vec3(1f, 2f, 3f))
        val columnMajor = VertexPacking.matrixColumnMajor(translation)
        // Translation lives in the last column: indices 12,13,14.
        assertEquals(1f, columnMajor[12])
        assertEquals(2f, columnMajor[13])
        assertEquals(3f, columnMajor[14])
        assertEquals(1f, columnMajor[15])
    }

    @Test
    public fun normalMatrixHandlesNonUniformScale() {
        val model = Mat4.scale(Vec3(2f, 1f, 1f))
        val normal = VertexPacking.normalMatrixColumnMajor(model)
        // Inverse-transpose of diag(2,1,1) is diag(0.5,1,1), column-major.
        assertEquals(0.5f, normal[0], 0.0001f)
        assertEquals(1f, normal[4], 0.0001f)
        assertEquals(1f, normal[8], 0.0001f)
        val identity = VertexPacking.normalMatrixColumnMajor(Mat4.IDENTITY)
        assertEquals(1f, identity[0])
        assertEquals(0f, identity[1], 0.0001f)
    }

    @Test
    public fun std140LayoutRules() {
        val (offsets, size) =
            Std140Writer.layout(
                listOf(
                    Triple("view", "mat4", 1),
                    Triple("cameraPos", "vec3", 1),
                    Triple("exposure", "float", 1),
                    Triple("lights", "vec3", 4),
                    Triple("count", "int", 1),
                ),
            )
        assertEquals(0, offsets["view"])
        assertEquals(64, offsets["cameraPos"])
        // float packs into the vec3's tail slot.
        assertEquals(76, offsets["exposure"])
        assertEquals(80, offsets["lights"])
        // Array of 4 vec3 strides 16 each.
        assertEquals(80 + 64, offsets["count"])
        assertEquals(160, size)

        val writer = Std140Writer(160)
        writer.putVec3(64, Vec3(1f, 2f, 3f))
        writer.putFloat(76, 2.5f)
        writer.putVec3Array(80, listOf(Vec3(0f, 1f, 0f), Vec3(1f, 0f, 0f)))
        val bytes = writer.bytes()
        val buffer =
            java.nio.ByteBuffer
                .wrap(bytes)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(1f, buffer.getFloat(64))
        assertEquals(2.5f, buffer.getFloat(76))
        assertEquals(1f, buffer.getFloat(80 + 4))
        // Second array element starts 16 bytes later, not 12.
        assertEquals(1f, buffer.getFloat(96))
        assertFailsWith<IllegalArgumentException> { writer.putVec3(68, Vec3.ZERO) }
        assertFailsWith<IllegalArgumentException> { Std140Writer(24) }
    }

    @Test
    public fun demoSceneShape() {
        val scene = PbrScene.demo()
        assertEquals(5, scene.instances.size)
        assertEquals(2, scene.lights.size)
        assertTrue(scene.totalTriangles > 1000)
        assertTrue(scene.instances.any { it.albedoMap != null })
        assertTrue(scene.instances.any { it.material.metallic == 1f })
        assertTrue(scene.instances.any { it.material.emissive.length() > 0f })
        val directions = scene.packedLightDirections()
        assertEquals(PbrScene.MAX_LIGHTS * 3, directions.size)
        // Unused light slots are zero.
        assertEquals(0f, directions[6])
        val colors = scene.packedLightColors()
        assertTrue(colors[0] > 0f)
        assertFailsWith<IllegalArgumentException> {
            PbrScene(lights = List(5) { dev.ma3d.renderpbr.DirectionalLight(Vec3.UP) })
        }
    }

    @Test
    public fun cameraViewMatrix() {
        val camera = PbrCamera(position = Vec3(0f, 0f, 5f), target = Vec3.ZERO)
        val view = camera.viewMatrix()
        val originInView = view.transformPoint(Vec3.ZERO)
        assertEquals(0f, originInView.x, 0.001f)
        assertEquals(0f, originInView.y, 0.001f)
        assertEquals(-5f, originInView.z, 0.001f)
        val cameraInView = view.transformPoint(camera.position)
        assertEquals(0f, cameraInView.length(), 0.001f)
    }

    @Test
    public fun vulkanFormatAndUsageMapping() {
        assertEquals(VK10.VK_FORMAT_R8G8B8A8_SRGB, VulkanMapping.format(GpuFormat.RGBA8_SRGB))
        assertEquals(VK10.VK_FORMAT_D32_SFLOAT, VulkanMapping.format(GpuFormat.DEPTH32_FLOAT))
        assertEquals(VK10.VK_FORMAT_BC7_UNORM_BLOCK, VulkanMapping.format(GpuFormat.BC7_RGBA))
        for (format in GpuFormat.entries) {
            assertTrue(VulkanMapping.format(format) != VK10.VK_FORMAT_UNDEFINED, "$format")
        }
        val usage = VulkanMapping.bufferUsage(setOf(BufferUsage.VERTEX, BufferUsage.TRANSFER_DST))
        assertTrue(usage and VK10.VK_BUFFER_USAGE_VERTEX_BUFFER_BIT != 0)
        assertTrue(usage and VK10.VK_BUFFER_USAGE_TRANSFER_DST_BIT != 0)
        assertTrue(usage and VK10.VK_BUFFER_USAGE_INDEX_BUFFER_BIT == 0)
        val hostCoherent = VulkanMapping.memoryProperties(MemoryKind.HOST_COHERENT)
        assertTrue(hostCoherent and VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT != 0)
        assertTrue(hostCoherent and VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT != 0)
        assertEquals("VK_ERROR_INCOMPATIBLE_DRIVER", VulkanMapping.resultName(VK10.VK_ERROR_INCOMPATIBLE_DRIVER))
        assertEquals(
            VulkanMapping.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
            VulkanMapping.imageLayout(dev.ma3d.renderpbr.ResourceState.PRESENT),
        )
    }

    @Test
    public fun vulkanDeviceScoring() {
        fun device(
            type: VulkanDeviceType,
            heapGiB: Long,
            graphics: Boolean = true,
            swapchain: Boolean = true,
        ): VulkanDeviceInfo =
            VulkanDeviceInfo(
                name = type.name,
                type = type,
                apiVersion = VulkanVersion(1, 3, 0),
                vendorId = 0,
                deviceId = 0,
                driverVersion = 0,
                queueFamilies = listOf(VulkanQueueFamily(0, 1, graphics, graphics, graphics, false, 64)),
                memoryHeapBytes = listOf(heapGiB * 1024 * 1024 * 1024),
                deviceLocalHeapBytes = heapGiB * 1024 * 1024 * 1024,
                maxImageDimension2D = 16384,
                maxUniformBufferRange = 65536,
                extensions = if (swapchain) setOf("VK_KHR_swapchain") else emptySet(),
            )

        val discrete = device(VulkanDeviceType.DISCRETE_GPU, 8)
        val integrated = device(VulkanDeviceType.INTEGRATED_GPU, 2)
        val cpu = device(VulkanDeviceType.CPU, 4)
        val broken = device(VulkanDeviceType.DISCRETE_GPU, 16, graphics = false)
        assertTrue(VulkanMapping.scoreDevice(discrete) > VulkanMapping.scoreDevice(integrated))
        assertTrue(VulkanMapping.scoreDevice(integrated) > VulkanMapping.scoreDevice(cpu))
        assertEquals(-1, VulkanMapping.scoreDevice(broken))
        assertEquals(discrete, VulkanMapping.selectDevice(listOf(cpu, broken, integrated, discrete)))
        assertEquals(cpu, VulkanMapping.selectDevice(listOf(cpu)))
        assertEquals(null, VulkanMapping.selectDevice(listOf(broken)))
        assertEquals(null, VulkanMapping.selectDevice(emptyList()))
    }

    @Test
    public fun vulkanMemoryTypeSelection() {
        val types =
            listOf(
                VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_CACHED_BIT,
            )
        val hostCoherent =
            VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
        assertEquals(1, VulkanMapping.findMemoryType(0b111, hostCoherent, types))
        assertEquals(0, VulkanMapping.findMemoryType(0b111, VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, types))
        // Filter excludes the only matching type.
        assertEquals(-1, VulkanMapping.findMemoryType(0b101, hostCoherent, types))
        assertEquals(-1, VulkanMapping.findMemoryType(0, 0, types))
    }
}
