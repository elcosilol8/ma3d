package dev.ma3d.gpulwjgl

import dev.ma3d.render.Color
import dev.ma3d.renderpbr.BlendState
import dev.ma3d.renderpbr.DepthStencilState
import dev.ma3d.renderpbr.RasterState
import dev.ma3d.renderpbr.ScissorRect
import dev.ma3d.renderpbr.Viewport

/**
 * GL state as data, plus the diff that turns a desired state into the
 * minimal list of [GlCall]s.
 *
 * This is the seam that makes the native backend testable: command mapping
 * and state diffing are pure functions producing [GlCall] values; only the
 * executor in GlBackend touches the driver. A test can assert "binding this
 * pipeline after that one emits exactly these calls" on a headless runner,
 * and the same list is what the real backend issues.
 */
public sealed interface GlCall {
    public data class BindFramebuffer(
        public val target: Int,
        public val framebuffer: Int,
    ) : GlCall

    public data class BindProgram(
        public val program: Int,
    ) : GlCall

    public data class BindVertexArray(
        public val vertexArray: Int,
    ) : GlCall

    public data class BindBuffer(
        public val target: Int,
        public val buffer: Int,
    ) : GlCall

    public data class BindBufferBase(
        public val target: Int,
        public val index: Int,
        public val buffer: Int,
    ) : GlCall

    public data class BindBufferRange(
        public val target: Int,
        public val index: Int,
        public val buffer: Int,
        public val offset: Long,
        public val size: Long,
    ) : GlCall

    public data class ActiveTexture(
        public val unit: Int,
    ) : GlCall

    public data class BindTexture(
        public val target: Int,
        public val texture: Int,
    ) : GlCall

    public data class BindSampler(
        public val unit: Int,
        public val sampler: Int,
    ) : GlCall

    public data class ViewportCall(
        public val x: Int,
        public val y: Int,
        public val width: Int,
        public val height: Int,
    ) : GlCall

    public data class DepthRange(
        public val near: Double,
        public val far: Double,
    ) : GlCall

    public data class ScissorCall(
        public val x: Int,
        public val y: Int,
        public val width: Int,
        public val height: Int,
    ) : GlCall

    public data class Enable(
        public val capability: Int,
    ) : GlCall

    public data class Disable(
        public val capability: Int,
    ) : GlCall

    public data class BlendFuncSeparate(
        public val srcRgb: Int,
        public val dstRgb: Int,
        public val srcAlpha: Int,
        public val dstAlpha: Int,
    ) : GlCall

    public data class BlendEquationSeparate(
        public val modeRgb: Int,
        public val modeAlpha: Int,
    ) : GlCall

    public data class BlendColor(
        public val r: Float,
        public val g: Float,
        public val b: Float,
        public val a: Float,
    ) : GlCall

    public data class ColorMask(
        public val r: Boolean,
        public val g: Boolean,
        public val b: Boolean,
        public val a: Boolean,
    ) : GlCall

    public data class DepthFunc(
        public val func: Int,
    ) : GlCall

    public data class DepthMask(
        public val write: Boolean,
    ) : GlCall

    public data class StencilFunc(
        public val func: Int,
        public val reference: Int,
        public val mask: Int,
    ) : GlCall

    public data class CullFace(
        public val mode: Int,
    ) : GlCall

    public data class FrontFaceCall(
        public val mode: Int,
    ) : GlCall

    public data class PolygonModeCall(
        public val face: Int,
        public val mode: Int,
    ) : GlCall

    public data class LineWidth(
        public val width: Float,
    ) : GlCall

    public data class PolygonOffset(
        public val factor: Float,
        public val units: Float,
    ) : GlCall

    public data class ClearColor(
        public val r: Float,
        public val g: Float,
        public val b: Float,
        public val a: Float,
    ) : GlCall

    public data class ClearDepth(
        public val depth: Double,
    ) : GlCall

    public data class ClearStencil(
        public val stencil: Int,
    ) : GlCall

    public data class Clear(
        public val mask: Int,
    ) : GlCall

    public data class DrawArrays(
        public val mode: Int,
        public val first: Int,
        public val count: Int,
    ) : GlCall

    public data class DrawArraysInstanced(
        public val mode: Int,
        public val first: Int,
        public val count: Int,
        public val instanceCount: Int,
    ) : GlCall

