package org.maiwithu.maidroid.pet.assistant

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Request

/** 普通安装不附带模型。仅在主动导入时准备固定版本的运行库，WebView 本身始终禁止联网。 */
internal object AssistantModels {
    private val libraries = mapOf(
        "core.js" to ("https://cubism.live2d.com/sdk-web/cubismcore/live2dcubismcore.min.js" to
            "25ae938cb4fe282ce189b357bcc97e603d1e1f7ec78bf04150d401c23cdc792f"),
        "pixi.js" to ("https://cdn.jsdelivr.net/npm/pixi.js@6.5.10/dist/browser/pixi.min.js" to
            "403f2f2ee8145fa17f60c5c89403056efe2680e5096ec2762036486914ed19c5"),
        "display.js" to ("https://cdn.jsdelivr.net/npm/pixi-live2d-display@0.4.0/dist/cubism4.min.js" to
            "af1267e6d52759b245766c578d905bfa025b532d5c3cc727c370957c4409e21b")
    )

    private fun directory(context: Context) = File(context.noBackupFilesDir, "assistant").apply { mkdirs() }
    private fun model(context: Context) = File(directory(context), "model.zip")

    fun script(context: Context, name: String): InputStream? =
        if (name in libraries) File(directory(context), name).inputStream() else null

    private fun prepare(context: Context, download: Boolean) {
        val client by lazy { OkHttpClient() }
        for ((name, library) in libraries) {
            val target = File(directory(context), name)
            val (url, expected) = library
            fun valid(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) } == expected
            if (target.exists() && valid(target.readBytes())) continue
            val bytes = runCatching { context.assets.open("assistant/$name").use { it.readBytes() } }
                .getOrElse {
                    check(download) { "缺少渲染组件，请重新导入模型" }
                    client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                        check(response.isSuccessful) { "渲染组件下载失败" }
                        checkNotNull(response.body).bytes()
                    }
                }
            check(valid(bytes)) { "渲染组件校验失败，请更新 MaiDroid" }
            target.writeBytes(bytes)
        }
    }

    @Synchronized
    fun current(context: Context): AssistantArchive? {
        val target = model(context)
        if (!target.exists()) {
            // 仅本地授权的定制包可提供初始模型。删除后尊重用户的选择。
            if (File(directory(context), "removed").exists()) return null
            val source = runCatching { context.assets.open("assistant/preset.zip") }.getOrNull() ?: return null
            return source.use { install(context, it, false) }
        }
        prepare(context, false)
        return AssistantArchive(target)
    }

    @Synchronized
    fun importZip(context: Context, uri: Uri): AssistantArchive =
        requireNotNull(context.contentResolver.openInputStream(uri)).use { install(context, it, true) }

    private fun install(context: Context, input: InputStream, download: Boolean): AssistantArchive {
        val temp = File.createTempFile("new", ".zip", directory(context))
        try {
            temp.outputStream().use { out ->
                val buffer = ByteArray(65536)
                var total = 0L
                while (true) {
                    val length = input.read(buffer)
                    if (length < 0) break
                    total += length
                    require(total <= 160L shl 20) { "模型压缩包不能超过 160 MiB" }
                    out.write(buffer, 0, length)
                }
            }
            AssistantArchive(temp)
            prepare(context, download)
            check(temp.renameTo(model(context))) { "保存模型失败" }
            return AssistantArchive(model(context))
        } finally {
            temp.delete()
        }
    }

    @Synchronized
    fun remove(context: Context) {
        File(directory(context), "removed").writeText("")
        val target = model(context)
        check(!target.exists() || target.delete()) { "移除模型失败" }
    }
}
