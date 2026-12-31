package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.ScissorRect
import dev.ma3d.renderpbr.Viewport
import kotlin.math.abs
import kotlin.math.tan

/**
 * Projection / viewport / scissor mathematics shared by the GL and Vulkan
 * paths, kept pure so it is fully testable headless.
 *
 * Coordinate conventions, stated once:
 * - Ma3d clip space is OpenGL-style: right-handed, NDC z in [-1, 1]
 *   ([Mat4.perspective] already produces exactly that).
 * - The render-pbr [Viewport]/[ScissorRect] are expressed in framebuffer
 *   pixels with the origin at the TOP-left, like Vulkan and like every
 *   editor UI. OpenGL's glViewport/glScissor take a BOTTOM-left origin, so
 *   the GL translation flips Y against the framebuffer height. Vulkan takes
 *   the values as-is (with a negative-height viewport trick available for
 *   GL-style clip space, see [vulkanViewport]).
 */
public data class GlViewportRect(
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
)

public data class VulkanViewport(
    public val x: Float,
    public val y: Float,
    public val width: Float,
    public val height: Float,
    public val minDepth: Float,
    public val maxDepth: Float,
)

public object ViewportMath {
    /** Top-left-origin viewport -> glViewport arguments (bottom-left origin). */
    public fun toGlViewport(
        viewport: Viewport,
        framebufferHeight: Int,
    ): GlViewportRect {
        require(framebufferHeight > 0) { "framebufferHeight must be positive" }
        val height = viewport.height.toInt().coerceAtLeast(1)
        val yFromBottom = framebufferHeight - viewport.y.toInt() - height
        return GlViewportRect(
            x = viewport.x.toInt(),
            y = yFromBottom,
            width = viewport.width.toInt().coerceAtLeast(1),
            height = height,
        )
    }

    /** Top-left-origin scissor -> glScissor arguments (bottom-left origin). */
    public fun toGlScissor(
        scissor: ScissorRect,
        framebufferHeight: Int,
    ): GlViewportRect {
        require(framebufferHeight > 0) { "framebufferHeight must be positive" }
        return GlViewportRect(
            x = scissor.x,
            y = framebufferHeight - scissor.y - scissor.height,
            width = scissor.width,
            height = scissor.height,
        )
    }

    /**
     * Vulkan viewport that reproduces OpenGL clip space: negative height
     * (VK_KHR_maintenance1, core since Vulkan 1.1) flips Y in hardware so
     * the same projection matrix works on both backends.
     */
    public fun vulkanViewport(viewport: Viewport): VulkanViewport =
        VulkanViewport(
            x = viewport.x,
            y = viewport.y + viewport.height,
            width = viewport.width,
            height = -viewport.height,
            minDepth = viewport.minDepth,
            maxDepth = viewport.maxDepth,
        )

    /** Full-framebuffer viewport for a surface of [width]x[height] pixels. */
    public fun fullViewport(
        width: Int,
        height: Int,
    ): Viewport {
        require(width > 0 && height > 0) { "extent must be positive, got ${width}x$height" }
        return Viewport(0f, 0f, width.toFloat(), height.toFloat())
    }

    public fun fullScissor(
        width: Int,
        height: Int,
    ): ScissorRect {
        require(width > 0 && height > 0) { "extent must be positive, got ${width}x$height" }
        return ScissorRect(0, 0, width, height)
    }

    /**
     * Largest viewport with aspect [targetAspect] centered inside a
     * [width]x[height] framebuffer (letterbox/pillarbox). Returns the
     * viewport and the matching integer scissor.
     */
    public fun letterbox(
        width: Int,
        height: Int,
        targetAspect: Float,
    ): Pair<Viewport, ScissorRect> {
        require(width > 0 && height > 0) { "extent must be positive" }
        require(targetAspect > 0f) { "targetAspect must be positive" }
        val frameAspect = width.toFloat() / height.toFloat()
        val viewWidth: Float
        val viewHeight: Float
        if (frameAspect > targetAspect) {
            viewHeight = height.toFloat()
            viewWidth = viewHeight * targetAspect
        } else {
            viewWidth = width.toFloat()
            viewHeight = viewWidth / targetAspect
        }
        val x = (width - viewWidth) * 0.5f
        val y = (height - viewHeight) * 0.5f
        val viewport = Viewport(x, y, viewWidth, viewHeight)
        val scissor =
            ScissorRect(
                x.toInt(),
                y.toInt(),
                viewWidth.toInt().coerceAtLeast(1),
                viewHeight.toInt().coerceAtLeast(1),
            )
        return viewport to scissor
    }

    /** Clamps a scissor to the framebuffer; null when fully outside. */
    public fun clampScissor(
        scissor: ScissorRect,
        framebufferWidth: Int,
        framebufferHeight: Int,
    ): ScissorRect? {
        if (framebufferWidth <= 0 || framebufferHeight <= 0) return null
        return scissor.intersect(ScissorRect(0, 0, framebufferWidth, framebufferHeight))
    }

    /** Aspect ratio of an extent, guarding the minimized-window 0 height. */
    public fun aspect(
        width: Int,
        height: Int,
    ): Float = if (height <= 0) 1f else width.toFloat() / height.toFloat()