    public data class DrawElements(
        public val mode: Int,
        public val count: Int,
        public val indexType: Int,
        public val offsetBytes: Long,
    ) : GlCall

    public data class DrawElementsInstanced(
        public val mode: Int,
        public val count: Int,
        public val indexType: Int,
        public val offsetBytes: Long,
        public val instanceCount: Int,
    ) : GlCall

    public data class DrawElementsBaseVertex(
        public val mode: Int,
        public val count: Int,
        public val indexType: Int,
        public val offsetBytes: Long,
        public val baseVertex: Int,
        public val instanceCount: Int,
    ) : GlCall

    public data class DrawIndirect(
        public val mode: Int,
        public val offsetBytes: Long,
        public val indexed: Boolean,
        public val indexType: Int,
    ) : GlCall

    public data class DispatchCompute(
        public val groupsX: Int,
        public val groupsY: Int,
        public val groupsZ: Int,
    ) : GlCall

    public data class MemoryBarrier(
        public val bits: Int,
    ) : GlCall

    public data class BufferSubData(
        public val target: Int,
        public val buffer: Int,
        public val offset: Long,
        public val data: ByteArray,
    ) : GlCall {
        override fun equals(other: Any?): Boolean =
            other is BufferSubData &&
                target == other.target &&
                buffer == other.buffer &&
                offset == other.offset &&
                data.contentEquals(other.data)

        override fun hashCode(): Int = 31 * buffer + data.contentHashCode()
    }

    public data class CopyBufferSubData(
        public val srcBuffer: Int,
        public val dstBuffer: Int,
        public val srcOffset: Long,
        public val dstOffset: Long,
        public val size: Long,
    ) : GlCall

    public data class ClearBufferData(
        public val buffer: Int,
        public val offset: Long,
        public val size: Long,
        public val value: Int,
    ) : GlCall

    public data class GenerateMipmaps(
        public val target: Int,
        public val texture: Int,
    ) : GlCall

    public data class BlitFramebuffer(
        public val srcFramebuffer: Int,
        public val dstFramebuffer: Int,
        public val srcWidth: Int,
        public val srcHeight: Int,
        public val dstWidth: Int,
        public val dstHeight: Int,
        public val mask: Int,
        public val filter: Int,
    ) : GlCall

    /** Push constants emulated as a vec4-array uniform upload (GL 3.3 has none). */
    public data class UniformPushConstants(
        public val program: Int,
        public val offset: Int,
        public val data: ByteArray,
    ) : GlCall {
        override fun equals(other: Any?): Boolean =
            other is UniformPushConstants &&
                program == other.program &&
                offset == other.offset &&
                data.contentEquals(other.data)

        override fun hashCode(): Int = 31 * program + data.contentHashCode()
    }

    public data class TexSubImageFromBuffer(
        public val texture: Int,
        public val target: Int,
        public val mip: Int,
        public val width: Int,
        public val height: Int,
        public val format: Int,
        public val type: Int,
        public val buffer: Int,
        public val bufferOffset: Long,
    ) : GlCall

    public data class GetTexImageToBuffer(
        public val texture: Int,
        public val target: Int,
        public val mip: Int,
        public val format: Int,
        public val type: Int,
        public val buffer: Int,
        public val bufferOffset: Long,
    ) : GlCall

    public data class BlitTextureCall(
        public val srcTexture: Int,
        public val srcTarget: Int,
        public val dstTexture: Int,
        public val dstTarget: Int,
        public val srcWidth: Int,
        public val srcHeight: Int,
        public val dstWidth: Int,
        public val dstHeight: Int,
        public val filter: Int,
    ) : GlCall

    public data class CopyTextureCall(
        public val srcTexture: Int,
        public val srcTarget: Int,
        public val dstTexture: Int,
        public val dstTarget: Int,
        public val width: Int,
        public val height: Int,
    ) : GlCall

    public data class DebugLabel(
        public val name: String,
    ) : GlCall

    public data object EndDebugLabel : GlCall

    /** A command GL 3.3 cannot express; recorded, never silently dropped. */
    public data class Unsupported(
        public val description: String,
        public val reason: String,
    ) : GlCall
}

