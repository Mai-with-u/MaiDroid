package org.maiwithu.maidroid.terminal

import java.io.Reader

internal const val LINE_LIMIT = 16 * 1024
private const val SKIPPED = "…[已截断]…"

internal fun String.limitLogLine(): String = if (length <= LINE_LIMIT) this else
    take(LINE_LIMIT / 2 - SKIPPED.length) + SKIPPED + takeLast(LINE_LIMIT / 2)

// 直接分块读进程管道，超长行只保留开头和滚动的末尾。兼容 CR、LF 及跨块 CRLF。
internal inline fun <T> Reader.useBoundedLines(block: (Sequence<String>) -> T): T =
    use { block(it.boundedLines()) }

internal fun Reader.boundedLines(): Sequence<String> = sequence {
    val buffer = CharArray(4096)
    val line = StringBuilder()
    var cr = false
    var truncated = false
    fun finish(): String {
        val result = if (truncated) line.toString().limitLogLine() else line.toString()
        line.setLength(0)
        truncated = false
        return result
    }
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        for (i in 0 until n) {
            val ch = buffer[i]
            if (ch == '\r' || ch == '\n') {
                if (!(cr && ch == '\n')) yield(finish())
            } else {
                line.append(ch)
                if (line.length > 2 * LINE_LIMIT) {
                    line.delete(LINE_LIMIT / 2, LINE_LIMIT + LINE_LIMIT / 2)
                    truncated = true
                }
            }
            cr = ch == '\r'
        }
    }
    if (line.isNotEmpty()) yield(finish())
}
