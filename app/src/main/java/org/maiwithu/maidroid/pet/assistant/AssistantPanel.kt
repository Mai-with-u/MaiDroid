package org.maiwithu.maidroid.pet.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.text.InputFilter
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.animation.AccelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.roundToInt

/** 玻璃背景跟随卡片，原生输入层独立接管键盘和长消息滚动。 */
@RequiresApi(31)
internal class AssistantPanel(context: Context, dismiss: () -> Unit) : FrameLayout(context) {
    private val accent = Color.rgb(255, 190, 146)
    private val glow = AssistantRipple(context)
    private val meter = AssistantMeter(context)
    private val portrait = AssistantPortrait(context)
    private val glass = AssistantGlass(context)
    private val scroll = ScrollView(context)
    private val sheet = object : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val handle = dp(22)
            val available = (MeasureSpec.getSize(heightMeasureSpec) - handle).coerceAtLeast(1)
            scroll.measure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
            val h = scroll.measuredHeight + handle
            glass.view.measure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
            setMeasuredDimension(scroll.measuredWidth, h)
        }
    }
    private val spring = AssistantSpring()
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var tracker: VelocityTracker? = null
    private var startY = 0f
    private var previousFrame = 0L
    private var travel = 0f
    private var sharing = false
    private var closing = false
    private val title = label("麦麦", 20f).apply { setTypeface(null, Typeface.BOLD) }
    private val phase = label("", 13f, accent)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun surface(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun label(title: String, size: Float, color: Int = Color.WHITE) = TextView(context).apply {
        text = title
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun action(title: String) = label(title, 14f, accent).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        minWidth = dp(58)
        setPadding(dp(10), 0, dp(10), 0)
        background = ripple(0x15FFFFFF)
        isFocusable = true
    }

    private fun ripple(color: Int) = RippleDrawable(
        ColorStateList.valueOf(0x33FFD8BC), surface(color, 24), null
    )

    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun weight() = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
    val status = label("", 15f, 0xFFE5DFF0.toInt()).apply { setLineSpacing(dp(3).toFloat(), 1f) }
    val answer = label("", 18f).apply { setLineSpacing(dp(4).toFloat(), 1f) }
    val mic = action("说话")
    val send = action("发送")
    val screen = action("系统未提供截图")
    private val preview = ImageView(context)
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
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(18), dp(1), dp(18), dp(16))
            addView(row().apply {
                addView(meter, dp(30), dp(28))
                addView(title.apply { setPadding(dp(8), 0, dp(10), 0) })
                addView(phase, weight())
                addView(action("收起").apply {
                    setTextColor(0xFFE9E3F1.toInt())
                    setOnClickListener { dismiss() }
                })
            })
            status.setPadding(0, dp(6), 0, dp(8))
            addView(status)
            answer.setPadding(0, 0, 0, dp(10))
            addView(answer)
            addView(row().apply {
                addView(preview, dp(40), dp(48))
                addView(screen, weight().apply { marginEnd = dp(8) })
                addView(mic.apply { setTextColor(0xFFE5DEFF.toInt()); background = ripple(0x384E4D92) })
            })
            addView(row().apply {
                background = surface(0x50090719, 28)
                setPadding(dp(12), dp(4), dp(4), dp(4))
                addView(question, weight())
                addView(send.apply {
                    background = ripple(accent)
                    setTextColor(Color.BLACK)
                })
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) })
        }
        addView(sheet.apply {
            isClickable = true
            clipChildren = false
            addView(glass.view, MATCH_PARENT, MATCH_PARENT)
            scroll.addView(body, MATCH_PARENT, WRAP_CONTENT)
            addView(scroll, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(22) })
        }, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        addView(portrait, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        super.onMeasure(widthSpec, heightSpec)
        val w = (measuredWidth - paddingLeft - paddingRight).coerceIn(1, dp(520))
        val h = (measuredHeight - paddingTop - paddingBottom).coerceAtLeast(1)
        fun exact(px: Int) = MeasureSpec.makeMeasureSpec(px, MeasureSpec.EXACTLY)
        glow.measure(exact(measuredWidth), exact(measuredHeight))
        sheet.measure(exact(w), MeasureSpec.makeMeasureSpec(minOf(h, maxOf(dp(260), h * 54 / 100)), MeasureSpec.AT_MOST))
        val space = (h - sheet.measuredHeight).coerceAtLeast(1)
        portrait.measure(exact(w), exact(minOf(space, (w * 1.08f).roundToInt())))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val x = paddingLeft + (width - paddingLeft - paddingRight - sheet.measuredWidth) / 2
        val y = height - paddingBottom
        glow.layout(0, 0, width, height)
        sheet.layout(x, y - sheet.measuredHeight, x + sheet.measuredWidth, y)
        val edge = sheet.top + portrait.overlap(portrait.measuredHeight).roundToInt()
        portrait.layout(x, edge - portrait.measuredHeight, x + sheet.measuredWidth, edge)
        travel = ((sheet.top - paddingTop) * .57f / density).coerceAtLeast(0f)
        spring.resize(travel)
        if (spring.card != 0f || spring.dragging) {
            applyLift()
            animateSpring()
        }
    }

    private fun applyLift() {
        val y = spring.card * density
        val pressure = ((spring.body - spring.card) / 52f).coerceIn(-1f, 1f)
        sheet.translationY = y
        glass.lift = (-spring.card / travel.coerceAtLeast(1f)).coerceIn(0f, 1f)
        glass.inertia = pressure
        portrait.follow(y, pressure, sheet.y - paddingTop)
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
                val y = startY - sheet.y
                // 有长回复时让正文优先滚动；把手和标题区始终可以拖动。
                if (!closing && event.x >= sheet.x && event.x <= sheet.x + sheet.width &&
                    y >= 0 && y <= sheet.height && (y < dp(70) ||
                        (!scroll.canScrollVertically(1) && !scroll.canScrollVertically(-1) && y < sheet.height - dp(76)))
                ) {
                    tracker = VelocityTracker.obtain().also { it.addMovement(event) }
                }
            }
            MotionEvent.ACTION_MOVE -> if (tracker != null && abs(event.y - startY) > slop) {
                sheet.animate().cancel()
                sheet.alpha = 1f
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
        applyLift()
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
        glass.lift = 0f
        glass.inertia = 0f
        portrait.translationY = 0f
        portrait.scaleX = 1f
        portrait.scaleY = 1f
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        if (child !== portrait) return super.drawChild(canvas, child, drawingTime)
        val save = canvas.save()
        // 探身时从卡片背后升起，手指最后搭上边缘，不盖住输入控件。
        canvas.clipRect(0f, 0f, width.toFloat(), sheet.y + portrait.overlap(child.height))
        val result = super.drawChild(canvas, child, drawingTime)
        canvas.restoreToCount(save)
        return result
    }

    fun enter() {
        closing = false
        animate().cancel()
        alpha = 1f
        translationY = 0f
        sheet.animate().cancel()
        resetMotion()
        scroll.scrollTo(0, 0)
        sheet.translationY = dp(320).toFloat()
        sheet.alpha = 0f
        glow.start()
        sheet.animate().translationY(0f).alpha(1f).setStartDelay(85).setDuration(545)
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
        sheet.animate().cancel()
        glow.stop()
        meter.state = "idle"
        portrait.stop(destroy)
        if (destroy) glass.view.disposeComposition()
    }

    fun volume(db: Float) { meter.level = ((db + 2) / 12f).coerceIn(0f, 1f) }

    fun pose(mode: String) {
        meter.state = mode
        phase.text = when (mode) {
            "listening" -> "在听呢"
            "thinking" -> "思考中…"
            "speaking" -> "正在说话"
            "typing" -> "等你输入"
            else -> ""
        }
        portrait.pose(mode, sharing)
        listOf(mic, send).forEach { it.alpha = if (it.isEnabled) 1f else .45f }
    }

    fun showScreen(image: Bitmap?, selected: Boolean) {
        sharing = selected
        portrait.pose(meter.state, selected)
        preview.setImageBitmap(image)
        preview.visibility = if (image == null) View.GONE else View.VISIBLE
        screen.isEnabled = image != null
        screen.text = when {
            image == null -> "系统未提供截图"
            selected -> "已附本屏 · 点此取消"
            else -> "附上本屏（仅下一条）"
        }
        screen.setTextColor(if (selected) Color.BLACK else accent)
        screen.background = ripple(if (selected) accent else 0x15FFFFFF)
        screen.alpha = if (image == null) .58f else 1f
    }
}
