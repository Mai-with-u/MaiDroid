package org.maiwithu.maidroid.pet.assistant

import java.io.File
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 模型 ZIP 只读，绝不按包内路径解压。只向渲染器提供白名单资源，不加载脚本和外部网址。 */
internal class AssistantArchive(val file: File) {
    val resources = mutableMapOf<String, String>()
    val config: String
    val name: String

    init {
        ZipFile(file).use { zip ->
            require(zip.size() in 1..2048) { "模型文件数量异常" }
            val models = zip.entries().asSequence().filter {
                !it.name.startsWith("__MACOSX/") && it.name.endsWith(".model3.json")
            }.toList()
            val model = requireNotNull(models.singleOrNull()) { "请提供只含一个 .model3.json 的 ZIP" }
            name = model.name.substringAfterLast('/').removeSuffix(".model3.json")
            val root = model.name.removeSuffix("$name.model3.json")
            fun entry(path: String, limit: Long): java.util.zip.ZipEntry {
                val item = requireNotNull(zip.getEntry(path)) { "模型缺少引用的资源" }
                require(item.size in 1..limit) { "模型资源大小异常" }
                return item
            }
            fun register(key: String, path: String, extension: String, limit: Long): String {
                val relative = path.removePrefix("./")
                require(relative.endsWith(extension, true) && ':' !in relative && '\\' !in relative &&
                    relative.split('/').none { it == ".." || it == "." || it.isBlank() }) { "模型引用路径无效" }
                val item = entry(root + relative, limit)
                resources[key] = item.name
                return key
            }
            val content = zip.getInputStream(entry(model.name, 1024 * 1024L)).bufferedReader().use { it.readText() }
            val refs = Json.parseToJsonElement(content).jsonObject.getValue("FileReferences").jsonObject
            register("model.moc3", refs.getValue("Moc").jsonPrimitive.content, ".moc3", 32L shl 20)
            zip.getInputStream(zip.getEntry(resources.getValue("model.moc3"))).use { input ->
                val header = ByteArray(5)
                java.io.DataInputStream(input).readFully(header)
                require(String(header, 0, 4, Charsets.US_ASCII) == "MOC3" && header[4].toInt() in 1..5) {
                    "不支持此版本的 Cubism 模型"
                }
            }
            val textures = refs.getValue("Textures").jsonArray
            require(textures.size in 1..8) { "需要 1 至 8 张模型纹理" }
            var pixels = 0L
            val files = textures.mapIndexed { index, item ->
                val key = register("texture$index.png", item.jsonPrimitive.content, ".png", 40L shl 20)
                java.io.DataInputStream(zip.getInputStream(zip.getEntry(resources.getValue(key)))).use {
                    require(it.readLong() == -8552249625308161526L && it.readInt() == 13 && it.readInt() == 0x49484452)
                    val width = it.readInt()
                    val height = it.readInt()
                    require(width in 1..4096 && height in 1..4096) { "纹理尺寸超过 4096" }
                    pixels += width.toLong() * height
                }
                "\"$key\""
            }
            require(pixels <= 4L * 4096 * 4096) { "纹理总面积过大" }
            val physics = refs["Physics"]?.jsonPrimitive?.content?.let {
                register("model.physics3.json", it, ".physics3.json", 4L shl 20)
                ""","Physics":"model.physics3.json""""
            }.orEmpty()
            refs["DisplayInfo"]?.jsonPrimitive?.content?.let {
                register("labels.json", it, ".cdi3.json", 2L shl 20)
            }
            // 重新构造索引，模型自带的任意 URL、音频、动作和额外文件都不能触发请求。
            config = """{"Version":3,"FileReferences":{"Moc":"model.moc3","Textures":[${files.joinToString()}]$physics}}"""
        }
    }
}