/** Complete fixed-function state a graphics pipeline fixes in GL. */
public data class GlPipelineState(
    public val blend: BlendState = BlendState.OPAQUE,
    public val depthStencil: DepthStencilState = DepthStencilState(),
    public val raster: RasterState = RasterState(),
) {
    public companion object {
        public val DEFAULT: GlPipelineState = GlPipelineState()
    }
}

/** Dynamic state tracked across a command stream. */
public data class GlDynamicState(
    public val viewport: Viewport? = null,
    public val scissor: ScissorRect? = null,
    public val blendConstants: Color = Color.BLACK,
    public val depthBiasConstant: Float = 0f,
    public val depthBiasSlope: Float = 0f,
    public val stencilReference: Int = 0,
)

/**
 * Computes the minimal [GlCall] list moving GL from one pipeline state to
 * another. Identical states diff to nothing, which is where most of the
 * state-change savings in a real frame come from.
 */
public object GlStateDiff {
    // Capability constants (Khronos registry), kept local so this file is
    // readable without cross-referencing LWJGL classes.
    public const val GL_BLEND: Int = 0x0BE2
    public const val GL_DEPTH_TEST: Int = 0x0B71
    public const val GL_STENCIL_TEST: Int = 0x0B90
    public const val GL_CULL_FACE: Int = 0x0B44
    public const val GL_SCISSOR_TEST: Int = 0x0C11
    public const val GL_POLYGON_OFFSET_FILL: Int = 0x8037
    public const val GL_FRAMEBUFFER_SRGB: Int = 0x8DB9
    public const val GL_MULTISAMPLE: Int = 0x809D
    public const val GL_FRONT_AND_BACK: Int = 0x0408

    public fun diff(
        from: GlPipelineState?,
        to: GlPipelineState,
    ): List<GlCall> {
        val calls = mutableListOf<GlCall>()
        diffBlend(from?.blend, to.blend, calls)
        diffDepthStencil(from?.depthStencil, to.depthStencil, calls)
        diffRaster(from?.raster, to.raster, calls)
        return calls
    }

    private fun diffBlend(
        from: BlendState?,
        to: BlendState,
        calls: MutableList<GlCall>,
    ) {
        if (from == to) return
        if (from == null || from.enabled != to.enabled) {
            calls.add(if (to.enabled) GlCall.Enable(GL_BLEND) else GlCall.Disable(GL_BLEND))
        }
        if (to.enabled && (from == null || !from.enabled || blendFactorsDiffer(from, to))) {
            calls.add(
                GlCall.BlendFuncSeparate(
                    GlEnums.blendFactor(to.srcColor),
                    GlEnums.blendFactor(to.dstColor),
                    GlEnums.blendFactor(to.srcAlpha),
                    GlEnums.blendFactor(to.dstAlpha),
                ),
            )
            calls.add(
                GlCall.BlendEquationSeparate(
                    GlEnums.blendOp(to.colorOp),
                    GlEnums.blendOp(to.alphaOp),
                ),
            )
        }
        if (from == null || from.writeMask != to.writeMask) {
            calls.add(
                GlCall.ColorMask(
                    r = to.writeMask and 0x1 != 0,
                    g = to.writeMask and 0x2 != 0,
                    b = to.writeMask and 0x4 != 0,
                    a = to.writeMask and 0x8 != 0,
                ),
            )
        }
    }

    private fun blendFactorsDiffer(
        a: BlendState,
        b: BlendState,
    ): Boolean =
        a.srcColor != b.srcColor ||
            a.dstColor != b.dstColor ||
            a.srcAlpha != b.srcAlpha ||
            a.dstAlpha != b.dstAlpha ||
            a.colorOp != b.colorOp ||
            a.alphaOp != b.alphaOp

