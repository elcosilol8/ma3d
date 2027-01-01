package dev.ma3d.renderpbr

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.render.BlendMode
import dev.ma3d.render.Camera2d
import dev.ma3d.render.FilterMode
import dev.ma3d.render.SpriteBatch
import dev.ma3d.render.TextureId
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/*
 * GPU side of the 2D pipeline: packs [SpriteBatch] vertices into upload
 * buffers, derives pipeline variants from blend/filter state, records
 * [GpuCommand] streams for a frame, and provides the 2D post chain
 * (vignette, chromatic aberration, scanlines, palette quantization with
 * Bayer dithering) over the HDR [Framebuffer].
 */

/** Pipeline variant key: one graphics pipeline per blend/filter pair. */
public data class SpritePipelineKey(
    public val blend: BlendMode,
    public val filter: FilterMode,
) {
    /** Stable small integer id for pipeline caches. */
    public val id: Int get() = blend.ordinal * 2 + filter.ordinal
}

/** Resolves 2D resources to GPU handles; implemented by the backend. */
public interface SpriteGpuResources {
    public fun pipelineFor(key: SpritePipelineKey): PipelineHandle

    public fun descriptorSetFor(texture: TextureId): DescriptorSetHandle

    public val vertexBuffer: BufferHandle
    public val indexBuffer: BufferHandle
    public val renderPass: RenderPassHandle
    public val framebuffer: FramebufferHandle
}

/** Packed upload payload for one batch. */
public class SpriteUpload(
    public val vertexBytes: ByteArray,
    public val indexBytes: ByteArray,
    public val vertexCount: Int,
    public val indexCount: Int,
    public val indexType: IndexType,
) {
    public val vertexStrideBytes: Int get() = VERTEX_STRIDE_BYTES

    public companion object {
        /** x, y, u, v (4 floats) + rgba8 tint packed in one int. */
        public const val VERTEX_STRIDE_BYTES: Int = 20
    }
}

public object SpriteVertexPacker {
    /** Interleaves position/uv/tint little-endian, ready for upload. */
    public fun pack(batch: SpriteBatch): SpriteUpload {
        val vertexBuffer =
            ByteBuffer
                .allocate(batch.vertices.size * SpriteUpload.VERTEX_STRIDE_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN)
        for (vertex in batch.vertices) {
            vertexBuffer.putFloat(vertex.x)
            vertexBuffer.putFloat(vertex.y)
            vertexBuffer.putFloat(vertex.u)
            vertexBuffer.putFloat(vertex.v)
            vertexBuffer.putInt(packTint(vertex.tint.r, vertex.tint.g, vertex.tint.b, vertex.tint.a))
        }
        val use16 = batch.vertices.size <= 65535
        val indexBuffer =
            ByteBuffer
                .allocate(batch.indices.size * if (use16) 2 else 4)
                .order(ByteOrder.LITTLE_ENDIAN)
        for (index in batch.indices) {
            if (use16) indexBuffer.putShort(index.toShort()) else indexBuffer.putInt(index)
        }
        return SpriteUpload(
            vertexBuffer.array(),
            indexBuffer.array(),
            batch.vertices.size,
            batch.indices.size,
            if (use16) IndexType.UINT16 else IndexType.UINT32,
        )
    }

    public fun packTint(
        r: Float,
        g: Float,
        b: Float,
        a: Float,
    ): Int {
        fun byte(v: Float): Int = (v.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        return byte(r) or (byte(g) shl 8) or (byte(b) shl 16) or (byte(a) shl 24)
    }

    public fun unpackTint(packed: Int): FloatArray =
        floatArrayOf(
            (packed and 0xFF) / 255f,
            ((packed shr 8) and 0xFF) / 255f,
            ((packed shr 16) and 0xFF) / 255f,
            ((packed shr 24) and 0xFF) / 255f,
        )
}

/**
 * Orthographic view-projection for [Camera2d] as a column-major 4x4,
 * matching the push-constant layout the sprite shader expects:
 * viewProj (16 floats) + viewport size (2) + time (1) + padding (1).
 */
public object Camera2dUniforms {
    public const val PUSH_CONSTANT_BYTES: Int = 80