    /**
     * NDC -> framebuffer pixel (top-left origin). Inverse of [pixelToNdc].
     * NDC z is passed through in [Vec3.z].
     */
    public fun ndcToPixel(
        ndc: Vec3,
        viewport: Viewport,
    ): Vec3 =
        Vec3(
            viewport.x + (ndc.x * 0.5f + 0.5f) * viewport.width,
            viewport.y + (0.5f - ndc.y * 0.5f) * viewport.height,
            ndc.z,
        )

    /** Framebuffer pixel (top-left origin) + NDC depth -> NDC. */
    public fun pixelToNdc(
        pixelX: Float,
        pixelY: Float,
        ndcZ: Float,
        viewport: Viewport,
    ): Vec3 =
        Vec3(
            ((pixelX - viewport.x) / viewport.width) * 2f - 1f,
            1f - ((pixelY - viewport.y) / viewport.height) * 2f,
            ndcZ,
        )

    /**
     * Projects a world point to framebuffer pixels. Returns null when the
     * point is behind the camera (clip w <= 0), which is the case UI
     * overlays must handle instead of drawing mirrored markers.
     */
    public fun projectToPixel(
        world: Vec3,
        viewProjection: Mat4,
        viewport: Viewport,
    ): Vec3? {
        val clipX =
            viewProjection[0, 0] * world.x + viewProjection[0, 1] * world.y +
                viewProjection[0, 2] * world.z + viewProjection[0, 3]
        val clipY =
            viewProjection[1, 0] * world.x + viewProjection[1, 1] * world.y +
                viewProjection[1, 2] * world.z + viewProjection[1, 3]
        val clipZ =
            viewProjection[2, 0] * world.x + viewProjection[2, 1] * world.y +
                viewProjection[2, 2] * world.z + viewProjection[2, 3]
        val clipW =
            viewProjection[3, 0] * world.x + viewProjection[3, 1] * world.y +
                viewProjection[3, 2] * world.z + viewProjection[3, 3]
        if (clipW <= 0f) return null
        val ndc = Vec3(clipX / clipW, clipY / clipW, clipZ / clipW)
        return ndcToPixel(ndc, viewport)
    }

    public fun isInsideNdc(ndc: Vec3): Boolean = abs(ndc.x) <= 1f && abs(ndc.y) <= 1f && ndc.z in -1f..1f

    /**
     * Vertical FOV (radians) that keeps the horizontal FOV constant when the
     * aspect changes, and vice versa. Used on window resize so ultrawide
     * does not stretch the image.
     */
    public fun verticalFovForHorizontal(
        horizontalFovRadians: Float,
        aspect: Float,
    ): Float {
        require(aspect > 0f) { "aspect must be positive" }
        return 2f * kotlin.math.atan(tan(horizontalFovRadians * 0.5f) / aspect)
    }

    public fun horizontalFov(
        verticalFovRadians: Float,
        aspect: Float,
    ): Float {
        require(aspect > 0f) { "aspect must be positive" }
        return 2f * kotlin.math.atan(tan(verticalFovRadians * 0.5f) * aspect)
    }

    /**
     * Depth-buffer value (window space, [0,1]) for a view-space distance in
     * front of the camera under the standard GL perspective matrix. Shows
     * the classic non-linear distribution: most precision sits near [near].
     */
    public fun windowDepth(
        viewDistance: Float,
        near: Float,
        far: Float,
    ): Float {
        require(near > 0f && far > near) { "require 0 < near < far" }
        require(viewDistance > 0f) { "viewDistance must be positive" }
        val ndcZ = (far + near) / (far - near) - (2f * far * near) / ((far - near) * viewDistance)
        return ndcZ * 0.5f + 0.5f
    }

    /** Inverse of [windowDepth]: view distance from a depth-buffer sample. */
    public fun viewDistanceFromWindowDepth(
        windowDepth: Float,
        near: Float,
        far: Float,
    ): Float {
        require(near > 0f && far > near) { "require 0 < near < far" }
        val ndcZ = windowDepth * 2f - 1f
        return (2f * far * near) / ((far + near) - ndcZ * (far - near))
    }

    /**
     * Mouse pixel (top-left origin, GLFW convention) -> normalized device
     * coordinates for picking rays, Y up.
     */
    public fun mouseToNdc(
        mouseX: Double,
        mouseY: Double,
        windowWidth: Int,
        windowHeight: Int,
    ): Vec2 {
        require(windowWidth > 0 && windowHeight > 0) { "window extent must be positive" }
        return Vec2(
            (mouseX / windowWidth * 2.0 - 1.0).toFloat(),
            (1.0 - mouseY / windowHeight * 2.0).toFloat(),
        )
    }

    /** HiDPI scale: framebuffer pixels per window point, per axis. */
    public fun contentScale(
        windowWidth: Int,
        windowHeight: Int,
        framebufferWidth: Int,
        framebufferHeight: Int,
    ): Vec2 =
        Vec2(
            if (windowWidth > 0) framebufferWidth.toFloat() / windowWidth else 1f,
            if (windowHeight > 0) framebufferHeight.toFloat() / windowHeight else 1f,
        )
}
