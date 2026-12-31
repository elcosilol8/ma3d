package dev.ma3d.android

import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.View
import kotlin.math.sin

/** Minimal Ma3d Android surface: software-rendered animated scene. */
public class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(SceneView(this))
    }
}

private class SceneView(
    context: android.content.Context,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var frame = 0

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(16, 20, 28))
        val cx = width / 2f
        val cy = height / 2f
        for (i in 0 until 24) {
            val angle = frame * 0.02f + i * 0.26f
            val radius = 60f + i * 14f
            paint.color = Color.HSVToColor(floatArrayOf((i * 15f + frame) % 360f, 0.7f, 0.95f))
            canvas.drawCircle(
                cx + radius * kotlin.math.cos(angle),
                cy + radius * sin(angle) * 0.6f,
                18f,
                paint,
            )
        }
        paint.color = Color.WHITE
        paint.textSize = 64f
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText("Ma3d", cx, cy, paint)
        frame++
        postInvalidateDelayed(16)
    }
}