    public fun viewProjection(camera: Camera2d): FloatArray {
        val view = camera.viewSize
        val center = camera.effectivePosition()
        val angle = camera.rotation + camera.shakeRotation()
        val c = cos(-angle)
        val s = sin(-angle)
        val sx = 2f / view.x
        val sy = -2f / view.y
        // Column-major: rotate, scale to NDC (Y flipped), translate.
        return floatArrayOf(
            c * sx,
            s * sy,
            0f,
            0f,
            -s * sx,
            c * sy,
            0f,
            0f,
            0f,
            0f,
            1f,
            0f,
            -(c * center.x - s * center.y) * sx,
            -(s * center.x + c * center.y) * sy,
            0f,
            1f,
        )
    }

    public fun pushConstants(
        camera: Camera2d,
        timeSeconds: Float,
    ): ByteArray {
        val buffer =
            ByteBuffer.allocate(PUSH_CONSTANT_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        for (value in viewProjection(camera)) buffer.putFloat(value)
        buffer.putFloat(camera.viewportSize.x)
        buffer.putFloat(camera.viewportSize.y)
        buffer.putFloat(timeSeconds)
        buffer.putFloat(0f)
        return buffer.array()
    }

    /** Transforms a world point by [viewProjection]; test/debug helper. */
    public fun transform(
        matrix: FloatArray,
        point: Vec2,
    ): Vec2 {
        val x = matrix[0] * point.x + matrix[4] * point.y + matrix[12]
        val y = matrix[1] * point.x + matrix[5] * point.y + matrix[13]
        return Vec2(x, y)
    }
}

/** Records the command stream that draws one sprite batch. */
public object SpriteCommandRecorder {
    public fun record(
        batch: SpriteBatch,
        camera: Camera2d,
        resources: SpriteGpuResources,
        clearColor: dev.ma3d.render.Color,
        timeSeconds: Float = 0f,
    ): List<GpuCommand> {
        val upload = SpriteVertexPacker.pack(batch)
        val commands = mutableListOf<GpuCommand>()
        commands.add(
            GpuCommand.BeginRenderPass(
                resources.renderPass,
                resources.framebuffer,
                clearColors = listOf(clearColor),
            ),
        )
        commands.add(
            GpuCommand.SetViewport(
                Viewport(
                    width = camera.viewportSize.x,
                    height = camera.viewportSize.y,
                ),
            ),
        )
        commands.add(
            GpuCommand.SetScissor(
                ScissorRect(
                    width =
                        camera.viewportSize.x
                            .toInt()
                            .coerceAtLeast(1),
                    height =
                        camera.viewportSize.y
                            .toInt()
                            .coerceAtLeast(1),
                ),
            ),
        )
        commands.add(
            GpuCommand.PushConstants(
                ShaderStage.VERTEX,
                0,
                Camera2dUniforms.pushConstants(camera, timeSeconds),
            ),
        )
        commands.add(GpuCommand.BindVertexBuffers(0, listOf(resources.vertexBuffer)))
        commands.add(
            GpuCommand.BindIndexBuffer(resources.indexBuffer, 0, upload.indexType),
        )
        var boundPipeline: SpritePipelineKey? = null
        var boundTexture: TextureId? = null
        for (run in batch.runs) {
            val key = SpritePipelineKey(run.blend, run.filter)
            if (key != boundPipeline) {
                commands.add(
                    GpuCommand.BindGraphicsPipeline(resources.pipelineFor(key)),
                )
                boundPipeline = key
            }
            if (run.texture != boundTexture) {
                commands.add(
                    GpuCommand.BindDescriptorSets(
                        0,
                        listOf(resources.descriptorSetFor(run.texture)),
                    ),
                )
                boundTexture = run.texture
            }
            commands.add(
                GpuCommand.DrawIndexed(
                    indexCount = run.indexCount,
                    firstIndex = run.indexStart,
                ),
            )
        }
        commands.add(GpuCommand.EndRenderPass)
        return commands
    }

