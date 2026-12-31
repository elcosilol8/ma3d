package dev.ma3d.renderpbr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SpirvTest {
    private fun vertexProgram(): ShaderProgram {
        val mvp = ref("mvp", ShaderType.MAT4)
        val position = ref("aPosition", ShaderType.VEC3)
        val uv = ref("aUv", ShaderType.VEC2)
        return ShaderProgram(
            stage = ShaderStage.VERTEX,
            inputs = listOf(ShaderIo("aPosition", ShaderType.VEC3, 0), ShaderIo("aUv", ShaderType.VEC2, 1)),
            outputs = listOf(ShaderIo("vUv", ShaderType.VEC2, 0)),
            uniforms = listOf(ShaderUniform("mvp", ShaderType.MAT4)),
            body =
                listOf(
                    ShaderStatement.AssignOutput(
                        "gl_Position",
                        mvp * ShaderExpr.Construct(ShaderType.VEC4, listOf(position, floatLit(1f))),
                    ),
                    ShaderStatement.AssignOutput("vUv", uv),
                ),
            name = "basicVertex",
        )
    }

    private fun fragmentProgram(): ShaderProgram {
        val uv = ref("vUv", ShaderType.VEC2)
        val sampled = ShaderExpr.TextureSample("albedoMap", uv)
        val nDotL =
            builtin(
                BuiltinFunction.MAX,
                builtin(
                    BuiltinFunction.DOT,
                    builtin(BuiltinFunction.NORMALIZE, ref("vNormal", ShaderType.VEC3)),
                    vec3Lit(0f, 1f, 0f),
                ),
                floatLit(0f),
            )
        val lit = ShaderExpr.Swizzle(sampled, "rgb") * nDotL
        val boosted =
            ShaderExpr.Ternary(
                ShaderExpr.Binary(BinaryOp.GREATER, nDotL, floatLit(0.5f)),
                lit * floatLit(1.2f),
                lit,
            )
        return ShaderProgram(
            stage = ShaderStage.FRAGMENT,
            inputs = listOf(ShaderIo("vUv", ShaderType.VEC2, 0), ShaderIo("vNormal", ShaderType.VEC3, 1)),
            outputs = listOf(ShaderIo("outColor", ShaderType.VEC4, 0)),
            uniforms = listOf(ShaderUniform("albedoMap", ShaderType.SAMPLER2D, binding = 2)),
            body =
                listOf(
                    ShaderStatement.DeclareLocal("color", boosted),
                    ShaderStatement.IfElse(
                        ShaderExpr.Binary(BinaryOp.LESS, ShaderExpr.Swizzle(sampled, "a"), floatLit(0.01f)),
                        listOf(ShaderStatement.Discard),
                        listOf(
                            ShaderStatement.AssignLocal(
                                "color",
                                builtin(BuiltinFunction.CLAMP, ref("color", ShaderType.VEC3), vec3Lit(0f, 0f, 0f), vec3Lit(1f, 1f, 1f)),
                            ),
                        ),
                    ),
                    ShaderStatement.AssignOutput(
                        "outColor",
                        ShaderExpr.Construct(ShaderType.VEC4, listOf(ref("color", ShaderType.VEC3), floatLit(1f))),
                    ),
                ),
            name = "basicFragment",
        )
    }

    @Test fun `compiled modules validate and declare entry points`() {
        for (program in listOf(vertexProgram(), fragmentProgram())) {
            val words = SpirvCompiler.compile(program)
            assertEquals(SpirvEnum.MAGIC, words[0])
            assertEquals(SpirvEnum.VERSION_1_6, words[1])
            assertTrue(words[3] > 10, "bound ${words[3]}")
            assertEquals(listOf("main"), SpirvParser.entryPointNames(words))
            val errors = SpirvValidator.validate(words)
            assertTrue(errors.isEmpty(), errors.joinToString("\n"))
            // Deterministic: same graph, same words.
            assertTrue(words.contentEquals(SpirvCompiler.compile(program)))
        }
    }

    @Test fun `disassembly shows the expected instruction mix`() {
        val words = SpirvCompiler.compile(fragmentProgram())
        val text = SpirvDisassembler.disassemble(words)
        for (expected in listOf(
            "OpCapability",
            "OpExtInstImport",
            "GLSL.std.450",
            "OpMemoryModel",
            "OpEntryPoint",
            "OpTypeSampledImage",
            "OpImageSampleImplicitLod",
            "OpDot",
            "OpExtInst",
            "OpSelectionMerge",
            "OpBranchConditional",
            "OpPhi",
            "OpKill",
            "OpStore",
            "OpReturn",
        )) {
            assertTrue(expected in text, "missing $expected in:\n$text")
        }
        val vertexText = SpirvDisassembler.disassemble(SpirvCompiler.compile(vertexProgram()))
        assertTrue("OpMatrixTimesVector" in vertexText, vertexText)
        assertTrue("OpDecorate" in vertexText, vertexText)
    }

    @Test fun `builder deduplicates types and constants`() {
        val module = SpirvModuleBuilder()
        module.capability(SpirvEnum.CAPABILITY_SHADER)
        val a = module.typeVector(module.typeFloat(), 3)
        val b = module.typeVector(module.typeFloat(), 3)
        assertEquals(a, b)
        assertEquals(module.constantFloat(1.5f), module.constantFloat(1.5f))
        assertTrue(module.constantFloat(1.5f) != module.constantFloat(2.5f))
        val function = module.function(module.typeVoid(), "main")
        module.entryPoint(SpirvEnum.EXEC_FRAGMENT, function.functionId, "main")
        function.label()
        function.returnVoid()
        function.finish()
        val words = module.build()
        assertTrue(SpirvValidator.validate(words).isEmpty(), SpirvValidator.validate(words).toString())
        val typeVectors = SpirvParser.parse(words).count { it.opcode == SpirvOp.TYPE_VECTOR }
        assertEquals(1, typeVectors)
    }

    @Test fun `validator rejects corrupted modules`() {
        val words = SpirvCompiler.compile(vertexProgram())
        val badMagic = words.copyOf().also { it[0] = 0x1234 }
        assertTrue(SpirvValidator.validate(badMagic).any { "magic" in it })
        val badBound = words.copyOf().also { it[3] = 2 }
        assertTrue(SpirvValidator.validate(badBound).any { "bound" in it })
        val truncated = words.copyOf(words.size - 1)
        assertTrue(SpirvValidator.validate(truncated).isNotEmpty())
        assertTrue(SpirvValidator.validate(intArrayOf(1, 2)).isNotEmpty())
        // Duplicate a result id by hand: point the second type at the first type's id.
        val instructions = SpirvParser.parse(words)
        val typeOffsets = instructions.filter { it.opcode == SpirvOp.TYPE_FLOAT || it.opcode == SpirvOp.TYPE_VECTOR }
        assertTrue(typeOffsets.size >= 2)
        val duplicated = words.copyOf()
        duplicated[typeOffsets[1].wordOffset + 1] = duplicated[typeOffsets[0].wordOffset + 1]
        assertTrue(SpirvValidator.validate(duplicated).any { "duplicate" in it })
    }

    @Test fun `compute program lowers local size image store and barrier`() {
        val program =
            ShaderProgram(
                stage = ShaderStage.COMPUTE,
                uniforms = listOf(ShaderUniform("outImage", ShaderType.IMAGE2D)),
                body =
                    listOf(
                        ShaderStatement.ImageStore(
                            "outImage",
                            ShaderExpr.Swizzle(ref("gl_GlobalInvocationID", ShaderType.IVEC3), "xy"),
                            vec4Lit(0.25f, 0.5f, 0.75f, 1f),
                        ),
                        ShaderStatement.Barrier,
                    ),
                workgroupSize = Triple(16, 4, 1),
            )
        val words = SpirvCompiler.compile(program)
        assertTrue(SpirvValidator.validate(words).isEmpty(), SpirvValidator.validate(words).toString())
        val text = SpirvDisassembler.disassemble(words)
        assertTrue("OpImageWrite" in text, text)
        assertTrue("OpControlBarrier" in text, text)
        val mode = SpirvParser.parse(words).first { it.opcode == SpirvOp.EXECUTION_MODE }
        assertEquals(SpirvEnum.MODE_LOCAL_SIZE, mode.operands[1])
        assertEquals(listOf(16, 4, 1), mode.operands.drop(2))
    }

    @Test fun `custom calls fail loudly instead of emitting garbage`() {
        val program =
            ShaderProgram(
                stage = ShaderStage.FRAGMENT,
                outputs = listOf(ShaderIo("outColor", ShaderType.VEC4, 0)),
                body =
                    listOf(
                        ShaderStatement.AssignOutput(
                            "outColor",
                            ShaderExpr.Construct(
                                ShaderType.VEC4,
                                listOf(ShaderExpr.CustomCall("acesTonemap", ShaderType.VEC3, listOf(vec3Lit(1f, 1f, 1f))), floatLit(1f)),
                            ),
                        ),
                    ),
            )
        assertFailsWith<IllegalArgumentException> { SpirvCompiler.compile(program) }
        // The same program is fine for GLSL, where the snippet exists.
        assertTrue("acesTonemap" in GlslGenerator.generate(program))
    }
}
