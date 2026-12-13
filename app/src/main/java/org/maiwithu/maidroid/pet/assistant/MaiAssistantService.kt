package org.maiwithu.maidroid.pet.assistant

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.Bundle
import android.os.PowerManager
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Base64
import android.view.ContextThemeWrapper
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.maiwithu.maidroid.appDependencies
import org.maiwithu.maidroid.pet.DesktopPetPhase
import org.maiwithu.maidroid.pet.PetReply
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/** 默认助理本身由系统保活，只有用户唤起会话时才创建音频和桌宠资源。 */
class MaiAssistantService : VoiceInteractionService()

@RequiresApi(31)
class MaiAssistantSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = MaiAssistantSession(this)
}

@RequiresApi(31)
private class MaiAssistantSession(context: Context) : VoiceInteractionSession(context) {
    private val owner = AssistantWindowOwner()
    private val pet = context.appDependencies.desktopPet
    private lateinit var panel: AssistantPanel
    private var active: Conversation? = null
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = dismiss()
    }

    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(context, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onCreateContentView(): View {
        window?.window?.let {
            it.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            owner.install(it.decorView)
        }
        panel = AssistantPanel(ContextThemeWrapper(context, android.R.style.Theme_Material_NoActionBar), ::fold)
        panel.mic.setOnClickListener { active?.toggleMic() }
        panel.screen.setOnClickListener { active?.toggleScreen() }
        panel.send.setOnClickListener { active?.submit(panel.question.text.toString()) }
        panel.question.setOnClickListener { active?.typeInstead() }
        panel.question.setOnEditorActionListener { view, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEND) active?.submit(view.text.toString())
            action == EditorInfo.IME_ACTION_SEND
        }
        return panel
    }

    private fun unlocked() = context.getSystemService(PowerManager::class.java).isInteractive &&
        !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        closeConversation()
        if (!unlocked()) {
            hide()
            return
        }
        owner.resume()
        val conversation = Conversation(showFlags and SHOW_WITH_SCREENSHOT != 0)
        active = conversation
        panel.enter()
        // 等系统窗口可见再启动识别，避免冷启动时后台录音。
        panel.post { if (active === conversation) conversation.start() }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        if (unlocked()) active?.receiveScreen(screenshot)
    }

    private fun closeConversation() {
        val previous = active
        active = null
        previous?.close()
    }

    private fun dismiss() {
        closeConversation()
        hide()
    }

    // 主动收起先停录音，锁屏、熄屏与系统回收则无需等退场动画。
    private fun fold() {
        closeConversation()
        panel.leave { if (active == null) hide() }
    }

    override fun onBackPressed() = fold()

    override fun onHide() {
        closeConversation()
        if (::panel.isInitialized) panel.stop()
        owner.pause()
        super.onHide()
    }

    override fun onDestroy() {
        closeConversation()
        if (::panel.isInitialized) panel.stop(destroy = true)
        owner.destroy()
        context.unregisterReceiver(screenOff)
        super.onDestroy()
    }

    private inner class Conversation(expectsScreen: Boolean) {
        private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
        private var restorePet: (() -> Unit)? = null
        private var audio: AssistantSpeech? = null
        private var bot = ""
        private var turns: AssistantConversation? = null
        private var timer: Job? = null
        private var listening = false
        private var busy = false
        private var voice = false
        private val screen = AssistantScreen<Bitmap>(expectsScreen)

        init {
            panel.showScreen(null, false)
            panel.status.text = "正在连接桌宠…"
            controls(false)
        }

        fun start() {
            restorePet = pet.openForAssistant()
            scope.launch {
                pet.assistantReplies.collect { if (turns?.receive(it) == true) render(it) }
            }
            scope.launch {
                pet.state.collect { state ->
                    if (bot.isNotEmpty() && (!state.connected || state.selectedBotId != bot)) {
                        dismiss()
                        return@collect
                    }
                    if (!state.connected) {
                        panel.status.text = when (state.phase) {
                            DesktopPetPhase.Idle -> "请先启动麦麦，并在「扩展组件」配置悬浮桌宠"
                            DesktopPetPhase.AuthRequired, DesktopPetPhase.ConfigRequired ->
                                "请到「扩展组件 → 悬浮桌宠」完成登录和配置"
                            else -> state.statusText
                        }
                    } else if (bot.isEmpty()) {
                        bot = state.selectedBotId
                        turns = AssistantConversation(bot)
                        audio = AssistantSpeech(context)
                        controls(true)
                        listen()
                    }
                }
            }
            scope.launch {
                delay(20_000)
                if (bot.isEmpty() && pet.state.value.phase == DesktopPetPhase.Connecting) {
                    // 长时间没有连上时停止自动唤起，防止稍后恢复连接时突然开麦。
                    closeConversation()
                    panel.status.text = "连接超时，请确认 MaiBot 和悬浮桌宠在线后重新唤起"
                    controls(false)
                }
            }
        }

        fun receiveScreen(bitmap: Bitmap?) {
            screen.receive(bitmap)
            panel.showScreen(screen.preview, screen.attached)
        }

        fun toggleScreen() {
            screen.toggle()
            panel.showScreen(screen.preview, screen.attached)
        }

        private fun controls(enabled: Boolean) {
            panel.mic.isEnabled = enabled
            panel.question.isEnabled = enabled && !busy
            panel.send.isEnabled = enabled && !busy
            panel.mic.text = if (busy) "打断" else if (listening) "暂停" else "说话"
            panel.pose(when {
                busy -> "thinking"
                listening -> "listening"
                else -> "idle"
            })
        }

        fun toggleMic() {
            if (listening) typeInstead() else listen()
        }

        fun typeInstead() {
            if (busy) return
            voice = false
            idle("打字提问，或点「说话」")
            panel.pose("typing")
        }

        private fun idle(status: String) {
            timer?.cancel()
            turns?.reset()
            audio?.stop()
            listening = false
            busy = false
            controls(true)
            panel.status.text = status
        }

        private fun listen() {
            if (!unlocked()) return dismiss()
            idle("正在听，说完自动发送")
            voice = true
            listening = true
            controls(true)
            timer = scope.launch {
                delay(30_000)
                idle("已暂停录音，点「说话」继续")
            }
            audio?.listen(
                partial = { if (it.isNotEmpty()) panel.status.text = it },
                result = ::submit,
                volume = panel::volume,
                error = { voice = false; idle(it) }
            )
        }

        fun submit(raw: String) {
            val session = turns ?: return
            if (!unlocked()) return dismiss()
            if (busy || raw.isBlank()) return
            timer?.cancel()
            val question = raw.trim()
            audio?.stop()
            listening = false
            busy = true
            controls(true)
            val id = session.begin()
            val screenshot = screen.consume()
            if (screenshot != null) {
                panel.showScreen(null, false)
                panel.screen.text = "本屏已使用"
            }
            panel.question.setText("")
            panel.answer.text = ""
            panel.status.text = if (screenshot == null) question else "已附本屏 · $question"
            scope.launch {
                val encoded = screenshot?.let {
                    withContext(Dispatchers.Default) { runCatching { encodeScreen(it) }.getOrNull() }
                }
                if (session.turn != id || !unlocked()) return@launch
                if (screenshot != null && encoded == null) {
                    idle("截图处理失败，未发送")
                    return@launch
                }
                pet.askFromAssistant(bot, question, encoded) { error ->
                    if (active !== this@Conversation || session.turn != id) return@askFromAssistant
                    if (error != null) {
                        idle(error)
                    } else {
                        timer = scope.launch {
                            delay(60_000)
                            idle("暂未收到回复，请查看桌宠聊天记录")
                        }
                        session.confirm(id).forEach(::render)
                    }
                }
            }
        }

        private fun render(reply: PetReply) {
            if (!unlocked()) return dismiss()
            timer?.cancel()
            if (panel.answer.text.isNotEmpty()) panel.answer.append("\n")
            panel.answer.append(reply.text.ifEmpty { "请在桌宠中查看图片" })
            if (!voice || reply.text.isEmpty()) {
                if (audio?.speaking != true) resumeAfterReply()
                return
            }
            panel.pose("speaking")
            audio?.speak(reply.text) { success ->
                if (success) resumeAfterReply() else idle("无法朗读，请检查系统中文语音合成服务")
            }
        }

        private fun resumeAfterReply() {
            // 麦麦可能连发几条，稍候再开麦，避免把自己的播报录回去。
            timer = scope.launch {
                delay(750)
                if (voice) listen() else idle("可以继续提问")
            }
        }

        fun close() {
            scope.cancel()
            audio?.close()
            screen.clear()
            panel.showScreen(null, false)
            panel.answer.text = ""
            panel.status.text = ""
            panel.question.setText("")
            restorePet?.invoke()
        }
    }
}

/** 系统传入的截图仅在内存中缩放和编码，不写文件或日志。 */
private fun encodeScreen(source: Bitmap): String {
    val scale = (1920.0 / maxOf(source.width, source.height)).coerceAtMost(1.0)
    val bitmap = Bitmap.createScaledBitmap(source, (source.width * scale).roundToInt().coerceAtLeast(1),
        (source.height * scale).roundToInt().coerceAtLeast(1), true)
    val bytes = ByteArrayOutputStream()
    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, bytes))
    return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
}
