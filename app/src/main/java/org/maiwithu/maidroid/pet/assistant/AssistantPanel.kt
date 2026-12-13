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
import android.view.View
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
import kotlin.math.roundToInt

/** 系统助理窗口没有 Activity 的 Compose 生命周期，使用独立的底部对话面板。 */
@RequiresApi(31)
internal class AssistantPanel(context: Context, dismiss: () -> Unit) : FrameLayout(context) {
    private val accent = Color.rgb(255, 190, 146)
    private val glow = AssistantRipple(context)
    private val meter = AssistantMeter(context)
    private val portrait = AssistantPortrait(context)
    private val sheet = ScrollView(context)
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
            setPadding(dp(18), dp(14), dp(18), dp(16))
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
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFB403342.toInt(), 0xFA242135.toInt(), 0xFB1E2234.toInt())).apply {
                cornerRadius = dp(30).toFloat()
                setStroke(dp(1), 0x61FFE0BC)
            }
            clipToOutline = true
            addView(body, MATCH_PARENT, WRAP_CONTENT)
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
        portrait.measure(exact(w), exact(minOf(space, (w * .94f).roundToInt())))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val x = paddingLeft + (width - paddingLeft - paddingRight - sheet.measuredWidth) / 2
        val y = height - paddingBottom
        glow.layout(0, 0, width, height)
        sheet.layout(x, y - sheet.measuredHeight, x + sheet.measuredWidth, y)
        val edge = sheet.top + portrait.overlap(portrait.measuredHeight).roundToInt()
        portrait.layout(x, edge - portrait.measuredHeight, x + sheet.measuredWidth, edge)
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
        sheet.scrollTo(0, 0)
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
        animate().cancel()
        sheet.animate().cancel()
        glow.stop()
        meter.state = "idle"
        portrait.stop(destroy)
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