    private fun diffDepthStencil(
        from: DepthStencilState?,
        to: DepthStencilState,
        calls: MutableList<GlCall>,
    ) {
        if (from == to) return
        if (from == null || from.depthTest != to.depthTest) {
            calls.add(if (to.depthTest) GlCall.Enable(GL_DEPTH_TEST) else GlCall.Disable(GL_DEPTH_TEST))
        }
        if (to.depthTest && (from == null || !from.depthTest || from.depthCompare != to.depthCompare)) {
            calls.add(GlCall.DepthFunc(GlEnums.compareOp(to.depthCompare)))
        }
        if (from == null || from.depthWrite != to.depthWrite) {
            calls.add(GlCall.DepthMask(to.depthWrite))
        }
        if (from == null || from.stencilTest != to.stencilTest) {
            calls.add(if (to.stencilTest) GlCall.Enable(GL_STENCIL_TEST) else GlCall.Disable(GL_STENCIL_TEST))
        }
        val biasChanged =
            from == null || from.depthBiasConstant != to.depthBiasConstant || from.depthBiasSlope != to.depthBiasSlope
        if (biasChanged) {
            val biasActive = to.depthBiasConstant != 0f || to.depthBiasSlope != 0f
            calls.add(if (biasActive) GlCall.Enable(GL_POLYGON_OFFSET_FILL) else GlCall.Disable(GL_POLYGON_OFFSET_FILL))
            if (biasActive) {
                // Vulkan constant is in depth units; GL units are the same
                // order of magnitude for the small biases shadow maps use.
                calls.add(GlCall.PolygonOffset(to.depthBiasSlope, to.depthBiasConstant))
            }
        }
    }

    private fun diffRaster(
        from: RasterState?,
        to: RasterState,
        calls: MutableList<GlCall>,
    ) {
        if (from == to) return
        if (from == null || from.cullMode != to.cullMode) {
            val glCull = GlEnums.cullMode(to.cullMode)
            if (glCull == null) {
                calls.add(GlCall.Disable(GL_CULL_FACE))
            } else {
                calls.add(GlCall.Enable(GL_CULL_FACE))
                calls.add(GlCall.CullFace(glCull))
            }
        }
        if (from == null || from.frontFace != to.frontFace) {
            calls.add(GlCall.FrontFaceCall(GlEnums.frontFace(to.frontFace)))
        }
        if (from == null || from.polygonMode != to.polygonMode) {
            calls.add(GlCall.PolygonModeCall(GL_FRONT_AND_BACK, GlEnums.polygonMode(to.polygonMode)))
        }
        if (from == null || from.lineWidth != to.lineWidth) {
            calls.add(GlCall.LineWidth(to.lineWidth))
        }
    }

    /**
     * Calls for the dynamic state of a draw: viewport/scissor (Y-flipped
     * against [framebufferHeight]), blend constants, depth bias and
     * stencil reference, diffed against what GL already has.
     */
    public fun diffDynamic(
        from: GlDynamicState,
        to: GlDynamicState,
        framebufferHeight: Int,
    ): List<GlCall> {
        val calls = mutableListOf<GlCall>()
        if (to.viewport != null && to.viewport != from.viewport) {
            val rect = ViewportMath.toGlViewport(to.viewport, framebufferHeight)
            calls.add(GlCall.ViewportCall(rect.x, rect.y, rect.width, rect.height))
            if (to.viewport.minDepth != 0f || to.viewport.maxDepth != 1f) {
                calls.add(GlCall.DepthRange(to.viewport.minDepth.toDouble(), to.viewport.maxDepth.toDouble()))
            }
        }
        if (to.scissor != from.scissor) {
            if (to.scissor == null) {
                calls.add(GlCall.Disable(GL_SCISSOR_TEST))
            } else {
                if (from.scissor == null) calls.add(GlCall.Enable(GL_SCISSOR_TEST))
                val rect = ViewportMath.toGlScissor(to.scissor, framebufferHeight)
                calls.add(GlCall.ScissorCall(rect.x, rect.y, rect.width, rect.height))
            }
        }
        if (to.blendConstants != from.blendConstants) {
            val c = to.blendConstants
            calls.add(GlCall.BlendColor(c.r, c.g, c.b, c.a))
        }
        if (to.depthBiasConstant != from.depthBiasConstant || to.depthBiasSlope != from.depthBiasSlope) {
            val active = to.depthBiasConstant != 0f || to.depthBiasSlope != 0f
            calls.add(if (active) GlCall.Enable(GL_POLYGON_OFFSET_FILL) else GlCall.Disable(GL_POLYGON_OFFSET_FILL))
            if (active) calls.add(GlCall.PolygonOffset(to.depthBiasSlope, to.depthBiasConstant))
        }
        if (to.stencilReference != from.stencilReference) {
            calls.add(GlCall.StencilFunc(GlEnums.compareOp(dev.ma3d.renderpbr.CompareOp.ALWAYS), to.stencilReference, 0xFF))
        }
        return calls
    }
}
