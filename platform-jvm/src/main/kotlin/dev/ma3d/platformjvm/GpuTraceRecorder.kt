package dev.ma3d.platformjvm

import dev.ma3d.renderpbr.GpuCommand
import dev.ma3d.renderpbr.GpuCommandBuffer
import dev.ma3d.renderpbr.GpuCommandCodec
import dev.ma3d.renderpbr.GpuHandle
import dev.ma3d.renderpbr.GpuResourceRegistry
import dev.ma3d.renderpbr.IndexType
import dev.ma3d.renderpbr.PipelineStage
import dev.ma3d.renderpbr.ResourceBarrier
import dev.ma3d.renderpbr.ResourceState

/**
 * Vulkan/OpenGL command recorders for the JVM platform layer.
 *
 * There is no native driver binding in this lane (offline, no LWJGL), so the
 * recorders translate a [GpuCommandBuffer] into the exact API call sequence a
 * native backend would issue, with state-cache elision for OpenGL and
 * explicit barriers/layout transitions for Vulkan. The resulting traces are
 * replayable artifacts: they can be diffed frame-to-frame to catch rendering
 * regressions, and a future JNI/LWJGL backend only has to execute them.
 */

public enum class GpuApi { VULKAN, OPENGL }

public data class GpuTrace(
    public val api: GpuApi,
    public val label: String,
    public val lines: List<String>,
    public val elidedStateChanges: Int = 0,
    public val warnings: List<String> = emptyList(),
) {
    public val callCount: Int get() = lines.size

    public fun render(): String = lines.joinToString("\n")

    public fun countCalls(prefix: String): Int = lines.count { it.startsWith(prefix) }
}

private fun handleName(
    prefix: String,
    handle: GpuHandle,
): String = "$prefix#${handle.index}g${handle.generation}"

private fun vulkanLayout(state: ResourceState): String =
    when (state) {
        ResourceState.UNDEFINED -> "VK_IMAGE_LAYOUT_UNDEFINED"
        ResourceState.GENERAL -> "VK_IMAGE_LAYOUT_GENERAL"
        ResourceState.COLOR_ATTACHMENT -> "VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL"
        ResourceState.DEPTH_ATTACHMENT -> "VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL"
        ResourceState.DEPTH_READ_ONLY -> "VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL"
        ResourceState.SHADER_READ -> "VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL"
        ResourceState.SHADER_WRITE -> "VK_IMAGE_LAYOUT_GENERAL"
        ResourceState.TRANSFER_SRC -> "VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL"
        ResourceState.TRANSFER_DST -> "VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL"
        ResourceState.PRESENT -> "VK_IMAGE_LAYOUT_PRESENT_SRC_KHR"
        ResourceState.INDIRECT_READ, ResourceState.VERTEX_READ, ResourceState.INDEX_READ, ResourceState.UNIFORM_READ ->
            "VK_IMAGE_LAYOUT_GENERAL"
    }

private fun vulkanStage(stage: PipelineStage): String = "VK_PIPELINE_STAGE_${stage.name}_BIT"

private fun barrierLine(barrier: ResourceBarrier): String {
    val kind = if (barrier.isTexture) "image" else "buffer"
    val srcStages = barrier.srcStages.joinToString("|") { vulkanStage(it) }
    val dstStages = barrier.dstStages.joinToString("|") { vulkanStage(it) }
    val layouts =
        if (barrier.isTexture) {
            " ${vulkanLayout(barrier.oldState)} -> ${vulkanLayout(barrier.newState)}" +
                " mip[${barrier.baseMip}..${if (barrier.mipCount < 0) "end" else (barrier.baseMip + barrier.mipCount).toString()})"
        } else {
            " ${barrier.oldState} -> ${barrier.newState}"
        }
    return "vkCmdPipelineBarrier($srcStages -> $dstStages, $kind ${handleName(kind, barrier.resource)}$layouts)"
}

