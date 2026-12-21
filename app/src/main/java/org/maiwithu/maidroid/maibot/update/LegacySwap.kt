package org.maiwithu.maidroid.maibot.update

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE

// 兼容开发版安装在两次改名之间被杀的情况。只移动已有目录，不创建或删除数据副本。
internal fun recoverLegacySwap(root: File, syncDirectory: (File) -> Unit = ::syncParent) {
    val work = File(root, ".maidroid-restore")
    val previous = File(work, "previous")
    if (!Files.isDirectory(previous.toPath(), NOFOLLOW_LINKS)) return
    val opt = File(root, "opt")
    val live = File(opt, "MaiBot")
    check(!Files.isSymbolicLink(work.toPath()) && !Files.isSymbolicLink(opt.toPath()))
    check(Files.isRegularFile(File(work, ".owner").toPath(), NOFOLLOW_LINKS))
    if (!Files.exists(live.toPath(), NOFOLLOW_LINKS)) {
        Files.move(previous.toPath(), live.toPath(), ATOMIC_MOVE)
        syncDirectory(opt)
    } else {
        // 新目录已经就位，旧版续装记录不能再作用到新仓库。
        check(Files.isDirectory(live.toPath(), NOFOLLOW_LINKS) && !File(work, "MaiBot").exists())
        val pending = File(root, MaiBotUpdateScripts.UPDATE_PENDING_FILE.removePrefix("/"))
        if (Files.deleteIfExists(pending.toPath())) syncDirectory(pending.parentFile!!)
        val kept = File(work, "previous-preserved")
        check(!Files.exists(kept.toPath(), NOFOLLOW_LINKS))
        Files.move(previous.toPath(), kept.toPath(), ATOMIC_MOVE)
    }
    syncDirectory(work)
}

private fun syncParent(dir: File) {
    val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
    try {
        Os.fsync(fd)
    } finally {
        Os.close(fd)
    }
}
