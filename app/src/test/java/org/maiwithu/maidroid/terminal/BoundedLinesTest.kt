package org.maiwithu.maidroid.terminal

import org.junit.Assert.*
import org.junit.Test

class BoundedLinesTest {
    @Test fun giantColoredLineKeepsBothEndsAndFollowingRecords() {
        val raw = "begin" + "\u001b[32mabc".repeat(500000) + "end\r\nnext\rlast"
        val lines = raw.reader().boundedLines().toList()
        assertEquals(listOf("next", "last"), lines.drop(1))
        assertEquals(LINE_LIMIT, lines.first().length)
        assertTrue(lines.first().startsWith("begin"))
        assertTrue(lines.first().endsWith("end"))
        assertTrue("已截断" in lines.first())
        assertEquals(AnsiText.parse(lines.first()).text, AnsiText.plain(lines.first()))
        val progress = "\u001b[33mabc\rX\u001b[K\n\u001b[9Gz"
        assertEquals(AnsiText.parse(progress).text, AnsiText.plain(progress))
    }
}