/** Translates command buffers to Vulkan 1.3-style call traces. */
public class VulkanRecorder(
    private val registry: GpuResourceRegistry? = null,
) {
    // detekt: exhaustive command dispatch; splitting would scatter one translation table.
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    public fun record(buffer: GpuCommandBuffer): GpuTrace {
        val lines = ArrayList<String>()
        val warnings = ArrayList<String>()
        var inPass = false
        lines.add("vkBeginCommandBuffer(cmd, VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT) // ${buffer.label}")
        for (command in buffer.commands) {
            when (command) {
                is GpuCommand.BeginRenderPass -> {
                    inPass = true
                    val clear = command.clearColors.joinToString(", ") { "(${it.r}, ${it.g}, ${it.b}, ${it.a})" }
                    lines.add(
                        "vkCmdBeginRenderPass(${handleName("renderPass", command.renderPass.handle)}, " +
                            "${handleName("framebuffer", command.framebuffer.handle)}, clear=[$clear], depth=${command.clearDepth})",
                    )
                }
                is GpuCommand.EndRenderPass -> {
                    inPass = false
                    lines.add("vkCmdEndRenderPass(cmd)")
                }
                is GpuCommand.NextSubpass -> lines.add("vkCmdNextSubpass(cmd, VK_SUBPASS_CONTENTS_INLINE)")
                is GpuCommand.BindGraphicsPipeline ->
                    lines.add("vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, ${handleName("pipeline", command.pipeline.handle)})")
                is GpuCommand.BindComputePipeline ->
                    lines.add("vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, ${handleName("pipeline", command.pipeline.handle)})")
                is GpuCommand.BindDescriptorSets -> {
                    val point = if (command.compute) "VK_PIPELINE_BIND_POINT_COMPUTE" else "VK_PIPELINE_BIND_POINT_GRAPHICS"
                    val sets = command.sets.joinToString(", ") { handleName("descriptorSet", it.handle) }
                    val offsets =
                        if (command.dynamicOffsets.isEmpty()) "" else ", dynamicOffsets=${command.dynamicOffsets}"
                    lines.add("vkCmdBindDescriptorSets(cmd, $point, firstSet=${command.firstSet}, [$sets]$offsets)")
                }
                is GpuCommand.BindVertexBuffers -> {
                    val buffers = command.buffers.joinToString(", ") { handleName("buffer", it.handle) }
                    lines.add("vkCmdBindVertexBuffers(cmd, firstBinding=${command.firstBinding}, [$buffers], offsets=${command.offsets})")
                }
                is GpuCommand.BindIndexBuffer -> {
                    val type = if (command.indexType == IndexType.UINT16) "VK_INDEX_TYPE_UINT16" else "VK_INDEX_TYPE_UINT32"
                    lines.add("vkCmdBindIndexBuffer(cmd, ${handleName("buffer", command.buffer.handle)}, offset=${command.offset}, $type)")
                }
                is GpuCommand.SetViewport -> {
                    val v = command.viewport
                    lines.add(
                        "vkCmdSetViewport(cmd, x=${v.x}, y=${v.y + v.height}, " +
                            "w=${v.width}, h=${-v.height}, depth=[${v.minDepth}, ${v.maxDepth}])",
                    )
                }
                is GpuCommand.SetScissor -> {
                    val s = command.scissor
                    lines.add("vkCmdSetScissor(cmd, offset=(${s.x}, ${s.y}), extent=(${s.width}, ${s.height}))")
                }
                is GpuCommand.SetBlendConstants ->
                    lines.add(
                        "vkCmdSetBlendConstants(cmd, [${command.color.r}, " +
                            "${command.color.g}, ${command.color.b}, ${command.color.a}])",
                    )
                is GpuCommand.SetDepthBias ->
                    lines.add("vkCmdSetDepthBias(cmd, constant=${command.constant}, clamp=${command.clamp}, slope=${command.slope})")
                is GpuCommand.SetStencilReference ->
                    lines.add("vkCmdSetStencilReference(cmd, VK_STENCIL_FACE_FRONT_AND_BACK, ${command.reference})")
                is GpuCommand.PushConstants ->
                    lines.add(
                        "vkCmdPushConstants(cmd, VK_SHADER_STAGE_${command.stage.name}_BIT, " +
                            "offset=${command.offset}, size=${command.data.size})",
                    )
                is GpuCommand.Draw ->
                    lines.add(
                        "vkCmdDraw(cmd, vertexCount=${command.vertexCount}, instanceCount=${command.instanceCount}, " +
                            "firstVertex=${command.firstVertex}, firstInstance=${command.firstInstance})",
                    )
                is GpuCommand.DrawIndexed ->
                    lines.add(
                        "vkCmdDrawIndexed(cmd, indexCount=${command.indexCount}, instanceCount=${command.instanceCount}, " +
                            "firstIndex=${command.firstIndex}, " +
                            "vertexOffset=${command.vertexOffset}, firstInstance=${command.firstInstance})",
                    )
                is GpuCommand.DrawIndirect -> {
                    val name = if (command.indexed) "vkCmdDrawIndexedIndirect" else "vkCmdDrawIndirect"
                    lines.add(
                        "$name(cmd, ${handleName("buffer", command.buffer.handle)}, offset=${command.offset}, " +
                            "drawCount=${command.drawCount}, stride=${command.stride})",
                    )
                }
                is GpuCommand.Dispatch ->
                    lines.add("vkCmdDispatch(cmd, ${command.groupsX}, ${command.groupsY}, ${command.groupsZ})")
                is GpuCommand.DispatchIndirect ->
                    lines.add("vkCmdDispatchIndirect(cmd, ${handleName("buffer", command.buffer.handle)}, offset=${command.offset})")
                is GpuCommand.CopyBuffer -> {
                    if (inPass) warnings.add("vkCmdCopyBuffer recorded inside a render pass")
                    val regions = command.regions.joinToString(", ") { "[${it.srcOffset} -> ${it.dstOffset} : ${it.size}B]" }
                    lines.add(
                        "vkCmdCopyBuffer(cmd, ${handleName("buffer", command.src.handle)} " +
                            "-> ${handleName("buffer", command.dst.handle)}, $regions)",
                    )
                }
                is GpuCommand.CopyBufferToTexture ->
                    lines.add(
                        "vkCmdCopyBufferToImage(cmd, ${handleName("buffer", command.src.handle)} -> " +
                            "${handleName("image", command.dst.handle)}, " +
                            "${command.region.width}x${command.region.height} mip=${command.region.dstMip})",
                    )
                is GpuCommand.CopyTextureToBuffer ->
                    lines.add(
                        "vkCmdCopyImageToBuffer(cmd, ${handleName("image", command.src.handle)} -> " +
                            "${handleName("buffer", command.dst.handle)}, " +
                            "${command.region.width}x${command.region.height} mip=${command.region.srcMip})",
                    )
                is GpuCommand.CopyTexture ->
                    lines.add(
                        "vkCmdCopyImage(cmd, ${handleName("image", command.src.handle)} -> ${handleName("image", command.dst.handle)}, " +
                            "regions=${command.regions.size})",
                    )
                is GpuCommand.BlitTexture ->
                    lines.add(
                        "vkCmdBlitImage(cmd, ${handleName("image", command.src.handle)} mip=${command.srcMip} -> " +
                            "${handleName("image", command.dst.handle)} mip=${command.dstMip}, filter=${command.filter})",
                    )
                is GpuCommand.ClearTexture ->
                    lines.add(
                        "vkCmdClearColorImage(cmd, ${handleName("image", command.texture.handle)}, " +
                            "(${command.color.r}, ${command.color.g}, ${command.color.b}, ${command.color.a}))",
                    )
                is GpuCommand.FillBuffer ->
                    lines.add(
                        "vkCmdFillBuffer(cmd, ${handleName("buffer", command.buffer.handle)}, offset=${command.offset}, " +
                            "size=${command.size}, data=0x${command.value.toString(16)})",
                    )
                is GpuCommand.UpdateBuffer -> {
                    if (command.data.size > 65536) {
                        warnings.add("vkCmdUpdateBuffer payload ${command.data.size}B exceeds the 64KiB limit; use a staging copy")
                    }
                    lines.add(
                        "vkCmdUpdateBuffer(cmd, ${handleName("buffer", command.buffer.handle)}, " +
                            "offset=${command.offset}, size=${command.data.size})",
                    )
                }
                is GpuCommand.PipelineBarrier -> command.barriers.forEach { lines.add(barrierLine(it)) }
                is GpuCommand.MemoryBarrier -> {
                    val src = command.srcStages.joinToString("|") { vulkanStage(it) }
                    val dst = command.dstStages.joinToString("|") { vulkanStage(it) }
                    lines.add("vkCmdPipelineBarrier($src -> $dst, memory)")
                }
                is GpuCommand.GenerateMipmaps -> {
                    val levels = registry?.let { runCatching { it.texture(command.texture).mipLevels }.getOrNull() } ?: 0
                    lines.add("// generateMipmaps ${handleName("image", command.texture.handle)} levels=$levels (blit chain + barriers)")
                    if (levels > 1) {
                        for (mip in 1 until levels) {
                            lines.add("vkCmdBlitImage(cmd, mip=${mip - 1} -> mip=$mip, filter=LINEAR)")
                        }
                    }
                }
                is GpuCommand.BeginDebugLabel -> lines.add("vkCmdBeginDebugUtilsLabelEXT(cmd, \"${command.name}\")")
                is GpuCommand.EndDebugLabel -> lines.add("vkCmdEndDebugUtilsLabelEXT(cmd)")
                is GpuCommand.InsertDebugMarker -> lines.add("vkCmdInsertDebugUtilsLabelEXT(cmd, \"${command.name}\")")
                is GpuCommand.WriteTimestamp ->
                    lines.add("vkCmdWriteTimestamp(cmd, ${vulkanStage(command.stage)}, pool=${command.queryPool}, query=${command.query})")
                is GpuCommand.ResetQueryPool ->
                    lines.add(
                        "vkCmdResetQueryPool(cmd, pool=${command.queryPool}, " +
                            "first=${command.firstQuery}, count=${command.queryCount})",
                    )
            }
        }
        if (inPass) warnings.add("command buffer ends inside a render pass")
        lines.add("vkEndCommandBuffer(cmd)")
        return GpuTrace(GpuApi.VULKAN, buffer.label, lines, warnings = warnings)
    }
}

