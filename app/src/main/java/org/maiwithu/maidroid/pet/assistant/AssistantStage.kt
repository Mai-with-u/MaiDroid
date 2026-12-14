package org.maiwithu.maidroid.pet.assistant

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.util.Log
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.util.zip.ZipFile

/** 不复用桌宠的认证 WebView，不注入宿主桥，舞台只能加载本地固定资源。 */
@SuppressLint("SetJavaScriptEnabled")
internal class AssistantStage(
    context: Context,
    val archive: AssistantArchive,
    private val onReady: (AssistantStage) -> Unit,
    private val onFailure: (AssistantStage) -> Unit
) : WebView(context) {
    private val origin = "https://assistant.invalid/"
    private val zip = ZipFile(archive.file)
    var ready = false
        private set

    init {
        setBackgroundColor(Color.TRANSPARENT)
        overScrollMode = OVER_SCROLL_NEVER
        isLongClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            domStorageEnabled = false
        }
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                val url = request.url.toString()
                val result = if (url.startsWith(origin)) runCatching { local(url.removePrefix(origin)) }.getOrNull() else null
                return result ?: WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                    emptyMap(), ByteArrayInputStream(byteArrayOf()))
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                onFailure(this@AssistantStage)
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView, title: String?) {
                when (title) {
                    "ready" -> {
                        Log.i("MaiAssistant", "Live2D 首帧已绘制")
                        ready = true
                        onReady(this@AssistantStage)
                    }
                    "failed" -> {
                        Log.w("MaiAssistant", "Live2D 初始化失败")
                        onFailure(this@AssistantStage)
                    }
                }
            }
        }
        loadUrl(origin + "stage.html")
    }

    private fun local(name: String): WebResourceResponse? {
        val mime = when {
            name.endsWith(".js") -> "application/javascript"
            name.endsWith(".html") -> "text/html"
            name.endsWith(".json") -> "application/json"
            name.endsWith(".png") -> "image/png"
            else -> "application/octet-stream"
        }
        val stream = when (name) {
            "stage.html", "stage.js", "pat.js", "reactions.js" -> context.assets.open("assistant/$name")
            "model.model3.json" -> archive.config.byteInputStream()
            else -> archive.resources[name]?.let { zip.getInputStream(zip.getEntry(it)) }
                ?: AssistantModels.script(context, name) ?: return null
        }
        return WebResourceResponse(mime, null, 200, "OK", mapOf("Cache-Control" to "no-store"), stream)
    }

    fun release() {
        destroy()
        zip.close()
    }
}
