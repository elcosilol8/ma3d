package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.SpirvEnum
import dev.ma3d.renderpbr.SpirvOp
import dev.ma3d.renderpbr.SpirvParser
import dev.ma3d.renderpbr.SpirvValidator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The hand-assembled SPIR-V modules: structural validity, entry points,
 * block decorations with exact offsets, and interface locations matching
 * the vertex layout. These are the properties a real driver checks; if
 * they hold here, lavapipe pipeline creation is the only remaining risk.
 */
public class VulkanSpirvTest {
    private fun decorations(words: IntArray): List<Triple<Int, Int, List<Int>>> =
        SpirvParser
            .parse(words)
            .filter { it.opcode == SpirvOp.DECORATE }
            .map { Triple(it.operands[0], it.operands[1], it.operands.drop(2)) }

    private fun memberDecorations(words: IntArray): List<List<Int>> =
        SpirvParser
            .parse(words)
            .filter { it.opcode == SpirvOp.MEMBER_DECORATE }
            .map { it.operands.toList() }

    @Test
    public fun pbrModulesValidate() {
        for (api in listOf(VulkanVersion(1, 0, 0), VulkanVersion(1, 1, 0), VulkanVersion(1, 3, 0))) {
            val vertex = VulkanShaders.pbrVertex(api)
            val fragment = VulkanShaders.pbrFragment(api)
            assertEquals(emptyList(), VulkanShaders.validate(vertex), "vertex $api")
            assertEquals(emptyList(), VulkanShaders.validate(fragment), "fragment $api")
            assertEquals(listOf("main"), SpirvParser.entryPointNames(vertex))
            assertEquals(listOf("main"), SpirvParser.entryPointNames(fragment))
            assertEquals(VulkanShaderLayout.spirvVersionWord(api), vertex[1])
            assertEquals(SpirvEnum.MAGIC, fragment[0])
        }
    }

    @Test
    public fun triangleModulesValidate() {
        assertEquals(emptyList(), VulkanShaders.validate(VulkanShaders.triangleVertex()))
        assertEquals(emptyList(), VulkanShaders.validate(VulkanShaders.triangleFragment()))
        assertEquals(
            emptyList(),
            SpirvValidator.validate(VulkanShaders.triangleVertex(VulkanVersion(1, 3, 0))),
        )
    }

    @Test
    public fun spirvVersionSelection() {
        assertEquals(0x00010000, VulkanShaderLayout.spirvVersionWord(VulkanVersion(1, 0, 0)))
        assertEquals(0x00010300, VulkanShaderLayout.spirvVersionWord(VulkanVersion(1, 1, 0)))
        assertEquals(0x00010500, VulkanShaderLayout.spirvVersionWord(VulkanVersion(1, 2, 0)))
        assertEquals(0x00010600, VulkanShaderLayout.spirvVersionWord(VulkanVersion(1, 3, 0)))
        assertEquals(0x00010600, VulkanShaderLayout.spirvVersionWord(VulkanVersion(1, 4, 0)))
    }

    @Test
    public fun uniformBlockDecorations() {
        val words = VulkanShaders.pbrFragment()
        val memberDecorations = memberDecorations(words)
        // Member offsets of the uniform block match the shared layout.
        val offsets =
            memberDecorations
                .filter { it[2] == SpirvEnum.DECORATION_OFFSET }
                .map { it[3] }
        assertTrue(VulkanShaderLayout.OFFSET_VIEW_PROJECTION in offsets)
        assertTrue(VulkanShaderLayout.OFFSET_CAMERA_POSITION in offsets)
        assertTrue(VulkanShaderLayout.OFFSET_LIGHT_DIRECTIONS in offsets)
        assertTrue(VulkanShaderLayout.OFFSET_LIGHT_COLORS in offsets)
        assertTrue(VulkanShaderLayout.OFFSET_AMBIENT_SKY in offsets)
        assertTrue(VulkanShaderLayout.OFFSET_MISC in offsets)
        assertTrue(VulkanShaderLayout.PUSH_OFFSET_ALBEDO in offsets)
        assertTrue(VulkanShaderLayout.PUSH_OFFSET_EMISSIVE in offsets)
        // MatrixStride + ColMajor on the matrix members: view-projection,
        // view, shadow matrices (uniform) and model (push).
        val matrixStrides = memberDecorations.filter { it[2] == 7 }
        assertEquals(4, matrixStrides.size)
        assertTrue(matrixStrides.all { it[3] == 16 })
        assertEquals(4, memberDecorations.count { it[2] == 5 })
        // Block decoration on uniform, push and both cluster SSBOs;
        // ArrayStride on the light arrays.
        val decorations = decorations(words)
        assertEquals(4, decorations.count { it.second == SpirvEnum.DECORATION_BLOCK })
        assertTrue(decorations.any { it.second == 6 && it.third == listOf(16) })
        // Descriptor bindings: uniform, texture, cluster lights SSBO,
        // cluster indices SSBO and shadow atlas sampler.
        val bindings =
            decorations.filter { it.second == SpirvEnum.DECORATION_BINDING }.map { it.third.first() }
        assertEquals(setOf(0, 1, 2, 3, 4), bindings.toSet())
        val sets =
            decorations.filter { it.second == SpirvEnum.DECORATION_DESCRIPTOR_SET }.map { it.third.first() }
        assertTrue(sets.all { it == 0 })
    }