/**
 * OpenGL 4.5 recorder with a state cache: redundant binds and state sets are
 * elided (and counted), render passes become framebuffer binds + clears, and
 * barriers become glMemoryBarrier bitfields.
 */
public class OpenGlRecorder {
    // detekt: exhaustive command dispatch; splitting would scatter one translation table.
    @Suppress("LongMethod", "CyclomaticComplexMethod")
    public fun record(buffer: GpuCommandBuffer): GpuTrace {
        val lines = ArrayList<String>()
        val warnings = ArrayList<String>()
        var elided = 0
        var boundProgram: GpuHandle? = null
        var boundFramebuffer: GpuHandle? = null
        var boundIndexBuffer: GpuHandle? = null
        val boundVertexBuffers = HashMap<Int, GpuHandle>()
        var lastViewport: String? = null
        var lastScissor: String? = null
        lines.add("// OpenGL 4.5 trace: ${buffer.label}")
        for (command in buffer.commands) {
            when (command) {
                is GpuCommand.BeginRenderPass -> {
                    if (boundFramebuffer == command.framebuffer.handle) {
                        elided++
                    } else {
                        boundFramebuffer = command.framebuffer.handle
                        lines.add("glBindFramebuffer(GL_FRAMEBUFFER, ${handleName("fbo", command.framebuffer.handle)})")
                    }
                    val clear = command.clearColors.firstOrNull()
                    if (clear != null) lines.add("glClearColor(${clear.r}f, ${clear.g}f, ${clear.b}f, ${clear.a}f)")
                    lines.add("glClearDepthf(${command.clearDepth}f)")
                    lines.add("glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT)")
                }
                is GpuCommand.EndRenderPass -> lines.add("// end render pass (framebuffer stays bound)")
                is GpuCommand.NextSubpass ->
                    warnings
                        .add("subpasses have no OpenGL equivalent; emulated as a memory barrier")
                        .also { lines.add("glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT)") }
                is GpuCommand.BindGraphicsPipeline, is GpuCommand.BindComputePipeline -> {
                    val pipeline =
                        if (command is GpuCommand.BindGraphicsPipeline) {
                            command.pipeline
                        } else {
                            (command as GpuCommand.BindComputePipeline).pipeline
                        }
                    if (boundProgram == pipeline.handle) {
                        elided++
                    } else {
                        boundProgram = pipeline.handle
                        lines.add("glUseProgram(${handleName("program", pipeline.handle)})")
                        lines.add("// apply pipeline state (blend/depth/raster) for ${handleName("pipeline", pipeline.handle)}")
                    }
                }
                is GpuCommand.BindDescriptorSets -> {
                    command.sets.forEachIndexed { i, set ->
                        lines.add("glBindDescriptorSetEmulated(set=${command.firstSet + i}, ${handleName("descriptorSet", set.handle)})")
                    }
                }
                is GpuCommand.BindVertexBuffers -> {
                    command.buffers.forEachIndexed { i, handle ->
                        val binding = command.firstBinding + i
                        if (boundVertexBuffers[binding] == handle.handle) {
                            elided++
                        } else {
                            boundVertexBuffers[binding] = handle.handle
                            lines.add(
                                "glBindVertexBuffer($binding, ${handleName("buffer", handle.handle)}, offset=${command.offsets[i]})",
                            )
                        }
                    }
                }
                is GpuCommand.BindIndexBuffer -> {
                    if (boundIndexBuffer == command.buffer.handle) {
                        elided++
                    } else {
                        boundIndexBuffer = command.buffer.handle
                        lines.add("glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ${handleName("buffer", command.buffer.handle)})")
                    }
                }
                is GpuCommand.SetViewport -> {
                    val v = command.viewport
                    val line = "glViewport(${v.x.toInt()}, ${v.y.toInt()}, ${v.width.toInt()}, ${v.height.toInt()})"
                    if (line == lastViewport) {
                        elided++
                    } else {
                        lastViewport = line
                        lines.add(line)
                    }
                }
                is GpuCommand.SetScissor -> {
                    val s = command.scissor
                    val line = "glScissor(${s.x}, ${s.y}, ${s.width}, ${s.height})"
                    if (line == lastScissor) {
                        elided++
                    } else {
                        lastScissor = line
                        lines.add(line)
                    }
                }
                is GpuCommand.SetBlendConstants ->
                    lines.add("glBlendColor(${command.color.r}f, ${command.color.g}f, ${command.color.b}f, ${command.color.a}f)")
                is GpuCommand.SetDepthBias -> lines.add("glPolygonOffset(${command.slope}f, ${command.constant}f)")
                is GpuCommand.SetStencilReference ->
                    lines.add("glStencilFunc(GL_ALWAYS, ${command.reference}, 0xFF)")
                is GpuCommand.PushConstants ->
                    lines.add("glProgramUniformPushConstantsEmulated(offset=${command.offset}, size=${command.data.size})")
                is GpuCommand.Draw ->
                    lines.add(
                        "glDrawArraysInstancedBaseInstance(GL_TRIANGLES, first=${command.firstVertex}, " +
                            "count=${command.vertexCount}, instances=${command.instanceCount}, baseInstance=${command.firstInstance})",
                    )
                is GpuCommand.DrawIndexed ->
                    lines.add(
                        "glDrawElementsInstancedBaseVertexBaseInstance(GL_TRIANGLES, count=${command.indexCount}, " +
                            "type=GL_UNSIGNED_INT, firstIndex=${command.firstIndex}, baseVertex=${command.vertexOffset}, " +
                            "instances=${command.instanceCount})",
                    )
                is GpuCommand.DrawIndirect -> {
                    val name = if (command.indexed) "glMultiDrawElementsIndirect" else "glMultiDrawArraysIndirect"
                    lines.add(
                        "$name(GL_TRIANGLES, ${handleName("buffer", command.buffer.handle)}, " +
                            "drawCount=${command.drawCount}, stride=${command.stride})",
                    )
                }
                is GpuCommand.Dispatch ->
                    lines.add("glDispatchCompute(${command.groupsX}, ${command.groupsY}, ${command.groupsZ})")
                is GpuCommand.DispatchIndirect ->
                    lines.add("glDispatchComputeIndirect(offset=${command.offset})")
                is GpuCommand.CopyBuffer -> {
                    for (region in command.regions) {
                        lines.add(
                            "glCopyNamedBufferSubData(${handleName("buffer", command.src.handle)}, " +
                                "${handleName("buffer", command.dst.handle)}, ${region.srcOffset}, ${region.dstOffset}, ${region.size})",
                        )
                    }
                }
                is GpuCommand.CopyBufferToTexture ->
                    lines.add(
                        "glTextureSubImage2D(${handleName("texture", command.dst.handle)}, level=${command.region.dstMip}, " +
                            "${command.region.width}x${command.region.height})",
                    )
                is GpuCommand.CopyTextureToBuffer ->
                    lines.add(
                        "glGetTextureSubImage(${handleName("texture", command.src.handle)}, level=${command.region.srcMip}, " +
                            "${command.region.width}x${command.region.height})",
                    )
                is GpuCommand.CopyTexture ->
                    lines.add(
                        "glCopyImageSubData(${handleName("texture", command.src.handle)}, ${handleName("texture", command.dst.handle)}, " +
                            "regions=${command.regions.size})",
                    )
                is GpuCommand.BlitTexture ->
                    lines.add(
                        "glBlitNamedFramebuffer(${handleName("texture", command.src.handle)}, " +
                            "${handleName("texture", command.dst.handle)}, " +
                            "filter=${command.filter})",
                    )
                is GpuCommand.ClearTexture ->
                    lines.add(
                        "glClearTexImage(${handleName("texture", command.texture.handle)}, " +
                            "(${command.color.r}, ${command.color.g}, ${command.color.b}, ${command.color.a}))",
                    )
                is GpuCommand.FillBuffer ->
                    lines.add(
                        "glClearNamedBufferSubData(${handleName("buffer", command.buffer.handle)}, " +
                            "offset=${command.offset}, size=${command.size})",
                    )
                is GpuCommand.UpdateBuffer ->
                    lines.add(
                        "glNamedBufferSubData(${handleName("buffer", command.buffer.handle)}, " +
                            "offset=${command.offset}, size=${command.data.size})",
                    )
                is GpuCommand.PipelineBarrier -> {
                    val bits =
                        command.barriers
                            .map { barrier ->
                                when {
                                    barrier.newState == ResourceState.SHADER_READ -> "GL_TEXTURE_FETCH_BARRIER_BIT"
                                    barrier.newState == ResourceState.COLOR_ATTACHMENT -> "GL_FRAMEBUFFER_BARRIER_BIT"
                                    barrier.newState == ResourceState.TRANSFER_DST -> "GL_BUFFER_UPDATE_BARRIER_BIT"
                                    else -> "GL_ALL_BARRIER_BITS"
                                }
                            }.distinct()
                            .joinToString(" | ")
                    lines.add("glMemoryBarrier($bits)")
                }
                is GpuCommand.MemoryBarrier -> lines.add("glMemoryBarrier(GL_ALL_BARRIER_BITS)")
                is GpuCommand.GenerateMipmaps ->
                    lines.add("glGenerateTextureMipmap(${handleName("texture", command.texture.handle)})")
                is GpuCommand.BeginDebugLabel -> lines.add("glPushDebugGroup(GL_DEBUG_SOURCE_APPLICATION, 0, \"${command.name}\")")
                is GpuCommand.EndDebugLabel -> lines.add("glPopDebugGroup()")
                is GpuCommand.InsertDebugMarker -> lines.add("glDebugMessageInsert(GL_DEBUG_SOURCE_APPLICATION, \"${command.name}\")")
                is GpuCommand.WriteTimestamp ->
                    lines.add("glQueryCounter(pool=${command.queryPool}, query=${command.query}, GL_TIMESTAMP)")
                is GpuCommand.ResetQueryPool -> lines.add("// query pool reset is implicit in OpenGL")
            }
        }
        return GpuTrace(GpuApi.OPENGL, buffer.label, lines, elidedStateChanges = elided, warnings = warnings)
    }
}

