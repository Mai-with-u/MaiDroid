package org.maiwithu.maidroid.pet.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** 单句识别与播报轮流持有音频，旧监听器和被打断的播报都不能重新开麦。 */
internal class AssistantSpeech(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var input: SpeechRecognizer? = null
    private var output: TextToSpeech? = null
    private var ready = false
    private var sequence = 0
    private var finished: ((Boolean) -> Unit)? = null
    val speaking: Boolean get() = finished != null

    init {
        output = TextToSpeech(context) { status ->
            main.post {
                val engine = output ?: return@post
                ready = status == TextToSpeech.SUCCESS && engine.setLanguage(Locale.SIMPLIFIED_CHINESE) >= 0
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) = Unit
                    override fun onDone(id: String?) = complete(id, true)
                    @Deprecated("兼容旧版语音引擎")
                    override fun onError(id: String?) = complete(id, false)
                })
            }
        }
    }

    private fun complete(id: String?, success: Boolean) {
        main.post {
            if (id == sequence.toString()) {
                val callback = finished
                finished = null
                callback?.invoke(success)
            }
        }
    }

    fun speak(text: String, done: (Boolean) -> Unit) {
        if (!ready) return done(false)
        finished = done
        val id = (++sequence).toString()
        val result = output?.speak(text.take(TextToSpeech.getMaxSpeechInputLength()), TextToSpeech.QUEUE_ADD, null, id)
        if (result != TextToSpeech.SUCCESS) complete(id, false)
    }

    fun listen(partial: (String) -> Unit, result: (String) -> Unit, volume: (Float) -> Unit, error: (String) -> Unit) {
        stop()
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return error("请在悬浮桌宠设置中授权麦克风，或打字提问")
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            return error("未找到系统语音识别服务，可以打字提问")
        }
        val recognizer = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
            ?: return error("无法启动语音识别，可以打字提问")
        input = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) {
                if (input === recognizer) volume(rmsdB)
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            private fun first(data: Bundle?) =
                data?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()

            override fun onPartialResults(data: Bundle?) {
                if (input === recognizer) partial(first(data))
            }

            override fun onResults(results: Bundle?) {
                if (input !== recognizer) return
                val text = first(results)
                stop()
                if (text.isEmpty()) error("没听清，点「说话」重试") else result(text)
            }

            override fun onError(code: Int) {
                if (input !== recognizer) return
                stop()
                error(when (code) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没听清，点「说话」重试"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "语音识别无权录音，请检查麦克风权限"
                    else -> "系统语音识别失败（$code），可以打字提问"
                })
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        runCatching { recognizer.startListening(intent) }.onFailure {
            stop()
            error("无法开始录音，请检查系统语音服务")
        }
    }

    fun stop() {
        sequence++
        finished = null
        val old = input
        input = null
        old?.cancel()
        old?.destroy()
        output?.stop()
    }

    fun close() {
        stop()
        output?.shutdown()
        output = null
    }
}
