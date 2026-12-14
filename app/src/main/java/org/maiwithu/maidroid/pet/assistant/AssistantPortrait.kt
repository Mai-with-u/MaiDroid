package org.maiwithu.maidroid.pet.assistant

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** 仅允许角色前臂越过玻璃上沿，避免身体遮住拖动把手和输入区。 */
internal class AssistantPortrait(context: Context) : FrameLayout(context) {
    private var player: AssistantStage? = null
    private var loading: Job? = null
    private var visible = false
    private var state = "idle"
    private var attached = false
    private var identity = 0L
    private val releaseLater = Runnable { release() }
    private val failedToStart = Runnable { player?.takeUnless { it.ready }?.let(::failed) }
    private val sway = AssistantSway { value, done ->
        // 模型按 30fps 绘制。等待脚本返回且经过一个模型帧，再取最新姿态。
        val stage = checkNotNull(player)
        val started = SystemClock.uptimeMillis()
        stage.evaluateJavascript("window.sway(${value.pressure},${value.tilt},${value.shakes})") {
            if (visible && player === stage) {
                postDelayed({ done() }, (started + 33 - SystemClock.uptimeMillis()).coerceAtLeast(0))
            }
        }
    }
    private val sensors = context.getSystemService(SensorManager::class.java)
    private var sensorListener: SensorEventListener? = null

    // 仅模型可见时采样。原始加速度留在本机，和拖动共用一条有背压的动作通道。
    private fun startTilt() {
        val sensor = sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val listener = object : SensorEventListener {
            private val motion = AssistantTilt()

            override fun onSensorChanged(event: SensorEvent) {
                if (sensorListener !== this || !visible || !isShown) return
                val rotation = display?.rotation ?: return
                val shook = motion.sample(event.values[0], event.values[1], rotation, event.timestamp / 1_000_000)
                sway.orient(motion.lean, shook)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (sensors.registerListener(listener, sensor, 40_000)) sensorListener = listener
    }

    private fun stopTilt() {
        sensorListener?.let { sensors?.unregisterListener(it) }
        sensorListener = null
        sway.reset()
    }

    init {
        isClickable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        visibility = View.INVISIBLE
    }

    // 衣袖覆盖玻璃的区域留给卡片拖动，头部手势由本地画布直接处理。
    fun overlap(h: Int) = minOf(h * .022f, resources.displayMetrics.density * 9).roundToInt()

    override fun onInterceptTouchEvent(event: MotionEvent) =
        !visible || player?.ready != true || event.y >= height - overlap(height)

    /** 原生侧锁住支点，模型内部按同一惯性驱动身体、发梢和视线。 */
    fun follow(pressure: Float, space: Float) {
        pivotX = width / 2f
        pivotY = (height - overlap(height)).toFloat()
        val scale = (space / pivotY.coerceAtLeast(1f)).coerceIn(0f, 1f)
        scaleX = scale
        scaleY = scale
        if (visible && player?.ready == true) sway.offer(pressure)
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
        stopTilt()
        removeCallbacks(failedToStart)
        visibility = View.VISIBLE
        animate().cancel()
        stage.evaluateJavascript("window.pose('$state',$attached);window.play()", null)
        startTilt()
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
        stopTilt()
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
        stopTilt()
        removeCallbacks(failedToStart)
        val stage = player ?: return
        player = null
        visibility = View.INVISIBLE
        removeView(stage)
        stage.release()
    }
}