public data class TraceDiff(
    public val identical: Boolean,
    public val firstDivergence: Int,
    public val expectedLine: String?,
    public val actualLine: String?,
    public val commonLines: Int,
    public val addedLines: Int,
    public val removedLines: Int,
    public val similarity: Float,
) {
    public fun describe(
        context: Int = 2,
        expected: List<String> = emptyList(),
        actual: List<String> = emptyList(),
    ): String {
        if (identical) return "traces identical ($commonLines lines)"
        val out = StringBuilder()
        out.appendLine("traces diverge at line $firstDivergence (similarity ${"%.3f".format(similarity)})")
        out.appendLine("  expected: ${expectedLine ?: "<end>"}")
        out.appendLine("  actual:   ${actualLine ?: "<end>"}")
        for (i in maxOf(0, firstDivergence - context) until firstDivergence) {
            out.appendLine("  context:  ${expected.getOrElse(i) { "" }}")
        }
        out.appendLine("  +$addedLines added, -$removedLines removed, $commonLines common")
        return out.toString().trimEnd()
    }
}

/** LCS-based trace comparison for replay regression tests. */
public object TraceReplay {
    public fun diff(
        expected: List<String>,
        actual: List<String>,
    ): TraceDiff {
        var divergence = -1
        val shared = minOf(expected.size, actual.size)
        for (i in 0 until shared) {
            if (expected[i] != actual[i]) {
                divergence = i
                break
            }
        }
        if (divergence < 0 && expected.size != actual.size) divergence = shared
        val identical = divergence < 0
        val common = lcsLength(expected, actual)
        val added = actual.size - common
        val removed = expected.size - common
        val similarity =
            if (expected.isEmpty() && actual.isEmpty()) {
                1f
            } else {
                (2f * common) / (expected.size + actual.size)
            }
        return TraceDiff(
            identical = identical,
            firstDivergence = if (identical) -1 else divergence,
            expectedLine = if (identical) null else expected.getOrNull(divergence),
            actualLine = if (identical) null else actual.getOrNull(divergence),
            commonLines = common,
            addedLines = added,
            removedLines = removed,
            similarity = similarity,
        )
    }

