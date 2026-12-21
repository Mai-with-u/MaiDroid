package org.maiwithu.maidroid.remote

import java.io.File
import org.maiwithu.maidroid.runtime.writeTextAtomically

// 仅保存已脱敏、已编码的请求。由 RemoteOpsManager 在 IO 线程持锁调用，不备份到云端。
internal class PendingReports(private val dir: File, private val now: () -> Long = System::currentTimeMillis) {
    private val key = Regex("[0-9a-f]{32}|recovery_(auto|manual|update|repair|restore|rollback|git|ssh|appcheck|apt)")

    // 恢复事件也绑定产生它的构建。升级后不把旧版本的恢复归到新版本上。
    fun putRecovery(name: String, build: String) = put(name, "$name|$build")

    fun matchesRecovery(file: File, build: String): Boolean =
        file.name.startsWith("recovery_") && runCatching { file.readText() == "${file.name}|$build" }.getOrDefault(false)

    fun put(name: String, json: String): File? {
        if (!key.matches(name) || json.isBlank() || json.toByteArray().size > 24 * 1024) return null
        val file = File(dir, name)
        // 同步重试同一指纹时覆盖旧样本。恢复事件只保留枚举，同类离线事件合并为一条。
        return runCatching {
            file.writeTextAtomically(json)
            file.setLastModified(now())
            entries()
            file
        }.getOrNull()
    }

    fun entries(): List<File> {
        val current = now()
        val files = dir.listFiles().orEmpty().filter { file ->
            val keep = key.matches(file.name) && file.length() in 1L..24576L &&
                current - file.lastModified() in 0L..86_400_000L
            if (!keep) file.delete()
            keep
        }.sortedByDescending { it.lastModified() }
        files.drop(16).forEach { it.delete() }
        return files.take(16).reversed()
    }

    fun clear() {
        dir.listFiles().orEmpty().forEach { it.delete() }
    }
}
