package org.maiwithu.maidroid.maibot.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MaiBotUpdateScriptsTest {
    @Test
    fun `stale git locks are cleared before fetching when no git is running`() {
        listOf(MaiBotUpdateScripts.fetchLatest(), MaiBotUpdateScripts.fetchLatest("dev")).forEach { script ->
            val body = script.body
            val cleanup = body.indexOf("find .git -name '*.lock'")
            assertTrue(cleanup > 0)
            // 先确认没有 git 在跑，再在拉取之前清锁
            assertTrue(body.indexOf("if ! maidroid_git_running; then") in 0 until cleanup)
            assertTrue(cleanup < body.indexOf("maidroid_github_fetch 'https://"))
        }
    }

    @Test
    fun `schema version check scans both root database and multi-instance bot databases for max version`() {
        listOf(MaiBotUpdateScripts.fetchLatest().body, MaiBotUpdateScripts.preflight(PendingUpdate(GitRevision(MaiBotChannel.Testing, "a".repeat(40)))).body).forEach { body ->
            assertTrue(body.contains("for db_file in data/MaiBot.db bots/*/data/MaiBot.db; do"))
            assertTrue(body.contains("if [ -z \"${'$'}database_schema\" ] || [ \"${'$'}ver\" -gt \"${'$'}database_schema\" ]; then"))
        }
    }

    @Test
    fun `target schema parser uses POSIX awk supporting alias constants, annotations, and V-N fallback`() {
        val awkProgram = MaiBotUpdateScripts.TARGET_SCHEMA_AWK
        assertTrue(awkProgram.contains("vals[lhs] = val"))
        assertTrue(awkProgram.contains("sub(/:.*/, \"\", lhs)"))
        assertTrue(awkProgram.contains("V[0-9]+_SCHEMA_VERSION"))
        assertTrue(awkProgram.contains("\"LATEST_SCHEMA_VERSION\" in vals"))
        assertTrue(awkProgram.contains("saw_latest && max_v > 0"))

        listOf(MaiBotUpdateScripts.fetchLatest().body, MaiBotUpdateScripts.preflight(PendingUpdate(GitRevision(MaiBotChannel.Testing, "a".repeat(40)))).body).forEach { body ->
            assertTrue(body.contains("awk '"))
            assertFalse(body.contains("sed -n 's/^LATEST_SCHEMA_VERSION"))
        }
    }
}
