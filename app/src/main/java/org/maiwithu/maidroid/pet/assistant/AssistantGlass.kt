package org.maiwithu.maidroid.pet.assistant

import android.content.Context
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.kyant.backdrop.backdrops.rememberCanvasBackdrop
import com.kyant.shapes.RoundedRectangle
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

/** 玻璃只采样助理自己的光场。拖动时暖光和冷光相向滑动，不需要读取用户屏幕。 */
internal class AssistantGlass(context: Context) {
    var lift by mutableFloatStateOf(0f)
    var inertia by mutableFloatStateOf(0f)
    val view = ComposeView(context).apply {
        setContent {
            MaiDroidTheme(darkTheme = true) {
                val backdrop = rememberCanvasBackdrop {
                    val x = size.width * (.12f + lift * .48f)
                    val y = size.height * (.14f + inertia * .32f)
                    drawRect(Color(0xBB242039))
                    drawRect(Brush.radialGradient(
                        listOf(Color(0xA8DC865B), Color(0x00E78E63)),
                        center = Offset(x, y), radius = size.width.coerceAtLeast(1f) * .59f
                    ))
                    drawRect(Brush.radialGradient(
                        listOf(Color(0xB96869BF), Color(0x006869BF)),
                        center = Offset(size.width - x * .55f, size.height - y),
                        radius = size.width.coerceAtLeast(1f) * .68f
                    ))
                }
                Box(
                    Modifier.fillMaxSize().liquidGlassDialogSurface(
                        backdrop = backdrop,
                        shape = { RoundedRectangle(32.dp) },
                        blurRadius = 12.dp,
                        refractionHeight = 20.dp,
                        refractionAmount = 34.dp,
                        surfaceColor = Color(0x72141125)
                    )
                ) {
                    Box(Modifier.align(Alignment.TopCenter).padding(top = 12.dp)
                        .size(44.dp, 4.dp).background(Color(0x9AFFFFFF), CircleShape))
                }
            }
        }
    }
}
