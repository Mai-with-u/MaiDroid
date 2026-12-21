package org.maiwithu.maidroid.remote

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PendingReportsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun restartIgnoresInterruptedWriteAndExpiresOldData() {
        var now = System.currentTimeMillis()
        val name = "a".repeat(32)
        val dir = tmp.newFolder()
        val queue = PendingReports(dir) { now }
        assertNull(queue.put("../unsafe", "sample"))
        assertNull(queue.put(name, "x".repeat(25000)))
        queue.put(name, "committed")
        File(dir, "$name.maidroid.tmp").writeText("partial")
        val restarted = PendingReports(dir) { now }
        assertEquals("committed", restarted.entries().single().readText())
        now += 86_401_000
        assertTrue(restarted.entries().isEmpty())
        restarted.putRecovery("recovery_ssh", "release/1")
        val event = restarted.entries().single()
        assertTrue(restarted.matchesRecovery(event, "release/1"))
        assertFalse(restarted.matchesRecovery(event, "release/2"))
        event.writeText("truncated")
        assertFalse(restarted.matchesRecovery(event, "release/1"))
        restarted.clear()
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun coalescesDuplicateAndBoundsQueue() {
        var now = System.currentTimeMillis()
        val queue = PendingReports(tmp.newFolder()) { now }
        repeat(20) {
            now += 2000
            val name = it.toString().padStart(32, '0')
            queue.put(name, "first")
            queue.put(name, "last")
        }
        assertEquals(16, queue.entries().size)
        assertTrue(queue.entries().all { it.readText() == "last" })
    }
}
