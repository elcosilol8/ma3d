package dev.ma3d.gpulwjgl

import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL13
import org.lwjgl.opengl.GL14
import org.lwjgl.opengl.GL15
import org.lwjgl.opengl.GL20
import org.lwjgl.opengl.GL30
import org.lwjgl.opengl.GL31
import org.lwjgl.opengl.GL32
import org.lwjgl.opengl.GL33
import org.lwjgl.opengl.GL40
import org.lwjgl.opengl.GL42
import org.lwjgl.opengl.GL43
import org.lwjgl.system.MemoryUtil

/**
 * Issues [GlCall]s to the driver. This is the only place mapped commands
 * become GL calls; version-gated calls (compute, indirect, memory barriers,
 * debug groups) check the context version and degrade to a counted no-op
 * with a recorded reason instead of calling a missing entry point.
 */
public class GlCallExecutor(
    private val backend: GlBackend,
) {
    private val version: GlVersion = backend.capabilities.version
    private var currentProgram: Int = 0
    private var debugDepth: Int = 0

    public var callsIssued: Int = 0
        private set
    public var callsSkipped: Int = 0
        private set
    public val skipReasons: MutableList<String> = mutableListOf()

    // Exhaustive dispatch over the sealed GlCall hierarchy, one branch per
    // GL entry point; see GlCommandMapper.mapCommand for the same pattern.
    @Suppress("CyclomaticComplexMethod")
    public fun apply(call: GlCall) {
        callsIssued++
        when (call) {
            is GlCall.BindFramebuffer -> GL30.glBindFramebuffer(call.target, call.framebuffer)
            is GlCall.BindProgram -> {
                currentProgram = call.program
                GL20.glUseProgram(call.program)
            }
            is GlCall.BindVertexArray -> GL30.glBindVertexArray(call.vertexArray)
            is GlCall.BindBuffer -> GL15.glBindBuffer(call.target, call.buffer)
            is GlCall.BindBufferBase -> GL30.glBindBufferBase(call.target, call.index, call.buffer)
            is GlCall.BindBufferRange ->
                GL30.glBindBufferRange(call.target, call.index, call.buffer, call.offset, call.size)
            is GlCall.ActiveTexture -> GL13.glActiveTexture(call.unit)
            is GlCall.BindTexture -> GL11.glBindTexture(call.target, call.texture)
            is GlCall.BindSampler -> GL33.glBindSampler(call.unit, call.sampler)
            is GlCall.ViewportCall -> GL11.glViewport(call.x, call.y, call.width, call.height)
            is GlCall.DepthRange -> GL11.glDepthRange(call.near, call.far)
            is GlCall.ScissorCall -> GL11.glScissor(call.x, call.y, call.width, call.height)
            is GlCall.Enable -> GL11.glEnable(call.capability)
            is GlCall.Disable -> GL11.glDisable(call.capability)
            is GlCall.BlendFuncSeparate ->
                GL14.glBlendFuncSeparate(call.srcRgb, call.dstRgb, call.srcAlpha, call.dstAlpha)
            is GlCall.BlendEquationSeparate -> GL20.glBlendEquationSeparate(call.modeRgb, call.modeAlpha)
            is GlCall.BlendColor -> GL14.glBlendColor(call.r, call.g, call.b, call.a)
            is GlCall.ColorMask -> GL11.glColorMask(call.r, call.g, call.b, call.a)
            is GlCall.DepthFunc -> GL11.glDepthFunc(call.func)
            is GlCall.DepthMask -> GL11.glDepthMask(call.write)
            is GlCall.StencilFunc -> GL11.glStencilFunc(call.func, call.reference, call.mask)
            is GlCall.CullFace -> GL11.glCullFace(call.mode)
            is GlCall.FrontFaceCall -> GL11.glFrontFace(call.mode)
            is GlCall.PolygonModeCall -> GL11.glPolygonMode(call.face, call.mode)
            is GlCall.LineWidth -> GL11.glLineWidth(call.width)
            is GlCall.PolygonOffset -> GL11.glPolygonOffset(call.factor, call.units)
            is GlCall.ClearColor -> GL11.glClearColor(call.r, call.g, call.b, call.a)
            is GlCall.ClearDepth -> GL11.glClearDepth(call.depth)
            is GlCall.ClearStencil -> GL11.glClearStencil(call.stencil)
            is GlCall.Clear -> GL11.glClear(call.mask)
            is GlCall.DrawArrays -> GL11.glDrawArrays(call.mode, call.first, call.count)
            is GlCall.DrawArraysInstanced ->
                GL31.glDrawArraysInstanced(call.mode, call.first, call.count, call.instanceCount)
            is GlCall.DrawElements ->
                GL11.glDrawElements(call.mode, call.count, call.indexType, call.offsetBytes)
            is GlCall.DrawElementsInstanced ->
                GL31.glDrawElementsInstanced(
                    call.mode,
                    call.count,
                    call.indexType,
                    call.offsetBytes,
                    call.instanceCount,
                )
            is GlCall.DrawElementsBaseVertex -> drawElementsBaseVertex(call)
            is GlCall.DrawIndirect -> drawIndirect(call)
            is GlCall.DispatchCompute ->
                if (version >= GlVersion(4, 3)) {
                    GL43.glDispatchCompute(call.groupsX, call.groupsY, call.groupsZ)
                } else {
                    skip("DispatchCompute needs GL 4.3, context is $version")
                }
            is GlCall.MemoryBarrier ->
                if (version >= GlVersion(4, 2)) {
                    GL42.glMemoryBarrier(call.bits)
                } else {
                    // On the 3.3 baseline there are no image units or SSBOs
                    // to make visible; framebuffer/texture coherence is
                    // implicit. Declared no-op, counted.
                    skip("MemoryBarrier is implicit on GL $version (no image/SSBO writes)")
                }
            is GlCall.BufferSubData -> bufferSubData(call)
            is GlCall.CopyBufferSubData -> copyBufferSubData(call)
            is GlCall.ClearBufferData -> clearBufferData(call)
            is GlCall.GenerateMipmaps ->
                withTextureBound(call.target, call.texture) {
                    GL30.glGenerateMipmap(call.target)
                }
            is GlCall.BlitFramebuffer -> blitFramebuffer(call)
            is GlCall.UniformPushConstants -> uniformPushConstants(call)
            is GlCall.TexSubImageFromBuffer -> texSubImageFromBuffer(call)
            is GlCall.GetTexImageToBuffer -> getTexImageToBuffer(call)
            is GlCall.BlitTextureCall -> blitTexture(call)
            is GlCall.CopyTextureCall -> copyTexture(call)
            is GlCall.DebugLabel ->
                if (version >= GlVersion(4, 3)) {
                    GL43.glPushDebugGroup(GL43.GL_DEBUG_SOURCE_APPLICATION, 0, call.name)
                    debugDepth++
                } else {
                    skip("debug groups need GL 4.3/KHR_debug, context is $version")
                }
            is GlCall.EndDebugLabel ->
                if (version >= GlVersion(4, 3) && debugDepth > 0) {
                    GL43.glPopDebugGroup()
                    debugDepth--
                }
            is GlCall.Unsupported -> skip("${call.description}: ${call.reason}")
        }
    }

    private fun skip(reason: String) {
        callsSkipped++
        skipReasons.add(reason)
    }

    private fun drawElementsBaseVertex(call: GlCall.DrawElementsBaseVertex) {
        when {
            call.instanceCount <= 1 ->
                GL32.glDrawElementsBaseVertex(
                    call.mode,
                    call.count,
                    call.indexType,
                    call.offsetBytes,
                    call.baseVertex,
                )
            version >= GlVersion(4, 2) ->
                GL42.glDrawElementsInstancedBaseVertex(
                    call.mode,
                    call.count,
                    call.indexType,
                    call.offsetBytes,
                    call.instanceCount,
                    call.baseVertex,
                )
            else -> {
                // GL 3.3 lacks instanced base-vertex; repeat the draw.
                // Correct unless per-instance attributes use a divisor,
                // which this layer does not set up yet.
                repeat(call.instanceCount) {
                    GL32.glDrawElementsBaseVertex(
                        call.mode,
                        call.count,
                        call.indexType,
                        call.offsetBytes,
                        call.baseVertex,
                    )
                }
            }
        }
    }

    private fun drawIndirect(call: GlCall.DrawIndirect) {
        if (version < GlVersion(4, 0)) {
            skip("DrawIndirect needs GL 4.0, context is $version")
            return
        }
        if (call.indexed) {
            GL40.glDrawElementsIndirect(call.mode, call.indexType, call.offsetBytes)
        } else {
            GL40.glDrawArraysIndirect(call.mode, call.offsetBytes)
        }
    }

    private fun bufferSubData(call: GlCall.BufferSubData) {
        GL15.glBindBuffer(call.target, call.buffer)
        val direct = directBytes(call.data)
        try {
            GL15.glBufferSubData(call.target, call.offset, direct)
        } finally {
            MemoryUtil.memFree(direct)
            GL15.glBindBuffer(call.target, 0)
        }
    }

    private fun copyBufferSubData(call: GlCall.CopyBufferSubData) {
        GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, call.srcBuffer)
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, call.dstBuffer)
        GL31.glCopyBufferSubData(
            GL31.GL_COPY_READ_BUFFER,
            GL31.GL_COPY_WRITE_BUFFER,
            call.srcOffset,
            call.dstOffset,
            call.size,
        )
        GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, 0)
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, 0)
    }

    private fun clearBufferData(call: GlCall.ClearBufferData) {
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, call.buffer)
        if (version >= GlVersion(4, 3)) {
            val value = MemoryUtil.memAllocInt(1)
            try {
                value.put(0, call.value)
                GL43.glClearBufferSubData(
                    GL31.GL_COPY_WRITE_BUFFER,
                    GL30.GL_R32UI,
                    call.offset,
                    call.size,
                    GL30.GL_RED_INTEGER,
                    GL11.GL_UNSIGNED_INT,
                    value,
                )
            } finally {
                MemoryUtil.memFree(value)
            }
        } else {
            // Fill via repeated glBufferSubData chunks of the 4-byte value.
            val chunkBytes = 64 * 1024
            val chunk = ByteArray(chunkBytes)
            var i = 0
            while (i < chunkBytes) {
                chunk[i] = (call.value and 0xFF).toByte()
                chunk[i + 1] = ((call.value ushr 8) and 0xFF).toByte()
                chunk[i + 2] = ((call.value ushr 16) and 0xFF).toByte()
                chunk[i + 3] = ((call.value ushr 24) and 0xFF).toByte()
                i += 4
            }
            val direct = directBytes(chunk)
            try {
                var written = 0L
                while (written < call.size) {
                    val amount = minOf(chunkBytes.toLong(), call.size - written).toInt()
                    direct.position(0)
                    direct.limit(amount)
                    GL15.glBufferSubData(GL31.GL_COPY_WRITE_BUFFER, call.offset + written, direct)
                    written += amount
                }
            } finally {
                MemoryUtil.memFree(direct)
            }
        }
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, 0)
    }

    private fun blitFramebuffer(call: GlCall.BlitFramebuffer) {
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, call.srcFramebuffer)
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, call.dstFramebuffer)
        GL30.glBlitFramebuffer(
            0,
            0,
            call.srcWidth,
            call.srcHeight,
            0,
            0,
            call.dstWidth,
            call.dstHeight,
            call.mask,
            call.filter,
        )
        GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, 0)
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, 0)
    }

    private fun uniformPushConstants(call: GlCall.UniformPushConstants) {
        if (call.program != currentProgram) {
            GL20.glUseProgram(call.program)
            currentProgram = call.program
        }
        val location = GL20.glGetUniformLocation(call.program, "uPushConstants")
        if (location < 0) {
            skip("PushConstants: program has no uPushConstants uniform; upload dropped (declared)")
            return
        }
        val floats = FloatArray(call.data.size / 4)
        val buffer =
            java.nio.ByteBuffer
                .wrap(call.data)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().get(floats)
        val direct = directFloats(floats)
        try {
            // Offset is in bytes; vec4 slots are 16 bytes. Partial-slot
            // offsets are rounded down to the slot, documented behavior.
            GL20.glUniform4fv(location + call.offset / 16, direct)
        } finally {
            MemoryUtil.memFree(direct)
        }
    }

    private fun texSubImageFromBuffer(call: GlCall.TexSubImageFromBuffer) {
        GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, call.buffer)
        withTextureBound(call.target, call.texture) {
            GL11.glTexSubImage2D(
                call.target,
                call.mip,
                0,
                0,
                call.width,
                call.height,
                call.format,
                call.type,
                call.bufferOffset,
            )
        }
        GL15.glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0)
    }

    private fun getTexImageToBuffer(call: GlCall.GetTexImageToBuffer) {
        GL15.glBindBuffer(GL_PIXEL_PACK_BUFFER, call.buffer)
        withTextureBound(call.target, call.texture) {
            GL11.glGetTexImage(call.target, call.mip, call.format, call.type, call.bufferOffset)
        }
        GL15.glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
    }

    /**
     * Binds [name] on the active unit for [block], restoring the unit's
     * previous texture afterwards: an upload/mipmap command recorded
     * between draws must not unbind a texture a later draw samples
     * (e.g. the shadow atlas on unit 1).
     */
    private inline fun withTextureBound(
        target: Int,
        name: Int,
        block: () -> Unit,
    ) {
        val previous =
            when (target) {
                GL11.GL_TEXTURE_2D -> GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D)
                GL13.GL_TEXTURE_CUBE_MAP -> GL11.glGetInteger(GL13.GL_TEXTURE_BINDING_CUBE_MAP)
                else -> 0
            }
        GL11.glBindTexture(target, name)
        try {
            block()
        } finally {
            GL11.glBindTexture(target, previous)
        }
    }

    private fun blitTexture(call: GlCall.BlitTextureCall) {
        val srcFbo = GL30.glGenFramebuffers()
        val dstFbo = GL30.glGenFramebuffers()
        try {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, srcFbo)
            GL30.glFramebufferTexture2D(
                GL30.GL_READ_FRAMEBUFFER,
                GL30.GL_COLOR_ATTACHMENT0,
                call.srcTarget,
                call.srcTexture,
                0,
            )
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, dstFbo)
            GL30.glFramebufferTexture2D(
                GL30.GL_DRAW_FRAMEBUFFER,
                GL30.GL_COLOR_ATTACHMENT0,
                call.dstTarget,
                call.dstTexture,
                0,
            )
            GL30.glBlitFramebuffer(
                0,
                0,
                call.srcWidth,
                call.srcHeight,
                0,
                0,
                call.dstWidth,
                call.dstHeight,
                GL11.GL_COLOR_BUFFER_BIT,
                call.filter,
            )
        } finally {
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, 0)
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, 0)
            GL30.glDeleteFramebuffers(srcFbo)
            GL30.glDeleteFramebuffers(dstFbo)
        }
    }

    private fun copyTexture(call: GlCall.CopyTextureCall) {
        blitTexture(
            GlCall.BlitTextureCall(
                srcTexture = call.srcTexture,
                srcTarget = call.srcTarget,
                dstTexture = call.dstTexture,
                dstTarget = call.dstTarget,
                srcWidth = call.width,
                srcHeight = call.height,
                dstWidth = call.width,
                dstHeight = call.height,
                filter = GL11.GL_NEAREST,
            ),
        )
    }

    public companion object {
        public const val GL_PIXEL_UNPACK_BUFFER: Int = 0x88EC
        public const val GL_PIXEL_PACK_BUFFER: Int = 0x88EB
    }
}