    @Test
    public fun vertexInterfaceLocations() {
        val words = VulkanShaders.pbrVertex()
        val locations =
            decorations(words)
                .filter { it.second == SpirvEnum.DECORATION_LOCATION }
                .map { it.third.first() }
                .sorted()
        // Inputs 0..4 (standard layout) and outputs 0..3.
        assertEquals(listOf(0, 0, 1, 1, 2, 2, 3, 3, 4), locations)
        val builtIns =
            decorations(words).filter { it.second == SpirvEnum.DECORATION_BUILT_IN }
        assertEquals(1, builtIns.size)
        assertEquals(SpirvEnum.BUILT_IN_POSITION, builtIns[0].third.first())
    }

    @Test
    public fun fragmentInterfaceAndExecutionMode() {
        val words = VulkanShaders.pbrFragment()
        val locations =
            decorations(words)
                .filter { it.second == SpirvEnum.DECORATION_LOCATION }
                .map { it.third.first() }
                .sorted()
        assertEquals(listOf(0, 0, 1, 2, 3), locations)
        val modes =
            SpirvParser
                .parse(words)
                .filter { it.opcode == SpirvOp.EXECUTION_MODE }
                .map { it.operands[1] }
        assertEquals(listOf(SpirvEnum.MODE_ORIGIN_UPPER_LEFT), modes)
        // The fragment shader samples the albedo map and uses GLSL.std.450.
        val opcodes = SpirvParser.parse(words).map { it.opcode }
        assertTrue(SpirvOp.IMAGE_SAMPLE_IMPLICIT_LOD in opcodes)
        assertTrue(SpirvOp.EXT_INST in opcodes)
        assertTrue(SpirvOp.EXT_INST_IMPORT in opcodes)
    }

    @Test
    public fun assemblerRejectsNothingItEmits() {
        // A minimal module through the raw assembler validates too.
        val module = SpirvAssembler()
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        val vec4 = module.typeVector(module.typeFloat(), 4)
        val out = module.globalVariable(SpirvEnum.STORAGE_OUTPUT, vec4, "outColor")
        module.decorate(out, SpirvEnum.DECORATION_LOCATION, 0)
        val function = module.function("main")
        module.entryPoint(SpirvEnum.EXEC_FRAGMENT, function.functionId, "main", listOf(out))
        module.executionMode(function.functionId, SpirvEnum.MODE_ORIGIN_UPPER_LEFT)
        function.label()
        val one = module.constantFloat(1f)
        val color = function.construct(vec4, listOf(one, one, one, one))
        function.store(out, color)
        function.returnVoid()
        function.finish()
        val words = module.build()
        assertEquals(emptyList(), SpirvValidator.validate(words))
        assertEquals(listOf("main"), SpirvParser.entryPointNames(words))
    }

