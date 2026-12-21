package org.maiwithu.maidroid.pet.assistant

import android.content.Context
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.backdrops.rememberCanvasBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.shapes.RoundedRectangle
import org.maiwithu.maidroid.ui.component.LiquidButton
import org.maiwithu.maidroid.ui.component.LiquidButtonStyle
import org.maiwithu.maidroid.ui.component.LiquidGlassIconButton
import org.maiwithu.maidroid.ui.component.liquidGlassDialogSurface
import org.maiwithu.maidroid.ui.theme.MaiDroidTheme

/** 系统助理没有 Activity。窗口提供自己的生命周期，让 Compose 的重组和帧时钟随会话启停。 */
internal class AssistantWindowOwner : SavedStateRegistryOwner {
    override val lifecycle = LifecycleRegistry(this)
    private val controller = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = controller.savedStateRegistry

    init {
        controller.performRestore(null)
        lifecycle.currentState = Lifecycle.State.CREATED
    }

    fun install(decor: View) {
        decor.setViewTreeLifecycleOwner(this)
        decor.setViewTreeSavedStateRegistryOwner(this)
    }

    fun resume() { lifecycle.currentState = Lifecycle.State.RESUMED }
    fun pause() { lifecycle.currentState = Lifecycle.State.CREATED }
    fun destroy() { lifecycle.currentState = Lifecycle.State.DESTROYED }
}

