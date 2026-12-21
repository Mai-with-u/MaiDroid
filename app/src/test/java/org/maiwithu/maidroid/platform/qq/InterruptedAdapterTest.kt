package org.maiwithu.maidroid.platform.qq

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.maiwithu.maidroid.platform.snowluma.SnowLumaFiles
import org.maiwithu.maidroid.runtime.RuntimePaths

class InterruptedAdapterTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun recoverMissingAppButNeverOverwriteNewApp() {
        val files = SnowLumaFiles(RuntimePaths(tmp.root, tmp.root))
        val old = File(files.appDir.parentFile, "app.previous")
        old.mkdirs()
        File(old, "index.mjs").writeText("old")
        files.recoverSwap()
        assertEquals("old", files.entry.readText())
        files.entry.writeText("new")
        old.mkdir()
        files.recoverSwap()
        assertEquals("new", files.entry.readText())
    }

    @Test fun restorePluginAndPreserveConfigAcrossUpgrade() {
        val previous = tmp.newFolder(".adapter.maidroid-previous")
        File(previous, "plugin.py").writeText("old")
        File(previous, "_manifest.json").writeText("{}")
        File(previous, "config.toml").writeText("custom")
        recoverAdapterSwap(tmp.root)
        val target = File(tmp.root, "adapter")
        val staging = tmp.newFolder("staging")
        File(staging, "plugin.py").writeText("new")
        assertNull(moveStagingToTarget(staging, target))
        recoverAdapterSwap(tmp.root)
        assertEquals("new", File(target, "plugin.py").readText())
        assertEquals("custom", File(target, "config.toml").readText())
    }
}