    @Test
    public fun uniformPackingOffsets() {
        val scene = PbrScene.demo()
        val bytes = VulkanUniformPacking.packScene(scene, aspect = 16f / 9f, encodeSrgbInShader = true)
        assertEquals(VulkanShaderLayout.UNIFORM_BLOCK_BYTES, bytes.size)
        val buffer =
            java.nio.ByteBuffer
                .wrap(bytes)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        // Camera position + exposure at OFFSET_CAMERA_POSITION.
        assertEquals(scene.camera.position.x, buffer.getFloat(VulkanShaderLayout.OFFSET_CAMERA_POSITION))
        assertEquals(scene.exposure, buffer.getFloat(VulkanShaderLayout.OFFSET_CAMERA_POSITION + 12))
        // Light count and sRGB flag in misc.
        assertEquals(
            scene.lights.size.toFloat(),
            buffer.getFloat(VulkanShaderLayout.OFFSET_MISC),
        )
        assertEquals(1f, buffer.getFloat(VulkanShaderLayout.OFFSET_MISC + 8))
        val linear = VulkanUniformPacking.packScene(scene, aspect = 1f, encodeSrgbInShader = false)
        val linearBuffer =
            java.nio.ByteBuffer
                .wrap(linear)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(0f, linearBuffer.getFloat(VulkanShaderLayout.OFFSET_MISC + 8))
        // First light direction is normalized.
        val dx = buffer.getFloat(VulkanShaderLayout.OFFSET_LIGHT_DIRECTIONS)
        val dy = buffer.getFloat(VulkanShaderLayout.OFFSET_LIGHT_DIRECTIONS + 4)
        val dz = buffer.getFloat(VulkanShaderLayout.OFFSET_LIGHT_DIRECTIONS + 8)
        assertEquals(1f, kotlin.math.sqrt(dx * dx + dy * dy + dz * dz), 0.001f)
    }

    @Test
    public fun pushConstantPacking() {
        val scene = PbrScene.demo()
        val instance = scene.instances.first()
        val bytes = VulkanUniformPacking.packPushConstants(instance)
        assertEquals(VulkanShaderLayout.PUSH_CONSTANT_BYTES, bytes.size)
        assertTrue(bytes.size <= 128, "push constants must fit the guaranteed 128 bytes")
        val buffer =
            java.nio.ByteBuffer
                .wrap(bytes)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(
            instance.material.albedo.r,
            buffer.getFloat(VulkanShaderLayout.PUSH_OFFSET_ALBEDO),
        )
        assertEquals(
            instance.material.metallic,
            buffer.getFloat(VulkanShaderLayout.PUSH_OFFSET_MATERIAL),
        )
        assertEquals(
            if (instance.albedoMap != null) 1f else 0f,
            buffer.getFloat(VulkanShaderLayout.PUSH_OFFSET_MATERIAL + 8),
        )
        // Model matrix translation column lands at offset 48 (column-major).
        assertEquals(
            instance.modelMatrix[0, 3],
            buffer.getFloat(VulkanShaderLayout.PUSH_OFFSET_MODEL + 48),
        )
    }

    /** Global variable ids (before OpFunction) and their storage classes. */
    private fun globalVariables(words: IntArray): Map<Int, Int> {
        val globals = mutableMapOf<Int, Int>()
        for (instruction in SpirvParser.parse(words)) {
            if (instruction.opcode == SpirvOp.FUNCTION) break
            if (instruction.opcode == SpirvOp.VARIABLE) {
                globals[instruction.operands[1]] = instruction.operands[2]
            }
        }
        return globals
    }

    private fun entryInterface(words: IntArray): List<Int> {
        val entry = SpirvParser.parse(words).first { it.opcode == SpirvOp.ENTRY_POINT }
        return VulkanShaders.entryInterfaceIds(entry.operands)
    }

    private fun allModules(api: VulkanVersion): Map<String, IntArray> =
        mapOf(
            "pbrVertex" to VulkanShaders.pbrVertex(api),
            "pbrFragment" to VulkanShaders.pbrFragment(api),
            "triangleVertex" to VulkanShaders.triangleVertex(api),
            "triangleFragment" to VulkanShaders.triangleFragment(api),
            "computeGradient" to VulkanComputeShaders.gradient(api),
        )