/** 卡片只使用系统已提供的缩略图。外层折射屏幕，内层按钮再折射卡片。 */
internal class AssistantGlass(
    context: Context,
    private val meter: AssistantMeter,
    private val dismiss: () -> Unit
) {
    lateinit var question: EditText
    var onSetup: () -> Unit = {}
    var onScreen: () -> Unit = {}
    var onMic: () -> Unit = {}
    var onSend: () -> Unit = {}
    var status by mutableStateOf("")
    var answer by mutableStateOf("")
    var mode by mutableStateOf("idle")
    var connected by mutableStateOf(false)
    var setup by mutableStateOf(false)
    private val busy get() = mode == "thinking" || mode == "speaking"
    private val micLabel get() = when {
        busy -> "打断"
        mode == "listening" -> "暂停"
        else -> "说话"
    }
    var used by mutableStateOf(false)
    var scroll by mutableStateOf(ScrollState(0))
        private set
    private var selected by mutableStateOf(false)
    private var thumbnail by mutableStateOf<ImageBitmap?>(null)
    private var offset by mutableStateOf(IntOffset.Zero)
    private var viewport by mutableStateOf(IntSize.Zero)
    private val peach = Color(0xFFFFD2AB)

    fun restart() {
        scroll = ScrollState(0)
        used = false
    }

    fun attach(image: Bitmap?, sharing: Boolean) {
        thumbnail = image?.asImageBitmap()
        selected = sharing
    }

    // 只在布局变化时定位背景。拖动时平移已绘制的玻璃，避免每个触点重新做模糊和折射。
    fun position(x: Int, y: Int, width: Int, height: Int) {
        offset = IntOffset(-x, -y)
        viewport = IntSize(width, height)
    }

    val view = ComposeView(context)

    init {
        view.isClickable = true
        // 在卡片自身的作用域注册内容，避免误调 ComposeView.Content() 递归进入同一组合。
        view.setContent { MaiDroidTheme(darkTheme = true) { AssistantCard() } }
    }

    @Composable
    private fun AssistantCard() {
        val surface = rememberLayerBackdrop()
        val backdrop = rememberCanvasBackdrop {
            val w = size.width.coerceAtLeast(1f)
            val h = size.height.coerceAtLeast(1f)
            val image = thumbnail
            if (image != null && viewport != IntSize.Zero) {
                drawImage(image, dstOffset = offset, dstSize = viewport, alpha = .82f)
            } else {
                drawRect(Brush.linearGradient(listOf(Color(0x88484476), Color(0x88518299))))
            }
            drawRect(Brush.radialGradient(listOf(Color(0xB0FFA879), Color.Transparent),
                Offset(w * .05f, -h * .08f), w * .48f))
            drawRect(Brush.radialGradient(listOf(Color(0xA26EE3FF), Color.Transparent),
                Offset(w * .94f, h), w * .46f))
        }
        val shape = RoundedRectangle(34.dp)
        val rim = Brush.linearGradient(listOf(Color(0xEEFFF4E2), Color(0x33FFFFFF),
            Color(0x18FFFFFF), Color(0xADCBF6FF)))
        Column(
            Modifier.fillMaxWidth().liquidGlassDialogSurface(
                backdrop = backdrop, shape = { shape }, blurRadius = 9.dp,
                refractionHeight = 19.dp, refractionAmount = 32.dp,
                surfaceColor = Color(0x80141A2C), exportedBackdrop = surface
            ).border(1.dp, rim, shape)
                .background(Brush.verticalGradient(listOf(Color(0x29FFFFFF), Color.Transparent, Color(0x24151B3C))), shape)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Box(Modifier.align(Alignment.CenterHorizontally).size(38.dp, 4.dp)
                .background(Color(0xAFFFFFFF), CircleShape))
            Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(top = 5.dp, bottom = 4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SessionView(meter, Modifier.size(26.dp))
                    Text("麦麦", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    val phase = when (mode) {
                        "listening" -> "在听呢"
                        "thinking" -> "思考中…"
                        "speaking" -> "正在说话"
                        "typing" -> "等你输入"
                        else -> if (connected) "已连接" else if (setup) "待连接" else "连接中"
                    }
                    Text(phase, Modifier.weight(1f), color = peach, fontSize = 13.sp)
                    LiquidGlassIconButton(onClick = dismiss, backdrop = surface, size = 44.dp, blurRadius = 3.dp) {
                        Icon(Icons.Outlined.KeyboardArrowDown, "收起", tint = Color.White)
                    }
                }
                Text(status, Modifier.padding(start = 4.dp, top = 8.dp, end = 4.dp),
                    color = Color(0xFFF5F6FF), fontSize = 15.sp, lineHeight = 22.sp)
                if (answer.isNotEmpty()) {
                    Text(answer, Modifier.padding(4.dp, 10.dp), color = Color.White,
                        fontSize = 18.sp, lineHeight = 26.sp)
                }
                if (connected) Composer(surface)
                else if (setup) {
                    LiquidButton(onClick = onSetup, backdrop = surface, style = LiquidButtonStyle.SoftAccent,
                        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                        minHeight = 48.dp, surfaceColor = Color(0x36FFF1DC), contentColor = Color.White) {
                        Icon(Icons.Outlined.Settings, null, Modifier.size(20.dp))
                        Text("打开悬浮桌宠设置", Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Icon(Icons.AutoMirrored.Outlined.ArrowForward, null, Modifier.size(20.dp))
                    }
                }
            }
        }
    }

    @Composable
    private fun SessionView(child: View, modifier: Modifier) {
        // 同一系统会话可反复唤起，离开组合时把原生控件从旧容器解绑，下次继续使用它的监听器。
        AndroidView(factory = { child }, modifier = modifier, onReset = null,
            onRelease = { (it.parent as? ViewGroup)?.removeView(it) })
    }

    @Composable
    private fun Composer(surface: Backdrop) {
        val image = thumbnail
        Row(Modifier.padding(top = 12.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LiquidButton(onClick = onScreen, backdrop = surface, enabled = image != null,
                modifier = Modifier.weight(1f), contentPadding = PaddingValues(10.dp, 6.dp),
                style = LiquidButtonStyle.Secondary, surfaceColor = if (selected) peach else Color(0x20FFFFFF)) {
                if (image != null) Image(image, null, Modifier.size(18.dp, 30.dp).clip(RoundedRectangle(4.dp)))
                if (selected) Icon(Icons.Outlined.Check, null, Modifier.size(16.dp), tint = Color.Black)
                Text(when {
                    used -> "本屏已使用"
                    image == null -> "系统未提供截图"
                    selected -> "已附本屏 · 取消"
                    else -> "附上本屏 · 仅下一条"
                }, fontSize = 13.sp, color = if (selected) Color.Black else Color.White)
            }
            LiquidButton(onClick = onMic, backdrop = surface, style = LiquidButtonStyle.SoftAccent,
                contentPadding = PaddingValues(12.dp, 6.dp), contentColor = Color.White) {
                Icon(if (busy || mode == "listening") Icons.Outlined.Pause else Icons.Outlined.Mic,
                    null, Modifier.size(18.dp))
                Text(micLabel, fontSize = 14.sp)
            }
        }
        Row(Modifier.padding(top = 10.dp).fillMaxWidth().background(Color(0x55051022), CircleShape)
            .border(1.dp, Color(0x39FFFFFF), CircleShape).padding(4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            SessionView(question, Modifier.weight(1f).padding(start = 12.dp).height(46.dp))
            LiquidGlassIconButton(onClick = onSend, backdrop = surface, enabled = !busy,
                surfaceColor = peach, blurRadius = 2.dp, size = 46.dp) {
                Icon(Icons.Outlined.ArrowUpward, "发送", tint = Color(0xFF392539))
            }
        }
    }
}
