package org.maiwithu.maidroid.maibot.update

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.maiwithu.maidroid.diagnostics.Failure
import org.maiwithu.maidroid.diagnostics.FailureCause
import org.maiwithu.maidroid.diagnostics.FailureStep
import org.maiwithu.maidroid.runtime.GitHubMirror

class UpdateJournalTest {
    @get:Rule val temp = TemporaryFolder()
    private val old = GitRevision(MaiBotChannel.Stable, "a".repeat(40))
    private val next = GitRevision(MaiBotChannel.Testing, "b".repeat(40))
    private val start = PendingUpdate(next, old)
    private fun journal(flush: () -> Boolean = { true }) = UpdateJournal(temp.root, flush) {}
    private fun failed(cause: FailureCause) = Failure(FailureStep.UvSync, "sync failed", cause)

    @Test fun interruptedCheckoutAndSyncResumeOnlyTheirOwnStep() = runBlocking {
        assertEquals(PendingUpdate(next), PendingUpdate.parse("$next\n"))
        assertTrue(runCatching { PendingUpdate.parse("main --help") }.isFailure)
        assertTrue(runCatching {
            journal().execute(start, { error("killed") }, { fail(); null }, {})
        }.isFailure)
        assertEquals(start, journal().read())
        val offline = failed(FailureCause.ConnectionLost)
        assertEquals(offline, journal().execute(journal().read(), { null }, { offline }, {}))
        assertEquals(start.copy(stage = UpdateStage.Sync), journal().read())
        assertNull(journal().execute(journal().read(), { error("重复检出") }, { null }, {}))
        assertFalse(journal().pending)
    }

    @Test fun rollbackCanItselfBeInterruptedAndNeverLoops() = runBlocking {
        val checked = mutableListOf<GitRevision?>()
        val conflict = failed(FailureCause.DependencyConflict)
        val failure = journal().execute(start, { checked.add(it.target); null }, { conflict }, {})
        assertEquals(conflict, failure)
        assertEquals(listOf(next, old), checked)
        assertEquals(PendingUpdate(old, stage = UpdateStage.Sync, method = "rollback"), journal().read())
        val restored = journal().execute(journal().read(), { error("重复检出") }, { null }, {})
        assertTrue(restored!!.message.contains("已恢复"))
        assertFalse(journal().pending)
    }

    @Test fun repairDoesNotUseGitAndFlushFailurePreservesTheRecord() = runBlocking {
        val repair = PendingUpdate(null, stage = UpdateStage.Repair, method = "repair")
        assertTrue(runCatching {
            journal { false }.execute(repair, { error("修依赖不检出") }, { null }, {})
        }.isFailure)
        assertEquals(repair, journal().read())
        val full = failed(FailureCause.DiskFull)
        assertEquals(full, journal().execute(start, { null }, { full }, {}))
        assertEquals(UpdateStage.Sync, journal().read().stage)
    }

    // 用临时 Git 仓库运行生成的 shell，覆盖浅拉取、切通道和 .git 丢失的恢复。
    @Test fun actualGitSwitchAndRestoreKeepDataAndVenvInPlace() {
        val shell = if (File.separatorChar == '\\') "C:/Program Files/Git/bin/bash.exe" else "/bin/sh"
        org.junit.Assume.assumeTrue(File(shell).isFile)
        val repo = temp.newFolder("app")
        fun sh(body: String, success: Boolean = true): String {
            val p = ProcessBuilder(shell, "-s").directory(repo).redirectErrorStream(true).start()
            p.outputStream.bufferedWriter().use {
                it.write("set -e\nexport GIT_CONFIG_GLOBAL=/dev/null\nsync() { :; }\n")
                it.write(body.replace("/opt/MaiBot", ".").replace("/root/.maidroid/maibot-git-repair", "../repair")
                    .replace("https://github.com/Mai-with-u/MaiBot.git", "file://${'$'}PWD/../upstream")
                    .replace("'file://${'$'}PWD/../upstream'", "\"file://${'$'}PWD/../upstream\""))
                it.write("\n")
            }
            val output = p.inputStream.bufferedReader().readText()
            assertEquals(output, success, p.waitFor() == 0)
            return output
        }
        sh("""
            git init -q -b main ../upstream
            cd ../upstream
            git config user.name Test
            git config user.email test@example.invalid
            echo old > bot.py
            echo project > pyproject.toml
            git add .
            git commit -qm old
            git branch dev
            cd ../app
            git clone -q --depth=1 "file://${'$'}PWD/../upstream" .
            mkdir -p data .venv plugins/custom bots/a config host
            echo marker > .venv/keep
            echo WAL > data/MaiBot.db-wal
            echo plugin > plugins/custom/config.toml
            cd ../upstream
            git checkout -q dev
            echo new > bot.py
            git commit -qam new
        """.trimIndent())
        val direct = listOf(GitHubMirror("直连", ""))
        // 本地远端没有该分支，fetch 失败时不得切换源码。
        sh("sleep() { :; }\n" + MaiBotUpdateScripts.fetchLatest("missing", direct).body, success = false)
        assertEquals("old", File(repo, "bot.py").readText().trim())
        assertEquals("marker", File(repo, ".venv/keep").readText().trim())
        val report = parseMaiBotUpdateReport(sh(MaiBotUpdateScripts.fetchLatest("dev", direct).body))
        assertEquals("main", report.currentBranch)
        val plan = PendingUpdate(GitRevision(MaiBotChannel.Testing, report.latest!!.commit))
        fun apply(p: PendingUpdate) {
            sh(MaiBotUpdateScripts.preflight(p).body)
            sh(MaiBotUpdateScripts.checkout(p).body)
            assertEquals("new", File(repo, "bot.py").readText().trim())
            assertEquals("marker", File(repo, ".venv/keep").readText().trim())
            assertEquals("WAL", File(repo, "data/MaiBot.db-wal").readText().trim())
            assertEquals("plugin", File(repo, "plugins/custom/config.toml").readText().trim())
        }
        assertEquals("old", File(repo, "bot.py").readText().trim())
        sh("git add -f data/MaiBot.db-wal")
        sh(MaiBotUpdateScripts.preflight(plan).body, success = false)
        assertEquals("WAL", File(repo, "data/MaiBot.db-wal").readText().trim())
        sh("git reset -q HEAD -- data/MaiBot.db-wal")
        apply(plan)
        sh("echo edited > bot.py")
        apply(plan)
        sh("mv .git ../saved-git\necho edited > bot.py")
        sh(MaiBotUpdateScripts.prepareRepository(MaiBotChannel.Testing, direct).body)
        val restore = plan.copy(stage = UpdateStage.RestoreGit, method = "restore")
        apply(restore)
        sh(MaiBotUpdateScripts.checkout(restore).body)
        sh(MaiBotUpdateScripts.cleanupRepository().body)
        sh("git fsck --connectivity-only HEAD")
    }
}