    @Test
    public fun entryPointInterfaceListsAllGlobals() {
        // Regression for the wave-4 lavapipe failures: SPIR-V 1.4+
        // (Vulkan 1.2/1.3 devices) requires OpEntryPoint to list every
        // global variable, uniform/push/sampler included. Omitting them
        // made vkCreateShaderModule fail on Mesa for every shader-using
        // test while image upload (no shaders) passed.
        for (api in listOf(VulkanVersion(1, 2, 0), VulkanVersion(1, 3, 0))) {
            for ((name, words) in allModules(api)) {
                assertEquals(
                    globalVariables(words).keys,
                    entryInterface(words).toSet(),
                    "$name at $api must list all globals in the entry interface",
                )
                assertEquals(emptyList(), VulkanShaders.validate(words), "$name at $api")
            }
        }
        // Pre-1.4 SPIR-V allows only Input/Output in the interface; the
        // assembler filters the complete list down to the legal subset.
        for (api in listOf(VulkanVersion(1, 0, 0), VulkanVersion(1, 1, 0))) {
            for ((name, words) in allModules(api)) {
                val globals = globalVariables(words)
                val expected =
                    globals
                        .filterValues {
                            it == SpirvEnum.STORAGE_INPUT || it == SpirvEnum.STORAGE_OUTPUT
                        }.keys
                assertEquals(expected, entryInterface(words).toSet(), "$name at $api")
                assertEquals(emptyList(), VulkanShaders.validate(words), "$name at $api")
            }
        }
    }

    @Test
    public fun validateRejectsIncompleteEntryInterface() {
        // Mangle one interface id into a duplicate: the omitted global
        // must be reported by validate() before a driver ever sees it.
        val words = VulkanShaders.pbrVertex(VulkanVersion(1, 3, 0))
        val entry = SpirvParser.parse(words).first { it.opcode == SpirvOp.ENTRY_POINT }
        val interfaceIds = VulkanShaders.entryInterfaceIds(entry.operands)
        val mangled = words.copyOf()
        // Last interface word in the instruction duplicates the first id.
        mangled[entry.wordOffset + entry.operands.size] = interfaceIds.first()
        val errors = VulkanShaders.validate(mangled)
        assertTrue(errors.any { "interface omits" in it }, "errors=$errors")
    }

    @Test
    public fun triangleFragmentDeclaresNoDescriptorBlock() {
        // Its pipeline layout has no descriptor sets, so the module must
        // not declare a uniform block demanding a set-0 binding.
        val words = VulkanShaders.triangleFragment(VulkanVersion(1, 3, 0))
        val decorations = decorations(words)
        assertTrue(decorations.none { it.second == SpirvEnum.DECORATION_DESCRIPTOR_SET })
        assertTrue(decorations.none { it.second == SpirvEnum.DECORATION_BINDING })
        assertTrue(globalVariables(words).values.none { it == SpirvEnum.STORAGE_UNIFORM })
        assertTrue(globalVariables(words).values.any { it == SpirvEnum.STORAGE_PUSH_CONSTANT })
    }

    @Test
    public fun computeShaderTypes() {
        val words = VulkanComputeShaders.gradient(VulkanVersion(1, 3, 0))
        val instructions = SpirvParser.parse(words)
        // Storage image: Depth operand 2 ("no indication"), Sampled=2,
        // format Rgba8.
        val imageType = instructions.first { it.opcode == SpirvOp.TYPE_IMAGE }
        assertEquals(
            listOf(SpirvEnum.DIM_2D, 2, 0, 0, 2, VulkanComputeShaders.IMAGE_FORMAT_RGBA8),
            imageType.operands.drop(2),
        )
        // gl_GlobalInvocationID is uvec3: an unsigned int type exists and
        // the id is converted with OpConvertUToF, never OpConvertSToF.
        val intTypes = instructions.filter { it.opcode == SpirvOp.TYPE_INT }
        assertTrue(intTypes.any { it.operands[2] == 0 }, "unsigned int type missing: $intTypes")
        val opcodes = instructions.map { it.opcode }
        assertTrue(SpirvOp.CONVERT_U_TO_F in opcodes)
        assertTrue(SpirvOp.CONVERT_S_TO_F !in opcodes)
        // OpImageWrite is opcode 99 and OpImageRead is 98; emitting 98
        // for a write is what made lavapipe/MoltenVK reject the compute
        // pipeline in wave 4. render-pbr's table now agrees.
        assertTrue(SpirvOp.IMAGE_WRITE in opcodes)
        assertTrue(SpirvOp.IMAGE_READ !in opcodes)
    }

