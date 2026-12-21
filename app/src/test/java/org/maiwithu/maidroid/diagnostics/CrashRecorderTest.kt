package org.maiwithu.maidroid.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.ZoneOffset

class CrashRecorderTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test fun oomSkipsTerminalAndAnrOnlyKeepsMainFrameNames() {
        var readTerminal = false
        val rec = CrashRecorder(temp.root, { "MaiDroid test" }, { readTerminal = true; listOf("private") })
        val text = rec.record("main", OutOfMemoryError("heap full")).readText()
        assertTrue(!readTerminal && "private" !in text && "[heap] usedMb=" in text)
        val trace = """
            Cmd line: private
            "main" prio=5 tid=1
              at android.view.View.draw(View.java:10)
              at org.maiwithu.maidroid.Main.run(private)
              lock private
            "other" prio=2
              at android.secret.private(Foo.java:1)
        """.trimIndent()
        assertEquals(listOf("android.view.View.draw", "org.maiwithu.maidroid.Main.run"),
            mainThreadFrames(trace.byteInputStream()))
        assertTrue(mainThreadFrames("no stack".byteInputStream()).isEmpty())
    }

    private var clock = 1_793_536_200_250L

    private var systemCrashes = emptyList<SystemCrash>()

    private fun recorder() = CrashRecorder(
        dir = temp.root,
        header = { "MaiDroid 0.2.0（5，debug）" },
        recentLines = { listOf("[MaiBot] 最后一行") },
        systemCrashes = { systemCrashes },
        now = { clock },
        zoneId = ZoneOffset.UTC
    )

    @Test
    fun crashFileHasHeaderStackAndRecentOutput() {
        val file = recorder().record("main", IllegalStateException("boom"))
        assertEquals("crash-20261101-123000-250.txt", file.name)
        val text = file.readText()
        assertTrue(text.startsWith("MaiDroid 0.2.0（5，debug）\n时间：2026-11-01 12:30:00 +00:00\n线程：main\n"))
        assertTrue(text.contains("java.lang.IllegalStateException: boom\n\tat "))
        assertTrue(text.contains("----- 闪退前的终端输出 -----\n[MaiBot] 最后一行"))
    }

    @Test
    fun pendingCrashIsAskedOnlyOnce() {
        val recorder = recorder()
        assertNull(recorder.pendingCrash())

        recorder.record("main", IllegalStateException("first"))
        val pending = recorder.pendingCrash()
        assertEquals(
            CrashRecord("crash-20261101-123000-250.txt", 1_793_536_200_250L, "java.lang.IllegalStateException: first"),
            pending
        )

        recorder.acknowledge(pending!!)
        assertNull(recorder.pendingCrash())

        // 之后又闪退一次，又要问
        clock += 60_000
        recorder.record("worker", RuntimeException("second"))
        assertEquals("java.lang.RuntimeException: second", recorder.pendingCrash()?.summary)
    }

    @Test
    fun nativeCrashesAndAnrsFromTheSystemAreAskedToo() {
        val recorder = recorder()
        recorder.record("main", IllegalStateException("java"))
        // 之后又被 WebView 带着原生闪退了一次：问的是更新的这次
        systemCrashes = listOf(SystemCrash(clock + 5_000, "原生代码闪退（Trap）"))
        clock += 10_000
        val pending = recorder.pendingCrash()
        assertEquals("原生代码闪退（Trap）", pending?.summary)
        assertTrue(pending!!.fromSystem)

        // 看过之后，这次和更早的 Java 闪退都不再问
        recorder.acknowledge(pending)
        assertNull(recorder.pendingCrash())

        // 三天前的系统记录不翻旧账
        systemCrashes = listOf(SystemCrash(clock - 4L * 24 * 60 * 60 * 1000, "应用无响应"))
        temp.root.resolve(".acknowledged").delete()
        temp.root.listFiles { file -> file.name.startsWith("crash-") }.orEmpty().forEach { it.delete() }
        assertNull(recorder.pendingCrash())
    }

    @Test
    fun onlyNewestTenFilesAreKept() {
        val recorder = recorder()
        repeat(12) {
            clock += 1_000
            recorder.record("main", RuntimeException("crash $it"))
        }
        val files = temp.root.listFiles { file -> file.name.startsWith("crash-") }.orEmpty()
        assertEquals(10, files.size)
        assertEquals("java.lang.RuntimeException: crash 11", recorder.pendingCrash()?.summary)
    }

    @Test
    fun latestCrashRemainsReadableAfterAcknowledgeForAutoReport() {
        val recorder = recorder()
        recorder.record("main", IllegalStateException("auto-report-test"))
        val pending = recorder.pendingCrash()!!
        recorder.acknowledge(pending)

        // 用户关掉弹窗后 pendingCrash 变为 null，但 latestCrash 仍可用于后台补报，且能读取原堆栈文件
        assertNull(recorder.pendingCrash())
        val latest = recorder.latestCrash()
        assertEquals(pending, latest)
        val text = recorder.readCrashFile(latest!!)
        assertTrue(text!!.contains("IllegalStateException: auto-report-test"))
        assertNull(recorder.readCrashFile(CrashRecord("../evil.txt", 1L, "x")))
    }
}
