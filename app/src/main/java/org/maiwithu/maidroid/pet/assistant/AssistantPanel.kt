package org.maiwithu.maidroid.pet.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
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
        background = surface(0x18FFFFFF, 18)
        isFocusable = true
    }

    private fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private fun weight() = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
    val status = label("", 14f, accent)
    val answer = label("", 17f)
    val mic = action("说话")
    val send = action("发送")
    val screen = action("系统未提供截图")
    private val preview = ImageView(context)
    val question = EditText(context).apply {
        hint = "问问麦麦…"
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
        setBackgroundColor(0x30000000)
        setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or
                WindowInsets.Type.displayCutout())
            setPadding(bars.left + dp(10), bars.top, bars.right + dp(10), bars.bottom + dp(10))
            insets
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(row().apply {
                addView(label("麦麦助理", 19f).apply { setTypeface(null, Typeface.BOLD) }, weight())
                addView(action("收起").apply { setOnClickListener { dismiss() } })
            })
            status.setPadding(0, dp(6), 0, dp(8))
            addView(status)
            answer.setPadding(0, 0, 0, dp(10))
            addView(answer)
            addView(row().apply {
                addView(preview, dp(40), dp(48))
                addView(screen, weight().apply { marginEnd = dp(8) })
                addView(mic)
            })
            addView(row().apply {
                setPadding(0, dp(8), 0, 0)
                addView(question, weight())
                addView(send.apply {
                    background = surface(accent, 18)
                    setTextColor(Color.BLACK)
                })
            })
        }
        val width = resources.displayMetrics.widthPixels.coerceAtMost(dp(540))
        addView(ScrollView(context).apply {
            background = surface(0xFA20212A.toInt(), 24)
            addView(body, MATCH_PARENT, WRAP_CONTENT)
        }, LayoutParams(width, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
    }

    fun showScreen(image: Bitmap?, selected: Boolean) {
        preview.setImageBitmap(image)
        preview.visibility = if (image == null) View.GONE else View.VISIBLE
        screen.isEnabled = image != null
        screen.text = when {
            image == null -> "系统未提供截图"
            selected -> "已附本屏 · 点此取消"
            else -> "附上本屏（仅下一条）"
        }
        screen.setTextColor(if (selected) Color.BLACK else accent)
        screen.background = surface(if (selected) accent else 0x18FFFFFF, 18)
    }
}
