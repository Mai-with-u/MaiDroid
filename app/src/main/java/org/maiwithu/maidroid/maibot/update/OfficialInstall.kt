package org.maiwithu.maidroid.maibot.update

import android.system.Os
import android.system.OsConstants
import org.maiwithu.maidroid.runtime.ContainerBindMount
import org.maiwithu.maidroid.runtime.ContainerScript
import org.maiwithu.maidroid.runtime.writeTextAtomically
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID

/**
 * 新环境在独立的 /opt 下按最终路径构建，避免移动后 Python 脚本的绝对路径失效。
 * 旧目录移出到 previous -> 新目录就位 -> 旧目录归档。previous 的存在就是切换记录。
 */
internal class OfficialInstall(
    private val root: File,
    private val syncDirectory: (File) -> Unit = ::syncParent
) {
    private val live = File(root, "opt/MaiBot")
    private val work = File(root, ".maidroid-restore")
    private val previous = File(work, "previous")
    private val token = File(work, ".owner")
    private val pending = File(root, MaiBotUpdateScripts.UPDATE_PENDING_FILE.removePrefix("/"))
    val staged = File(work, "MaiBot")
    private val intent = File(work, ".in-progress")

    // 记录构建意图和通道，准备中被杀后可直接重试，绝不把未完成的副本当成可用安装。
    fun rememberBuild(operation: String, channel: MaiBotChannel?) {
        check(!Files.isSymbolicLink(File(work, ".in-progress.maidroid.tmp").toPath()))
        intent.writeTextAtomically("$operation:${channel?.branch.orEmpty()}")
        syncDirectory(work)
    }

    fun interruptedBuild(): Pair<String, MaiBotChannel?>? = runCatching {
        if (!token.isFile || previous.exists() || !intent.isFile || intent.length() > 32 ||
            Files.isSymbolicLink(work.toPath()) || Files.isSymbolicLink(intent.toPath())) return null
        val raw = intent.readText()
        val method = raw.substringBefore(':')
        if (method !in listOf("repair", "update", "restore", "switch")) return null
        method to MaiBotChannel.ofBranch(raw.substringAfter(':'))
    }.getOrNull()

    fun clearBuild() {
        if (Files.deleteIfExists(intent.toPath())) syncDirectory(work)
    }

    fun dataBytes(): Long = userData.sumOf { org.maiwithu.maidroid.runtime.StorageSpace.sizeOf(File(live, it)) }

    private val lastBackup = File(work, ".last-backup")

    // 只列出由本应用归档且包含运行环境的上一份快照，避免猜测用户目录用途。
    fun rollbackPoint(): String? = runCatching {
        check(!Files.isSymbolicLink(work.toPath()) && !Files.isSymbolicLink(lastBackup.toPath()))
        val name = lastBackup.takeIf { it.isFile && it.length() in 1..100 }?.readText() ?: return null
        check(Regex("MaiBot[.]backup-[a-f0-9-]{36}").matches(name))
        val dir = File(live.parentFile, name)
        check(!Files.isSymbolicLink(dir.toPath()) && File(dir, "bot.py").isFile &&
            File(dir, ".venv/pyvenv.cfg").isFile && File(dir, "pyproject.toml").isFile)
        name
    }.getOrNull()

    fun rollback(name: String): File {
        check(!pending.exists()) { "请先完成上次的旧版更新" }
        prepare()
        check(name == rollbackPoint()) { "备份已变化，请重新选择" }
        return exchange(File(live.parentFile, name))
    }

    // 进程重建后，先于服务、自动更新和备份读取安装目录。这里不联网，也不遍历大目录。
    fun recover(): File? {
        if (!previous.exists()) return null
        check(!live.exists() || !staged.exists()) { "两个安装目录均存在，保留原目录等待检查" }
        check(!Files.isSymbolicLink(work.toPath()) && token.isFile) { "恢复目录异常，原文件已保留" }
        if (!live.exists()) {
            move(previous, live)
            return null
        }
        clearBuild()
        // 新目录已经就位，不再用旧仓库的提交号续装。
        if (pending.exists()) {
            Files.delete(pending.toPath())
            syncDirectory(pending.parentFile!!)
        }
        val archive = File(live.parentFile, "MaiBot.backup-${UUID.randomUUID()}")
        check(!Files.isSymbolicLink(File(work, ".last-backup.maidroid.tmp").toPath()))
        lastBackup.writeTextAtomically(archive.name)
        syncDirectory(work)
        move(previous, archive)
        return archive
    }

    fun prepare() {
        recover()
        check(live.parentFile!!.isDirectory && !Files.isSymbolicLink(live.parentFile!!.toPath()) &&
            !Files.isSymbolicLink(live.toPath())) { "MaiBot 路径异常" }
        check(!live.exists() || live.isDirectory) { "MaiBot 路径不是目录" }
        check(!Files.isSymbolicLink(work.toPath())) { "临时目录不能是符号链接" }
        if (!work.exists()) check(work.mkdir())
        check(!Files.isSymbolicLink(token.toPath()))
        val tmp = File(work, ".owner.maidroid.tmp")
        check(!Files.isSymbolicLink(tmp.toPath()))
        check(token.isFile || work.listFiles()?.all { it == tmp } == true) { "临时目录已被占用" }
        // 先释放断电前只装了一半的副本，再评估空间，防止上次下载占满磁盘后无法重试。
        discardStaged()
        clearBuild()
        token.writeTextAtomically(UUID.randomUUID().toString())
    }

    fun discardStaged() {
        if (!token.isFile || Files.isSymbolicLink(work.toPath()) || previous.exists()) return
        if (Files.exists(staged.toPath(), NOFOLLOW_LINKS)) removeEntry(staged)
    }

    private fun removeEntry(file: File) {
        if (Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) {
            file.setWritable(true)
            for (child in file.listFiles() ?: error("无法读取临时目录")) removeEntry(child)
        }
        Files.delete(file.toPath())
    }

    fun isolated(script: ContainerScript): ContainerScript {
        val id = UUID.fromString(token.readText())
        // PRoot 绑定缺失时必须在 git 或 uv 触碰现有安装前退出。
        return script.copy(
            body = """[ "$(cat /opt/.owner)" = "$id" ] || { echo '恢复目录挂载失败'; exit 1; }""" +
                "\n" + script.body,
            extraBinds = script.extraBinds + ContainerBindMount(work.name, "/opt")
        )
    }

    // 只修依赖时沿用用户当前源码和仓库。数据库在停机后复制，不继承半成品虚拟环境。
    fun stageCurrentSource(resume: Boolean = false) {
        check(staged.mkdir())
        for (entry in live.listFiles() ?: error("读取麦麦目录失败")) {
            if (entry.name !in userData && entry.name != ".venv" && !entry.name.startsWith(".venv.broken.")) {
                copyEntry(entry, File(staged, entry.name), false)
            }
        }
        if (resume) {
            check(Files.isDirectory(File(staged, ".git").toPath(), NOFOLLOW_LINKS)) { "缺少可续装的独立 Git 仓库" }
        } else {
            check(File(staged, "pyproject.toml").isFile && File(staged, "bot.py").isFile)
        }
    }

    private val userData = listOf("config", "data", "plugins", "host", "bots", ".env")

    // 只复制用户数据，保留 SQLite 的 WAL 与实例注册表，不继承旧源码、Git 元数据或虚拟环境。
    fun copyUserData() {
        check(staged.isDirectory && !Files.isSymbolicLink(staged.toPath()))
        for (name in userData) {
            val source = File(live, name)
            if (Files.exists(source.toPath(), NOFOLLOW_LINKS)) copyEntry(source, File(staged, name), name == "plugins")
        }
    }

    private fun copyEntry(source: File, target: File, keepBundled: Boolean) {
        // 官方内置插件随代码更新，额外的配置与自装插件仍保留。
        if (keepBundled && Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS)) return
        check(!Files.isSymbolicLink(target.toPath())) { "恢复目标含有链接：${target.name}" }
        if (Files.isDirectory(source.toPath(), NOFOLLOW_LINKS)) {
            if (!target.exists()) check(target.mkdir()) { "无法创建 ${target.name}" }
            check(target.isDirectory)
            val children = source.listFiles() ?: error("无法读取 ${source.name}")
            for (child in children) copyEntry(child, File(target, child.name), keepBundled)
        } else {
            check(Files.isRegularFile(source.toPath(), NOFOLLOW_LINKS) || Files.isSymbolicLink(source.toPath())) {
                "无法复制特殊文件 ${source.name}"
            }
            Files.copy(source.toPath(), target.toPath(), NOFOLLOW_LINKS, REPLACE_EXISTING)
            if (!Files.isSymbolicLink(source.toPath()) && source.canExecute()) check(target.setExecutable(true))
        }
    }

    fun publish(): File {
        check(staged.isDirectory && !previous.exists())
        // 原本目录缺失时也要用 previous 标记切换，确保旧的续装记录不会落在新仓库上。
        if (!live.exists()) check(live.mkdir())
        return exchange(staged)
    }

    private fun exchange(candidate: File): File {
        try {
            move(live, previous)
            move(candidate, live)
        } finally {
            // 第二步出错当场回滚；被强杀时由下次进程初始化执行同一判断。
            if (!live.exists()) recover()
        }
        return checkNotNull(recover())
    }

    private fun move(from: File, to: File) {
        check(!Files.exists(to.toPath(), NOFOLLOW_LINKS))
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
        syncDirectory(to.parentFile!!)
        syncDirectory(from.parentFile!!)
    }
}

// 文件内容在切换前统一刷盘；每次改名后分别持久化两个父目录。
private fun syncParent(dir: File) {
    val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
    try {
        Os.fsync(fd)
    } finally {
        Os.close(fd)
    }
}
