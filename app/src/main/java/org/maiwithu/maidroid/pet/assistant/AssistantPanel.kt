package org.maiwithu.maidroid.pet.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.text.InputFilter
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.roundToInt

/** 原生层管理手势、键盘和舞台，玻璃卡片在同一个 Compose 视图里完成折射。 */
@RequiresApi(31)
internal class AssistantPanel(context: Context, dismiss: () -> Unit) : FrameLayout(context) {

    private val glow = AssistantRipple(context)
    private val meter = AssistantMeter(context)
    private val portrait = AssistantPortrait(context)
    val card = AssistantGlass(context, meter, dismiss)
    private val sheet = card.view
    private val spring = AssistantSpring()
    // 两层共用一次平移，窗沿在组合内始终是同一条像素线。快速下拉时也不依赖 WebView 刷新位置。
    private val assembly = object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = MeasureSpec.getSize(widthMeasureSpec).coerceIn(1, dp(520))
            val h = MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(1)
            val width = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
            val limit = minOf(h, maxOf(dp(260), h * 54 / 100))
            sheet.measure(width, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
            val space = (h - sheet.measuredHeight).coerceAtLeast(1)
            val stage = minOf(space, (w * 1.08f).roundToInt())
            portrait.measure(width, MeasureSpec.makeMeasureSpec(stage, MeasureSpec.EXACTLY))
            setMeasuredDimension(w, stage - portrait.overlap(stage) + sheet.measuredHeight)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            sheet.layout(0, height - sheet.measuredHeight, width, height)
            portrait.layout(0, 0, width, portrait.measuredHeight)
        }
    }
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var tracker: VelocityTracker? = null
    private var startY = 0f
    private var previousFrame = 0L
    private var sharing = false
    private var closing = false
    private fun dp(value: Int) = (value * density).roundToInt()
    val question = EditText(context).apply {
        hint = "想聊点什么？"
        textSize = 16f
        setTextColor(Color.WHITE)
        setHintTextColor(0xFFB9BBC6.toInt())
        background = null
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        filters = arrayOf(InputFilter.LengthFilter(10000))
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
    }

    init {
        setOnClickListener { dismiss() }
        addView(glow, MATCH_PARENT, MATCH_PARENT)
        clipToPadding = false
        setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or
                WindowInsets.Type.displayCutout())
            setPadding(bars.left + dp(10), bars.top, bars.right + dp(10), bars.bottom + dp(10))
            insets
        }
        card.question = question
        assembly.addView(sheet)
        assembly.addView(portrait)
        addView(assembly, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        super.onMeasure(widthSpec, heightSpec)
        fun exact(px: Int) = MeasureSpec.makeMeasureSpec(px, MeasureSpec.EXACTLY)
        glow.measure(exact(measuredWidth), exact(measuredHeight))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        glow.layout(0, 0, width, height)
        card.position(assembly.left, assembly.top + sheet.top, width, height)
        spring.resize((assembly.top + sheet.top - paddingTop) * .57f / density)
        if (spring.card != 0f || spring.dragging) {
            applyLift()
            animateSpring()
        }
    }

    private fun applyLift() {
        val y = spring.card * density
        val pressure = ((spring.body - spring.card) / 52f).coerceIn(-1f, 1f)
        assembly.translationY = y
        portrait.follow(pressure, assembly.y + sheet.top - paddingTop)
    }

    private val motion = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            val moving = spring.advance((now - previousFrame) * 1e-9f)
            previousFrame = now
            applyLift()
            if (moving) postOnAnimation(this) else previousFrame = 0L
        }
    }

    private fun animateSpring() {
        if (previousFrame != 0L) return
        previousFrame = System.nanoTime()
        postOnAnimation(motion)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                recycleTracker()
                startY = event.y
                val y = startY - assembly.y - sheet.top
                // 有长回复时让正文优先滚动；把手和标题区始终可以拖动。
                if (!closing && event.x >= assembly.x && event.x <= assembly.x + sheet.width &&
                    y >= 0 && y <= sheet.height && (y < dp(70) ||
                        (!card.scroll.canScrollForward && !card.scroll.canScrollBackward && y < sheet.height - dp(76)))
                ) {
                    // 及时接收整段拖动，避免连续重抓时触摸批次跟着渲染帧一起等待。
                    requestUnbufferedDispatch(event)
                    tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                }
            }
            MotionEvent.ACTION_MOVE -> if (tracker != null && abs(event.y - startY) > slop) {
                assembly.animate().cancel()
                assembly.alpha = 1f
                spring.grab()
                drag(event)
                return true
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_DOWN -> recycleTracker()
        }
        return false
    }

    private fun drag(event: MotionEvent) {
        tracker?.addMovement(event)
        spring.move((event.y - startY) / density)
        // 高频触摸只记位置，等下一次 vsync 统一移动卡片和角色。
        animateSpring()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!spring.dragging) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> drag(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                tracker?.addMovement(event)
                tracker?.computeCurrentVelocity(1000)
                val speed = if (event.actionMasked == MotionEvent.ACTION_UP) tracker?.yVelocity ?: 0f else 0f
                spring.release(speed / density)
                recycleTracker()
                animateSpring()
            }
        }
        return true
    }

    private fun recycleTracker() {
        tracker?.recycle()
        tracker = null
    }

    private fun resetMotion() {
        removeCallbacks(motion)
        previousFrame = 0L
        recycleTracker()
        spring.reset()
        assembly.translationY = 0f
        portrait.scaleX = 1f
        portrait.scaleY = 1f
    }

    fun enter() {
        closing = false
        animate().cancel()
        alpha = 1f
        translationY = 0f
        assembly.animate().cancel()
        resetMotion()
        card.restart()
        assembly.translationY = dp(320).toFloat()
        assembly.alpha = 0f
        glow.start()
        assembly.animate().translationY(0f).alpha(1f).setStartDelay(85).setDuration(545)
            .setInterpolator(OvershootInterpolator(.95f)).start()
        portrait.enter()
    }

    fun leave(done: () -> Unit) {
        if (closing) return
        closing = true
        animate().translationY(height * .45f).alpha(0f).setDuration(220)
            .setInterpolator(AccelerateInterpolator()).withEndAction(done).start()
    }

    fun stop(destroy: Boolean = false) {
        resetMotion()
        animate().cancel()
        assembly.animate().cancel()
        glow.stop()
        meter.state = "idle"
        portrait.stop(destroy)
        if (destroy) sheet.disposeComposition()
    }

    fun volume(db: Float) { meter.level = ((db + 2) / 12f).coerceIn(0f, 1f) }

    fun pose(mode: String) {
        meter.state = mode
        card.mode = mode
        portrait.pose(mode, sharing)
    }

    fun showScreen(image: Bitmap?, selected: Boolean) {
        sharing = selected
        portrait.pose(meter.state, selected)
        card.attach(image, selected)
    }
}
