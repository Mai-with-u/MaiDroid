package org.maiwithu.maidroid.maibot.update

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.maiwithu.maidroid.maibot.MaiBotScripts
import org.maiwithu.maidroid.runtime.GitHubMirror

class OfficialInstallTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = temp.root
    private val live get() = File(root, "opt/MaiBot")
    private val previous get() = File(root, ".maidroid-restore/previous")
    private val pending get() = File(root, MaiBotUpdateScripts.UPDATE_PENDING_FILE.removePrefix("/"))
    private fun reopen() = OfficialInstall(root) {}

    private fun File.put(path: String, data: String) {
        val target = File(this, path)
        target.parentFile!!.mkdirs()
        target.writeText(data)
    }

    private fun prepared(): OfficialInstall {
        live.put("bot.py", "old")
        live.put("host/registry.sqlite3", "registry")
        live.put("bots/a/data/MaiBot.db-wal", "wal")
        live.put("plugins/custom/plugin.py", "custom")
        live.put("config/settings.toml", "settings")
        live.put("data/MaiBot.db", "memory")
        live.put(".venv/old", "old")
        pending.parentFile!!.mkdirs()
        pending.writeText("old commit")
        return reopen().apply {
            prepare()
            staged.put("bot.py", "new")
            staged.put(".git/HEAD", "official")
        }
    }

    @Test
    fun offlineRepairAndInterruptedPreparationNeverReplaceLiveFiles() {
        val install = prepared()
        live.put("pyproject.toml", "original")
        live.put("custom.py", "local")
        install.prepare()
        install.stageCurrentSource()
        assertFalse(File(install.staged, ".venv").exists())
        assertFalse(File(install.staged, "bots").exists())
        assertEquals("local", File(install.staged, "custom.py").readText())
        install.staged.put(".venv/partial", "partial")
        reopen().recover()
        assertEquals("old", File(live, ".venv/old").readText())
        reopen().prepare()
        assertFalse(install.staged.exists())
        assertEquals("memory", File(live, "data/MaiBot.db").readText())
    }

    @Test
    fun restoreWithoutGitKeepsDataAndFullOriginal() {
        val install = prepared()
        live.put("plugins/bundled/main.py", "old")
        live.put("plugins/bundled/config.toml", "user")
        install.staged.put("plugins/bundled/main.py", "new")
        install.copyUserData()
        val archive = install.publish()
        assertEquals("old", File(archive, "bot.py").readText())
        assertEquals("new", File(live, "bot.py").readText())
        assertFalse(File(live, ".venv/old").exists())
        assertEquals("new", File(live, "plugins/bundled/main.py").readText())
        assertEquals("user", File(live, "plugins/bundled/config.toml").readText())
        for (path in listOf("host/registry.sqlite3", "bots/a/data/MaiBot.db-wal", "plugins/custom/plugin.py",
            "config/settings.toml", "data/MaiBot.db")) {
            assertEquals(File(archive, path).readText(), File(live, path).readText())
        }
        assertFalse(pending.exists())
        assertNull(reopen().recover())
    }

    @Test
    fun interruptionDuringDataCopyLeavesOriginalAndNextAttemptDiscardsOnlyStaging() {
        val install = prepared()
        install.staged.put("data/MaiBot.db", "partial")
        assertNull(reopen().recover())
        reopen().prepare()
        assertFalse(install.staged.exists())
        assertEquals("memory", File(live, "data/MaiBot.db").readText())
        assertTrue(pending.exists())
    }

    @Test
    fun interruptionBetweenRenamesRollsBackOffline() {
        prepared()
        Files.move(live.toPath(), previous.toPath())
        assertNull(reopen().recover())
        assertEquals("old", File(live, "bot.py").readText())
        assertTrue(pending.exists())
        assertNull(reopen().recover())
    }

    @Test
    fun interruptionAfterNewDirectoryIsVisibleFinishesArchiveOnly() {
        val install = prepared()
        install.copyUserData()
        Files.move(live.toPath(), previous.toPath())
        Files.move(install.staged.toPath(), live.toPath())
        val archive = checkNotNull(reopen().recover())
        assertEquals("old", File(archive, "bot.py").readText())
        assertEquals("new", File(live, "bot.py").readText())
        assertFalse(pending.exists())
        assertNull(reopen().recover())
    }

    @Test
    fun failureOfSecondRenameRestoresPreviousImmediately() {
        prepared()
        // 第一次改名落盘后让第二次改名失败，复现存储异常而非预检失败。
        var injected = false
        val install = OfficialInstall(root) {
            if (!injected && previous.exists()) {
                injected = true
                Files.move(File(root, ".maidroid-restore/MaiBot").toPath(), File(root, "unavailable").toPath())
            }
        }
        assertTrue(runCatching { install.publish() }.isFailure)
        assertTrue(injected)
        assertEquals("old", File(live, "bot.py").readText())
    }

    @Test
    fun isolationIsCheckedBeforeCloneSyncAndVerification() {
        val install = prepared()
        val clone = MaiBotUpdateScripts.cloneOfficial(MaiBotChannel.Testing, listOf(GitHubMirror("直连", "")))
        assertTrue(clone.body.contains("--branch dev"))
        assertTrue(clone.body.contains(MaiBotScripts.REPOSITORY_URL))
        for (script in listOf(clone, MaiBotScripts.syncDependencies(), MaiBotUpdateScripts.verifyOfficial())) {
            val isolated = install.isolated(script)
            assertEquals("/opt", isolated.extraBinds.single().containerTarget)
            assertTrue(isolated.body.substringBefore('\n').contains("exit 1"))
            assertTrue(isolated.body.endsWith(script.body))
        }
    }
}
