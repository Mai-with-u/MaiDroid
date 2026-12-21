package org.maiwithu.maidroid.maibot.update

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.nio.file.Files
import org.maiwithu.maidroid.diagnostics.Failure
import org.maiwithu.maidroid.diagnostics.FailureCause
import org.maiwithu.maidroid.diagnostics.FailureStep
import org.maiwithu.maidroid.runtime.flushFileSystems
import org.maiwithu.maidroid.runtime.writeTextAtomically

internal enum class UpdateStage { Checkout, Sync, RestoreGit, Repair }

internal data class GitRevision(val channel: MaiBotChannel, val commit: String) {
    init {
        require(commit.matches(Regex("[0-9a-f]{40}"))) { "无效的 MaiBot 提交号" }
    }

    override fun toString() = "${channel.branch} $commit"
}

// 前两列兼容旧版“分支 提交”。只在更新尚未完成、麦麦尚未启动时允许切回旧提交。
internal data class PendingUpdate(
    val target: GitRevision?,
    val previous: GitRevision? = null,
    val stage: UpdateStage = UpdateStage.Checkout,
    val method: String = "update"
) {
    init {
        require(method in setOf("update", "restore", "repair", "rollback"))
        require((target == null) == (stage == UpdateStage.Repair))
        require(stage != UpdateStage.RestoreGit || method == "restore")
    }

    fun encode() = "${target ?: "- -"} $stage $method ${previous ?: "- -"}\n"

    companion object {
        fun parse(raw: String): PendingUpdate {
            val parts = raw.trim().split(Regex("\\s+"))
            require(parts.size == 2 || parts.size == 6) { "更新记录不完整，请恢复官方安装" }
            fun revision(i: Int): GitRevision? {
                if (parts[i] == "-" && parts[i + 1] == "-") return null
                val channel = requireNotNull(MaiBotChannel.ofBranch(parts[i])) { "更新记录中的分支无效" }
                return GitRevision(channel, parts[i + 1])
            }
            if (parts.size == 2) return PendingUpdate(revision(0))
            return PendingUpdate(revision(0), revision(4), UpdateStage.valueOf(parts[2]), parts[3])
        }
    }
}

/** 必须在 IO 线程并持有维护锁时推进。先持久化意图，再执行可重复的单步。 */
internal class UpdateJournal(
    root: File,
    private val flush: () -> Boolean = ::flushFileSystems,
    private val syncDirectory: (File) -> Unit = { dir ->
        val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }
) {
    private val file = File(root, MaiBotUpdateScripts.UPDATE_PENDING_FILE.removePrefix("/"))
    val pending get() = file.isFile

    fun read(): PendingUpdate {
        check(!Files.isSymbolicLink(file.toPath()) && file.length() in 1..512) { "更新记录异常，请恢复官方安装" }
        return PendingUpdate.parse(file.readText())
    }

    private fun save(plan: PendingUpdate) {
        check(!Files.isSymbolicLink(File(file.parent, "${file.name}.maidroid.tmp").toPath()))
        file.writeTextAtomically(plan.encode())
        syncDirectory(file.parentFile!!)
    }

    suspend fun execute(
        initial: PendingUpdate,
        checkout: suspend (PendingUpdate) -> Failure?,
        sync: suspend () -> Failure?,
        completed: (String) -> Unit
    ): Failure? {
        var plan = initial
        var original: Failure? = null
        while (true) {
            save(plan)
            if (plan.stage == UpdateStage.Checkout || plan.stage == UpdateStage.RestoreGit) {
                checkout(plan)?.let { return it }
                check(flush()) { "源码尚未落盘，下次重新检出" }
                plan = plan.copy(stage = UpdateStage.Sync)
                save(plan)
            }
            val failure = sync()
            if (failure == null) {
                check(flush()) { "依赖尚未落盘，下次继续同步" }
                Files.delete(file.toPath())
                syncDirectory(file.parentFile!!)
                completed(plan.method)
                return if (plan.method == "rollback") {
                    val reason = original ?: Failure(FailureStep.UvSync, "上次更新未完成")
                    reason.copy(message = "${reason.message}。已恢复更新前的提交和依赖。")
                } else null
            }
            // 断网、空间不足、进程被杀都保留同步阶段。仅明确的新版构建或解析失败回退一次。
            val old = plan.previous
            if (old == null || old == plan.target || failure.step != FailureStep.UvSync ||
                failure.cause !in setOf(FailureCause.DependencyConflict, FailureCause.DependencyBuild)) {
                return failure
            }
            original = failure
            plan = PendingUpdate(old, method = "rollback")
        }
    }
}