    public fun diff(
        expected: GpuTrace,
        actual: GpuTrace,
    ): TraceDiff = diff(expected.lines, actual.lines)

    private fun lcsLength(
        a: List<String>,
        b: List<String>,
    ): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        // Rolling-row DP; traces in tests are hundreds of lines, not millions.
        var previous = IntArray(b.size + 1)
        var current = IntArray(b.size + 1)
        for (i in 1..a.size) {
            for (j in 1..b.size) {
                current[j] = if (a[i - 1] == b[j - 1]) previous[j - 1] + 1 else maxOf(previous[j], current[j - 1])
            }
            val swap = previous
            previous = current
            current = swap
            current.fill(0)
        }
        return previous[b.size]
    }
}

/**
 * A captured frame: the encoded command buffer plus both API traces, so a
 * replay can verify byte-identical commands and identical API translation.
 */
public class FrameCapture(
    public val label: String,
    public val encodedCommands: ByteArray,
    public val fingerprint: String,
    public val vulkanTrace: GpuTrace,
    public val openGlTrace: GpuTrace,
) {
    public fun decodeCommands(): GpuCommandBuffer = GpuCommandCodec.decode(encodedCommands)

    public fun verifyAgainst(other: FrameCapture): List<String> {
        val problems = ArrayList<String>()
        if (fingerprint != other.fingerprint) problems.add("command fingerprint differs: $fingerprint vs ${other.fingerprint}")
        val vulkanDiff = TraceReplay.diff(vulkanTrace, other.vulkanTrace)
        if (!vulkanDiff.identical) {
            problems.add(
                "vulkan trace: " +
                    "" + vulkanDiff.describe(expected = vulkanTrace.lines, actual = other.vulkanTrace.lines),
            )
        }
        val glDiff = TraceReplay.diff(openGlTrace, other.openGlTrace)
        if (!glDiff.identical) {
            problems.add(
                "opengl trace: " +
                    "" + glDiff.describe(expected = openGlTrace.lines, actual = other.openGlTrace.lines),
            )
        }
        return problems
    }

    public companion object {
        public fun capture(
            buffer: GpuCommandBuffer,
            registry: GpuResourceRegistry? = null,
        ): FrameCapture =
            FrameCapture(
                label = buffer.label,
                encodedCommands = GpuCommandCodec.encode(buffer),
                fingerprint = buffer.fingerprint(),
                vulkanTrace = VulkanRecorder(registry).record(buffer),
                openGlTrace = OpenGlRecorder().record(buffer),
            )
    }
}

/** Ring of recent frame captures for replay debugging (bounded memory). */
public class ReplayRingBuffer(
    public val capacity: Int,
) {
    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val frames = ArrayDeque<FrameCapture>()

    public val size: Int get() = frames.size
    public val latest: FrameCapture? get() = frames.lastOrNull()

    public fun push(capture: FrameCapture) {
        frames.addLast(capture)
        while (frames.size > capacity) frames.removeFirst()
    }

    public fun frames(): List<FrameCapture> = frames.toList()

    /** Diffs each frame against the previous one; first frame diffs against itself. */
    public fun consecutiveDiffs(): List<TraceDiff> {
        val list = frames()
        return list.mapIndexed { index, capture ->
            if (index == 0) {
                TraceReplay.diff(capture.vulkanTrace, capture.vulkanTrace)
            } else {
                TraceReplay.diff(list[index - 1].vulkanTrace, capture.vulkanTrace)
            }
        }
    }
}
