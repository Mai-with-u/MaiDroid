package org.maiwithu.maidroid.pet.assistant

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** 从屏幕右侧扩散的水纹，光沿波峰走，最后只留窗口后的柔光。 */
internal class AssistantRipple(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private var backdrop: Shader? = null
    private var glow: Shader? = null
    private var elapsed = 2f
    private val animator = ValueAnimator.ofFloat(0f, 1.48f).apply {
        duration = 1480
        interpolator = LinearInterpolator()
        addUpdateListener {
            elapsed = it.animatedValue as Float
            invalidate()
        }
    }

    fun start() {
        animator.cancel()
        elapsed = 0f
        animator.start()
    }

    fun stop() = animator.cancel()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (w == 0 || h == 0) return
        backdrop = LinearGradient(0f, 0f, 0f, h.toFloat(),
            intArrayOf(0x2009071C, 0x62120E26, 0xD5101023.toInt()), null, Shader.TileMode.CLAMP)
        glow = RadialGradient(w * 0.5f, h * 0.78f, w * 0.76f,
            intArrayOf(0x89E28B79.toInt(), 0x555F59CC, 0x0017193F), null, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        ink.style = Paint.Style.FILL
        ink.alpha = 255
        ink.shader = backdrop
        canvas.drawPaint(ink)
        ink.shader = glow
        canvas.drawPaint(ink)
        ink.shader = null
        val x = width * 1.02f
        val y = height * 0.43f
        val maxRadius = hypot(width.toFloat(), height * 0.62f)
        ink.style = Paint.Style.STROKE
        for (i in 0..2) {
            val t = ((elapsed - i * 0.14f) / 1.2f).coerceIn(0f, 1f)
            if (t == 0f || t == 1f) continue
            val radius = maxRadius * (1 - (1 - t) * (1 - t))
            val intensity = (1 - t) * (1 - t)
            ink.color = if (i == 1) 0xFFACA7FF.toInt() else 0xFFFFD5BB.toInt()
            for (k in 1..4) {
                ink.alpha = ((if (k == 1) 154 else 18) * intensity).toInt()
                ink.strokeWidth = density * k * k
                canvas.drawCircle(x, y, radius, ink)
            }
        }
        // 微小的折光随波纹上浮，动画结束后无需继续刷新。
        ink.style = Paint.Style.FILL
        val progress = elapsed / 1.48f
        for (i in 0..15) {
            val angle = (i * 137.5) * PI / 180
            val distance = width * (0.23 + 0.35 * progress)
            ink.color = if (i % 3 == 0) Color.WHITE else 0xFFFFCD95.toInt()
            ink.alpha = (200 * sin(PI * progress) * (.65 + .35 * cos(angle + progress * 9))).toInt().coerceIn(0, 255)
            canvas.drawCircle((width * .5 + distance * cos(angle)).toFloat(),
                (height * .72 + distance * sin(angle) - progress * height * .27).toFloat(),
                density * (1 + i % 3 * .65f), ink)
        }
    }
}

/** 音柱跟随实际识别音量；等待、朗读时切换节奏，空闲时停止绘制。 */
internal class AssistantMeter(context: Context) : View(context) {
    var state = "idle"
        set(value) {
            field = value
            level = 0f
            invalidate()
        }
    var level = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    override fun onDraw(canvas: Canvas) {
        val moving = (state == "listening" || state == "thinking" || state == "speaking") &&
            ValueAnimator.areAnimatorsEnabled()
        val beat = if (moving) drawingTime / (if (state == "thinking") 260.0 else 115.0) else 0.0
        paint.strokeWidth = width / 11f
        for (i in 0..4) {
            val x = width * (i + 1) / 6f
            val amplitude = if (state == "listening") 0.28f + level * .67f else .70f
            val size = height * (0.08f + amplitude * (0.21f + 0.21f * sin(beat + i * 1.35).toFloat()))
            paint.color = if (i < 3) 0xFFFFB785.toInt() else 0xFFFFE3C2.toInt()
            canvas.drawLine(x, height / 2 - size, x, height / 2 + size, paint)
        }
        if (moving && isShown) postInvalidateDelayed(32)
    }
}
