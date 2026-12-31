package dev.ma3d.renderpbr

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ShaderGraphTest {
    private fun fragmentProgram(): ShaderProgram {
        val uv = ref("vUv", ShaderType.VEC2)
        val albedo = ShaderExpr.TextureSample("albedoMap", uv)
        val normal = builtin(BuiltinFunction.NORMALIZE, ref("vNormal", ShaderType.VEC3))
        val lightDir = builtin(BuiltinFunction.NORMALIZE, ref("lightDir", ShaderType.VEC3))
        val nDotL = builtin(BuiltinFunction.MAX, builtin(BuiltinFunction.DOT, normal, lightDir), floatLit(0f))
        val lit = ShaderExpr.Swizzle(albedo, "rgb") * nDotL * ref("lightColor", ShaderType.VEC3)
        val tonemapped = ShaderExpr.CustomCall("acesTonemap", ShaderType.VEC3, listOf(lit))
        return ShaderProgram(
            stage = ShaderStage.FRAGMENT,
            inputs = listOf(ShaderIo("vUv", ShaderType.VEC2, 0), ShaderIo("vNormal", ShaderType.VEC3, 1)),
            outputs = listOf(ShaderIo("outColor", ShaderType.VEC4, 0)),
            uniforms =
                listOf(
                    ShaderUniform("albedoMap", ShaderType.SAMPLER2D, binding = 0),
                    ShaderUniform("lightDir", ShaderType.VEC3, binding = 1),
                    ShaderUniform("lightColor", ShaderType.VEC3, binding = 2),
                ),
            body =
                listOf(
                    ShaderStatement.DeclareLocal("lit", lit),
                    ShaderStatement.AssignOutput(
                        "outColor",
                        ShaderExpr.Construct(ShaderType.VEC4, listOf(tonemapped, floatLit(1f))),
                    ),
                ),
            name = "pbrFragment",
        )
    }

    @Test fun `glsl generation is deterministic and complete`() {
        val program = fragmentProgram()
        assertTrue(program.validate().isEmpty(), program.validate().toString())
        val glsl = GlslGenerator.generate(program)
        assertEquals(glsl, GlslGenerator.generate(program))
        assertTrue(glsl.startsWith("#version 450"))
        assertTrue("layout(location = 0) in vec2 vUv;" in glsl, glsl)
        assertTrue("layout(set = 0, binding = 0) uniform sampler2D albedoMap;" in glsl, glsl)
        assertTrue("vec3 acesTonemap(vec3 x)" in glsl, glsl)
        assertTrue("texture(albedoMap, vUv)" in glsl, glsl)
        assertTrue("outColor = vec4(acesTonemap(" in glsl, glsl)
    }

    @Test fun `vertex and compute programs generate stage boilerplate`() {
        val mvp = ref("mvp", ShaderType.MAT4)
        val position = ref("aPosition", ShaderType.VEC3)
        val clip = mvp * ShaderExpr.Construct(ShaderType.VEC4, listOf(position, floatLit(1f)))
        val vertex =
            ShaderProgram(
                stage = ShaderStage.VERTEX,
                inputs = listOf(ShaderIo("aPosition", ShaderType.VEC3, 0)),
                outputs = listOf(ShaderIo("vWorldPos", ShaderType.VEC3, 0)),
                uniforms = listOf(ShaderUniform("mvp", ShaderType.MAT4)),
                body =
                    listOf(
                        ShaderStatement.AssignOutput("gl_Position", clip),
                        ShaderStatement.AssignOutput("vWorldPos", position),
                    ),
            )
        val vertexGlsl = GlslGenerator.generate(vertex)
        assertTrue("gl_Position = (mvp * vec4(aPosition, 1.0));" in vertexGlsl, vertexGlsl)
        assertTrue(vertex.checkVertexLayout(VertexLayout.packed(listOf(GpuFormat.RGB32_FLOAT))).isEmpty())
        assertTrue(vertex.checkVertexLayout(VertexLayout.packed(listOf(GpuFormat.RG32_FLOAT))).isNotEmpty())

        val compute =
            ShaderProgram(
                stage = ShaderStage.COMPUTE,
                uniforms = listOf(ShaderUniform("outImage", ShaderType.IMAGE2D)),
                body =
                    listOf(
                        ShaderStatement.ImageStore(
                            "outImage",
                            ShaderExpr.Swizzle(ref("gl_GlobalInvocationID", ShaderType.IVEC3), "xy"),
                            vec4Lit(1f, 0f, 0f, 1f),
                        ),
                        ShaderStatement.Barrier,
                    ),
                workgroupSize = Triple(8, 8, 1),
            )
        val computeGlsl = GlslGenerator.generate(compute)
        assertTrue("layout(local_size_x = 8, local_size_y = 8, local_size_z = 1) in;" in computeGlsl, computeGlsl)
        assertTrue("imageStore(outImage" in computeGlsl, computeGlsl)
        assertTrue("barrier();" in computeGlsl, computeGlsl)
    }

    @Test fun `validation catches unknown symbols and unwritten outputs`() {
        val broken =
            ShaderProgram(
                stage = ShaderStage.FRAGMENT,
                outputs = listOf(ShaderIo("outColor", ShaderType.VEC4, 0)),
                body = listOf(ShaderStatement.DeclareLocal("x", ref("missing", ShaderType.FLOAT))),
            )
        val errors = broken.validate()
        assertTrue(errors.any { "unknown symbol 'missing'" in it }, errors.toString())
        assertTrue(errors.any { "never written" in it }, errors.toString())
        assertFailsWith<IllegalArgumentException> { GlslGenerator.generate(broken) }
        assertFailsWith<IllegalArgumentException> { ShaderExpr.Swizzle(ref("v", ShaderType.VEC2), "z") }
        assertFailsWith<IllegalArgumentException> { ShaderExpr.Swizzle(ref("v", ShaderType.VEC4), "xr") }
        assertFailsWith<IllegalArgumentException> {
            ShaderExpr.Binary(BinaryOp.ADD, ref("a", ShaderType.VEC2), ref("b", ShaderType.VEC3))
        }
    }

    @Test fun `optimizer folds constants identities and dead locals`() {
        val x = ref("x", ShaderType.FLOAT)
        assertEquals(ShaderExpr.ConstFloat(7f), ShaderOptimizer.simplify(floatLit(2f) + floatLit(3f) * floatLit(1f) + floatLit(2f)))
        assertEquals(x, ShaderOptimizer.simplify(x * floatLit(1f) + floatLit(0f)))
        assertEquals(ShaderExpr.ConstFloat(0f), ShaderOptimizer.simplify(x * floatLit(0f)))
        assertEquals(x, ShaderOptimizer.simplify(-(-x)))
        val program =
            ShaderProgram(
                stage = ShaderStage.FRAGMENT,
                inputs = listOf(ShaderIo("x", ShaderType.FLOAT, 0)),
                outputs = listOf(ShaderIo("outColor", ShaderType.VEC4, 0)),
                body =
                    listOf(
                        ShaderStatement.DeclareLocal("dead1", x * floatLit(2f)),
                        ShaderStatement.DeclareLocal("dead2", ref("dead1", ShaderType.FLOAT) + floatLit(1f)),
                        ShaderStatement.AssignOutput("outColor", ShaderExpr.Construct(ShaderType.VEC4, listOf(x))),
                    ),
            )
        val optimized = ShaderOptimizer.optimize(program)
        assertEquals(1, optimized.body.size)
        assertTrue(optimized.validate().isEmpty())
    }

    @Test fun `cpu evaluator matches analytic results`() {
        val env =
            mapOf(
                "n" to floatArrayOf(0f, 1f, 0f),
                "l" to floatArrayOf(0f, 1f, 0f),
                "albedo" to floatArrayOf(0.5f, 0.25f, 0.125f),
            )
        val expr =
            ref("albedo", ShaderType.VEC3) *
                builtin(
                    BuiltinFunction.MAX,
                    builtin(BuiltinFunction.DOT, ref("n", ShaderType.VEC3), ref("l", ShaderType.VEC3)),
                    floatLit(0f),
                )
        val value = ShaderEvaluator.evaluate(expr, env)
        assertTrue(value.contentEquals(floatArrayOf(0.5f, 0.25f, 0.125f)), value.joinToString())
        val swizzled = ShaderEvaluator.evaluate(ShaderExpr.Swizzle(ref("albedo", ShaderType.VEC3), "bgr"), env)
        assertTrue(swizzled.contentEquals(floatArrayOf(0.125f, 0.25f, 0.5f)))
        val smooth =
            ShaderEvaluator.evaluate(
                builtin(BuiltinFunction.SMOOTHSTEP, floatLit(0f), floatLit(1f), floatLit(0.5f)),
                emptyMap(),
            )
        assertTrue(abs(smooth[0] - 0.5f) < 1e-6f)
        // Matrix * vector with identity in column-major layout.
        val identity = FloatArray(16) { if (it % 5 == 0) 1f else 0f }
        val transformed =
            ShaderEvaluator.evaluate(
                ref("m", ShaderType.MAT4) * vec4Lit(1f, 2f, 3f, 1f),
                mapOf("m" to identity),
            )
        assertTrue(transformed.contentEquals(floatArrayOf(1f, 2f, 3f, 1f)))
    }

    @Test fun `runProgram executes loops branches and texture callback`() {
        val program =
            ShaderProgram(
                stage = ShaderStage.FRAGMENT,
                inputs = listOf(ShaderIo("vUv", ShaderType.VEC2, 0)),
                outputs = listOf(ShaderIo("outColor", ShaderType.VEC4, 0)),
                uniforms = listOf(ShaderUniform("tex", ShaderType.SAMPLER2D)),
                body =
                    listOf(
                        ShaderStatement.DeclareLocal("acc", floatLit(0f)),
                        ShaderStatement.ForLoop(
                            "i",
                            0,
                            4,
                            listOf(
                                ShaderStatement.AssignLocal(
                                    "acc",
                                    ref("acc", ShaderType.FLOAT) + ShaderExpr.ConstFloat(0.25f),
                                ),
                            ),
                        ),
                        ShaderStatement.AssignOutput(
                            "outColor",
                            ShaderExpr.TextureSample("tex", ref("vUv", ShaderType.VEC2)) * ref("acc", ShaderType.FLOAT),
                        ),
                    ),
            )
        val outputs =
            ShaderEvaluator.runProgram(
                program,
                mapOf("vUv" to floatArrayOf(0.5f, 0.5f)),
            ) { _, u, v -> floatArrayOf(u, v, 1f, 1f) }
        assertTrue(outputs.getValue("outColor").contentEquals(floatArrayOf(0.5f, 0.5f, 1f, 1f)))
    }

    @Test fun `descriptor layouts derive from uniforms`() {
        val layouts = fragmentProgram().descriptorLayouts()
        assertEquals(1, layouts.size)
        assertEquals(DescriptorKind.COMBINED_TEXTURE_SAMPLER, layouts[0].binding(0)?.kind)
        assertEquals(DescriptorKind.UNIFORM_BUFFER, layouts[0].binding(1)?.kind)
        val cse =
            ShaderOptimizer.commonSubexpressions(
                listOf(
                    (ref("a", ShaderType.VEC3) + ref("b", ShaderType.VEC3)) * floatLit(2f),
                    (ref("a", ShaderType.VEC3) + ref("b", ShaderType.VEC3)) * floatLit(3f),
                ),
            )
        assertTrue(cse.any { it.second == 2 && it.first is ShaderExpr.Binary })
    }
}
