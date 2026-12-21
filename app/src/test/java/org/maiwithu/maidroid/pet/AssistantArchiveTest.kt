package org.maiwithu.maidroid.pet

import java.io.DataOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.maiwithu.maidroid.pet.assistant.AssistantArchive

/** 合成 ZIP 验证模型导入边界，不依赖私有模型或样例贴图。 */
class AssistantArchiveTest {
    @get:Rule val temp = TemporaryFolder()

    private fun pack(
        path: String = "./tex/skin.png",
        size: Int = 1024,
        version: Int = 5,
        second: Boolean = false
    ): File {
        val file = temp.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            fun write(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry("角色/$name"))
                zip.write(data)
                zip.closeEntry()
            }
            val json = """{"FileReferences":{"Moc":"avatar.moc3","Textures":["$path"],
                "Physics":"rig.physics3.json","Motions":{"Idle":[{"File":"https://example.invalid/other"}]}}}"""
            write("avatar.model3.json", json.toByteArray())
            write("avatar.moc3", "MOC3".toByteArray() + version.toByte())
            write("rig.physics3.json", "{}".toByteArray())
            write("script.js", "unused".toByteArray())
            if (second) write("extra.model3.json", json.toByteArray())
            zip.putNextEntry(ZipEntry("角色/tex/skin.png"))
            DataOutputStream(zip).apply {
                write(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
                writeInt(13)
                writeBytes("IHDR")
                writeInt(size)
                writeInt(size)
            }
            zip.closeEntry()
        }
        return file
    }

    @Test fun onlyReferencedAssetsAreExposedUnderLocalNames() {
        val model = AssistantArchive(pack())
        assertEquals("avatar", model.name)
        assertEquals("角色/tex/skin.png", model.resources["texture0.png"])
        val refs = Json.parseToJsonElement(model.config).jsonObject.getValue("FileReferences").jsonObject
        assertEquals(setOf("Moc", "Textures", "Physics"), refs.keys)
        assertFalse(model.config.contains("https"))
        assertFalse(model.resources.containsValue("角色/script.js"))
    }

    @Test fun rejectsInvalidOrAmbiguousPackages() {
        listOf(pack("../secret.png"), pack("https://example.invalid/img.png"), pack("missing.png"),
            pack(size = 8192), pack(version = 6), pack(second = true)).forEach {
            assertTrue(runCatching { AssistantArchive(it) }.isFailure)
        }
    }
}