    /** Draw-call and state-change statistics for a recorded stream. */
    public fun statistics(commands: List<GpuCommand>): SpriteFrameStats {
        var draws = 0
        var pipelineBinds = 0
        var descriptorBinds = 0
        var triangles = 0
        for (command in commands) {
            when (command) {
                is GpuCommand.DrawIndexed -> {
                    draws++
                    triangles += command.indexCount / 3
                }
                is GpuCommand.BindGraphicsPipeline -> pipelineBinds++
                is GpuCommand.BindDescriptorSets -> descriptorBinds++
                else -> Unit
            }
        }
        return SpriteFrameStats(draws, pipelineBinds, descriptorBinds, triangles)
    }
}

public data class SpriteFrameStats(
    public val drawCalls: Int,
    public val pipelineBinds: Int,
    public val descriptorBinds: Int,
    public val triangles: Int,
)

/**
 * Ring-buffer allocator for per-frame sprite uploads: suballocates vertex
 * and index space, wraps when full, and reports the regions a backend must
 * flush. Frames in flight fence by frame index.
 */
public class SpriteRingBuffer(
    public val capacityBytes: Int,
    public val framesInFlight: Int = 3,
) {
    init {
        require(capacityBytes > 0) { "capacity must be positive" }
        require(framesInFlight > 0) { "framesInFlight must be positive" }
    }

    private var head: Int = 0
    private var frameStart: Int = 0
    private val frameHeads: IntArray = IntArray(framesInFlight)
    private var currentFrame: Long = 0L

    public data class Allocation(
        public val offset: Int,
        public val sizeBytes: Int,
        public val wrapped: Boolean,
    )

    public fun beginFrame() {
        frameStart = head
        frameHeads[(currentFrame % framesInFlight).toInt()] = head
        currentFrame++
    }

    /** Allocates [sizeBytes] aligned to 16; null when the frame overflows. */
    public fun allocate(sizeBytes: Int): Allocation? {
        require(sizeBytes > 0) { "allocation size must be positive" }
        val aligned = (sizeBytes + 15) and 15.inv()
        if (aligned > capacityBytes) return null
        var wrapped = false
        if (head + aligned > capacityBytes) {
            head = 0
            wrapped = true
        }
        val offset = head
        head += aligned
        return Allocation(offset, aligned, wrapped)
    }

    public fun usedThisFrame(): Int = if (head >= frameStart) head - frameStart else capacityBytes - frameStart + head

    public fun reset() {
        head = 0
        frameStart = 0
        currentFrame = 0L
    }
}

/** 2D post-processing over the HDR framebuffer (CPU reference). */
public object PostFx2d {
    /** Radial darkening; [strength] 0..1, [radius] in normalized units. */
    public fun vignette(
        framebuffer: Framebuffer,
        strength: Float,
        radius: Float = 0.75f,
        softness: Float = 0.45f,
    ) {
        require(strength in 0f..1f) { "strength must be in [0, 1]" }
        for (y in 0 until framebuffer.height) {
            for (x in 0 until framebuffer.width) {
                val nx = (x + 0.5f) / framebuffer.width * 2f - 1f
                val ny = (y + 0.5f) / framebuffer.height * 2f - 1f
                val distance = kotlin.math.sqrt(nx * nx + ny * ny)
                val edge = radius + softness
                val t = ((distance - radius) / (edge - radius)).coerceIn(0f, 1f)
                val factor = 1f - strength * t * t * (3f - 2f * t)
                framebuffer.setPixel(x, y, framebuffer.pixel(x, y) * factor)
            }
        }
    }

    /** Radial chromatic aberration: R/B sampled offset from center. */
    public fun chromaticAberration(
        framebuffer: Framebuffer,
        amountPixels: Float,
    ) {
        val source = copyOf(framebuffer)
        val cx = framebuffer.width * 0.5f
        val cy = framebuffer.height * 0.5f
        for (y in 0 until framebuffer.height) {
            for (x in 0 until framebuffer.width) {
                val dx = (x - cx) / cx
                val dy = (y - cy) / cy
                val r = sample(source, x + dx * amountPixels, y + dy * amountPixels).x
                val g = source.pixel(x, y).y
                val b = sample(source, x - dx * amountPixels, y - dy * amountPixels).z
                framebuffer.setPixel(x, y, Vec3(r, g, b))
            }
        }
    }

