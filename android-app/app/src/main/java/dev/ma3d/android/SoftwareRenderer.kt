package dev.ma3d.android

import android.graphics.Canvas
import android.graphics.Paint
import android.view.SurfaceHolder

/**
 * Software renderer for the GameActivity surface: interprets the
 * scene's [DrawCommand] list onto a locked [Canvas]. This is the
 * bring-up path proving surface + input + fixed-step simulation on
 * device and emulator; the GPU (Vulkan/GLES) presenter replaces this
 * class behind the same draw-list boundary.
 */
public class SoftwareRenderer {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            textAlign = Paint.Align.CENTER
        }

    /**
     * Locks the surface canvas, draws [commands] and posts. Returns
     * false when the surface is not ready (destroyed mid-frame,
     * zero size) so the caller can skip without crashing — a normal
     * occurrence during rotation and backgrounding.
     */
    public fun render(
        holder: SurfaceHolder,
        commands: List<DrawCommand>,
    ): Boolean {
        if (!holder.surface.isValid) return false
        val canvas: Canvas =
            try {
                holder.lockCanvas() ?: return false
            } catch (e: IllegalArgumentException) {
                // Surface destroyed between the validity check and the lock.
                return false
            }
        try {
            draw(canvas, commands)
        } finally {
            try {
                holder.unlockCanvasAndPost(canvas)
            } catch (e: IllegalStateException) {
                // Surface went away while drawing; the frame is dropped.
                return false
            }
        }
        return true
    }

    public fun draw(
        canvas: Canvas,
        commands: List<DrawCommand>,
    ) {
        for (command in commands) {
            when (command) {
                is DrawCommand.Clear -> canvas.drawColor(command.argb)
                is DrawCommand.Circle -> {
                    fillPaint.color = command.argb
                    canvas.drawCircle(command.center.x, command.center.y, command.radius, fillPaint)
                }
                is DrawCommand.Line -> {
                    strokePaint.color = command.argb
                    strokePaint.strokeWidth = command.strokeWidth
                    canvas.drawLine(
                        command.from.x,
                        command.from.y,
                        command.to.x,
                        command.to.y,
                        strokePaint,
                    )
                }
                is DrawCommand.Text -> {
                    textPaint.color = command.argb
                    textPaint.textSize = command.textSizePx
                    canvas.drawText(command.text, command.position.x, command.position.y, textPaint)
                }
            }
        }
    }
}
