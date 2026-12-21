package org.maiwithu.maidroid.maibot.update

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LegacySwapTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun interruptedSwapOnlyRestoresAbsentInstallation() {
        val work = tmp.newFolder(".maidroid-restore")
        File(work, ".owner").writeText("old")
        val previous = File(work, "previous")
        previous.mkdir()
        File(previous, "memory").writeText("old")
        val live = File(tmp.newFolder("opt"), "MaiBot")
        recoverLegacySwap(tmp.root) {}
        assertEquals("old", File(live, "memory").readText())
        previous.mkdir()
        File(previous, "memory").writeText("other")
        recoverLegacySwap(tmp.root) {}
        assertEquals("old", File(live, "memory").readText())
        assertEquals("other", File(work, "previous-preserved/memory").readText())
        val pending = File(tmp.root, MaiBotUpdateScripts.UPDATE_PENDING_FILE.removePrefix("/"))
        pending.parentFile!!.mkdirs()
        pending.writeText("future")
        recoverLegacySwap(tmp.root) {}
        assertTrue(pending.exists())
    }
}