    @Test
    public fun computeStorageFormatNegotiation() {
        // Rgba8 storage requires the extended-formats feature *and* the
        // StorageImageExtendedFormats capability in the module; without
        // either, the mandatory Rgba16f format is the fallback. This is
        // the wave-4 lavapipe compute failure: format properties alone
        // reported STORAGE_IMAGE, but pipeline creation was rejected.
        val rgba8 =
            VulkanComputeShaders.gradient(
                VulkanVersion(1, 3, 0),
                VulkanComputeShaders.IMAGE_FORMAT_RGBA8,
            )
        val rgba8Caps =
            SpirvParser
                .parse(rgba8)
                .filter { it.opcode == SpirvOp.CAPABILITY }
                .map { it.operands[0] }
        assertTrue(
            VulkanComputeShaders.CAPABILITY_STORAGE_IMAGE_EXTENDED_FORMATS in rgba8Caps,
            "Rgba8 gradient must declare StorageImageExtendedFormats: $rgba8Caps",
        )
        assertEquals(emptyList(), VulkanShaders.validate(rgba8))

        val rgba16f =
            VulkanComputeShaders.gradient(
                VulkanVersion(1, 3, 0),
                VulkanComputeShaders.IMAGE_FORMAT_RGBA16F,
            )
        val imageType =
            SpirvParser.parse(rgba16f).first { it.opcode == SpirvOp.TYPE_IMAGE }
        assertEquals(VulkanComputeShaders.IMAGE_FORMAT_RGBA16F, imageType.operands.last())
        assertEquals(emptyList(), VulkanShaders.validate(rgba16f))

        // Mandatory Rgba16f is preferred: lavapipe rejected Rgba8
        // compute pipeline creation in CI despite the feature.
        assertEquals(
            org.lwjgl.vulkan.VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
            VulkanCompute.chooseStorageFormat(
                rgba8StorageAndTransfer = true,
                extendedFormatsEnabled = true,
                rgba16fStorageAndTransfer = true,
            ),
        )
        assertEquals(
            org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM,
            VulkanCompute.chooseStorageFormat(
                rgba8StorageAndTransfer = true,
                extendedFormatsEnabled = true,
                rgba16fStorageAndTransfer = false,
            ),
        )
        assertEquals(
            org.lwjgl.vulkan.VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
            VulkanCompute.chooseStorageFormat(
                rgba8StorageAndTransfer = true,
                extendedFormatsEnabled = false,
                rgba16fStorageAndTransfer = true,
            ),
        )
        assertEquals(
            org.lwjgl.vulkan.VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
            VulkanCompute.chooseStorageFormat(
                rgba8StorageAndTransfer = false,
                extendedFormatsEnabled = true,
                rgba16fStorageAndTransfer = true,
            ),
        )
        assertEquals(
            null,
            VulkanCompute.chooseStorageFormat(
                rgba8StorageAndTransfer = false,
                extendedFormatsEnabled = false,
                rgba16fStorageAndTransfer = false,
            ),
        )

        // RGBA16F readback conversion: 1.0, 0.5, 0.25, 0.0 as halves.
        val halves = intArrayOf(0x3C00, 0x3800, 0x3400, 0x0000)
        val bytes = ByteArray(8)
        halves.forEachIndexed { index, half ->
            bytes[index * 2] = (half and 0xFF).toByte()
            bytes[index * 2 + 1] = (half ushr 8).toByte()
        }
        val pixel = VulkanReadback.fromRgba16f(bytes, 1, 1).pixel(0, 0)
        assertEquals(1f, pixel.r, 0.01f)
        assertEquals(0.5f, pixel.g, 0.01f)
        assertEquals(0.25f, pixel.b, 0.01f)
        assertEquals(0f, pixel.a, 0.01f)
    }

    @Test
    public fun clipCorrectionMath() {
        val correction = VulkanClipCorrection.matrix()
        // GL clip (x, y, z) -> Vulkan (x, -y, 0.5z + 0.5) pre-divide.
        assertEquals(1f, correction[0, 0])
        assertEquals(-1f, correction[1, 1])
        assertEquals(0.5f, correction[2, 2])
        assertEquals(0.5f, correction[2, 3])
        assertEquals(1f, correction[3, 3])
        val camera = PbrCamera()
        val viewProjection = VulkanClipCorrection.viewProjection(camera, aspect = 1.5f)
        // A point in front of the camera projects inside the Vulkan cube.
        val projected = viewProjection.transformPoint(camera.target)
        assertTrue(projected.x in -1f..1f, "x=${projected.x}")
        assertTrue(projected.y in -1f..1f, "y=${projected.y}")
        assertTrue(projected.z in 0f..1f, "z=${projected.z}")
    }
}