    /** CRT scanlines + aperture grille darkening. */
    public fun scanlines(
        framebuffer: Framebuffer,
        strength: Float,
        lineHeight: Int = 3,
    ) {
        require(lineHeight > 0) { "lineHeight must be positive" }
        for (y in 0 until framebuffer.height) {
            val phase = (y % lineHeight).toFloat() / lineHeight
            val factor = 1f - strength * (0.5f + 0.5f * cos(phase * 6.2831855f))
            for (x in 0 until framebuffer.width) {
                framebuffer.setPixel(x, y, framebuffer.pixel(x, y) * factor)
            }
        }
    }

    /**
     * Palette quantization: nearest palette color per pixel, with optional
     * 4x4 Bayer ordered dithering before the lookup (retro look).
     */
    public fun quantizeToPalette(
        framebuffer: Framebuffer,
        palette: List<Vec3>,
        ditherAmount: Float = 0f,
    ) {
        require(palette.isNotEmpty()) { "palette must not be empty" }
        for (y in 0 until framebuffer.height) {
            for (x in 0 until framebuffer.width) {
                var pixel = framebuffer.pixel(x, y)
                if (ditherAmount > 0f) {
                    val threshold = (BAYER4[y % 4][x % 4] / 16f - 0.5f) * ditherAmount
                    pixel = Vec3(pixel.x + threshold, pixel.y + threshold, pixel.z + threshold)
                }
                var best = palette[0]
                var bestDistance = Float.POSITIVE_INFINITY
                for (candidate in palette) {
                    val d = pixel - candidate
                    val distance = d.dot(d)
                    if (distance < bestDistance) {
                        bestDistance = distance
                        best = candidate
                    }
                }
                framebuffer.setPixel(x, y, best)
            }
        }
    }

    /** Integer-scale pixelation (downsample blocks to their mean). */
    public fun pixelate(
        framebuffer: Framebuffer,
        blockSize: Int,
    ) {
        require(blockSize > 1) { "blockSize must be > 1" }
        val source = copyOf(framebuffer)
        var by = 0
        while (by < framebuffer.height) {
            var bx = 0
            while (bx < framebuffer.width) {
                var sum = Vec3.ZERO
                var count = 0
                for (y in by until minOf(by + blockSize, framebuffer.height)) {
                    for (x in bx until minOf(bx + blockSize, framebuffer.width)) {
                        sum += source.pixel(x, y)
                        count++
                    }
                }
                val mean = sum * (1f / count)
                for (y in by until minOf(by + blockSize, framebuffer.height)) {
                    for (x in bx until minOf(bx + blockSize, framebuffer.width)) {
                        framebuffer.setPixel(x, y, mean)
                    }
                }
                bx += blockSize
            }
            by += blockSize
        }
    }

    private fun copyOf(framebuffer: Framebuffer): Framebuffer {
        val copy = Framebuffer(framebuffer.width, framebuffer.height)
        for (y in 0 until framebuffer.height) {
            for (x in 0 until framebuffer.width) {
                copy.setPixel(x, y, framebuffer.pixel(x, y))
            }
        }
        return copy
    }

    private fun sample(
        framebuffer: Framebuffer,
        x: Float,
        y: Float,
    ): Vec3 {
        val cx = floor(x).toInt().coerceIn(0, framebuffer.width - 1)
        val cy = floor(y).toInt().coerceIn(0, framebuffer.height - 1)
        return framebuffer.pixel(cx, cy)
    }

    private val BAYER4: Array<IntArray> =
        arrayOf(
            intArrayOf(0, 8, 2, 10),
            intArrayOf(12, 4, 14, 6),
            intArrayOf(3, 11, 1, 9),
            intArrayOf(15, 7, 13, 5),
        )
}
