package org.maiwithu.maidroid.pet.assistant

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 仅允许角色前臂越过玻璃上沿，避免身体遮住拖动把手和输入区。 */
internal class AssistantPortrait(context: Context) : FrameLayout(context) {
    private val rim = Path()
    private var player: AssistantStage? = null
    private var loading: Job? = null
    private var visible = false
    private var state = "idle"
    private var attached = false
    private var identity = 0L
    private val releaseLater = Runnable { release() }
    private val failedToStart = Runnable { player?.takeUnless { it.ready }?.let(::failed) }

    init {
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        visibility = View.INVISIBLE
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val edge = h - overlap(h)
        rim.reset()
        rim.moveTo(0f, 0f)
        rim.lineTo(w.toFloat(), 0f)
        rim.lineTo(w.toFloat(), h.toFloat())
        rim.lineTo(w * .66f, h.toFloat())
        rim.lineTo(w * .66f, edge)
        rim.lineTo(w * .34f, edge)
        rim.lineTo(w * .34f, h.toFloat())
        rim.lineTo(0f, h.toFloat())
        rim.close()
    }

    fun overlap(h: Int) = h * 0.032f

    /** 原生侧锁住支点，模型内部按同一惯性驱动身体、发梢和视线。 */
    fun follow(displacement: Float, pressure: Float, space: Float) {
        translationY = displacement
        pivotX = width / 2f
        pivotY = height - overlap(height)
        val scale = (space / pivotY.coerceAtLeast(1f)).coerceIn(0f, 1f)
        scaleX = scale
        scaleY = scale
        if (visible && player?.ready == true) player?.evaluateJavascript("window.sway($pressure)", null)
    }

    override fun dispatchDraw(canvas: Canvas) {
        val save = canvas.save()
        canvas.clipPath(rim)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    fun enter() {
        visible = true
        loading?.cancel()
        removeCallbacks(releaseLater)
        loading = CoroutineScope(Dispatchers.Main).launch {
            val archive = withContext(Dispatchers.IO) { runCatching { AssistantModels.current(context) } }
            val next = archive.getOrNull()
            if (next == null) {
                release()
                if (archive.isFailure) notifyFailure()
                return@launch
            }
            val existing = player
            if (existing != null && identity == next.file.lastModified()) {
                visibility = View.VISIBLE
                existing.onResume()
                if (existing.ready) show(existing)
                else postDelayed(failedToStart, 12000)
                return@launch
            }
            release()
            identity = next.file.lastModified()
            visibility = View.VISIBLE
            alpha = 0f
            val stage = runCatching { AssistantStage(context, next, ::show, ::failed) }
                .getOrElse { notifyFailure(); visibility = View.INVISIBLE; return@launch }
            player = stage
            addView(stage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            postDelayed(failedToStart, 12000)
        }
    }

    fun pose(mode: String, sharing: Boolean) {
        state = mode
        attached = sharing
        if (visible && player?.ready == true) player?.evaluateJavascript("window.pose('$state',$attached)", null)
    }

    private fun show(stage: AssistantStage) {
        if (player !== stage || !visible) return
        removeCallbacks(failedToStart)
        visibility = View.VISIBLE
        animate().cancel()
        stage.evaluateJavascript("window.pose('$state',$attached);window.play()", null)
        alpha = 0f
        stage.translationY = height.toFloat()
        stage.animate().translationY(0f).setInterpolator(OvershootInterpolator(0.94f)).setDuration(610).start()
        animate().alpha(1f).setDuration(240).start()
    }

    private fun failed(stage: AssistantStage) {
        if (player !== stage) return
        if (visible) notifyFailure()
        release()
    }

    private fun notifyFailure() {
        Toast.makeText(context, "Live2D 加载失败，请检查模型或更新系统 WebView", Toast.LENGTH_SHORT).show()
    }

    fun stop(destroy: Boolean) {
        visible = false
        loading?.cancel()
        removeCallbacks(failedToStart)
        removeCallbacks(releaseLater)
        animate().cancel()
        visibility = View.INVISIBLE
        if (destroy || player?.ready != true) release() else {
            player?.evaluateJavascript("window.rest()", null)
            player?.onPause()
            // 短时间内再次唤起复用纹理，之后释放 GPU 资源。
            postDelayed(releaseLater, 30_000)
        }
    }

    private fun release() {
        removeCallbacks(failedToStart)
        val stage = player ?: return
        player = null
        visibility = View.INVISIBLE
        removeView(stage)
        stage.release()
    }
}
