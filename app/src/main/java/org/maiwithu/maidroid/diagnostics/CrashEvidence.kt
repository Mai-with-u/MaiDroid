package org.maiwithu.maidroid.diagnostics

import org.maiwithu.maidroid.terminal.TerminalLog
import java.io.InputStream

// 只取主线程的 Java 帧名，绝不上传原始 ANR 文件、进程命令行、锁对象或其他线程数据。
internal fun mainThreadFrames(input: InputStream): List<String> {
    val bytes = ByteArray(192 * 1024)
    var used = 0
    while (used < bytes.size) {
        val n = input.read(bytes, used, bytes.size - used)
        if (n <= 0) break
        used += n
    }
    val frame = Regex("""at ((?:org\.maiwithu\.maidroid|android|androidx|java|kotlin|kotlinx|org\.mozilla|com\.android)\.[\w.$<>-]+)\(.*""")
    return String(bytes, 0, used, Charsets.UTF_8).lineSequence()
        .dropWhile { !it.startsWith("\"main\" ") }.drop(1)
        .takeWhile { !it.startsWith('"') && !it.startsWith("-----") }
        .mapNotNull { frame.matchEntire(it.trim())?.groupValues?.get(1)?.take(155) }
        .take(24).toList()
}

internal object HeapEvidence {
    @Volatile var webUi = "closed"
    @Volatile var lastTrim = -1

    // 崩溃时仅统计终端占用，不重排、拼接或解析日志正文。
    fun summary(): String {
        val runtime = Runtime.getRuntime()
        val lines = TerminalLog.logs.value
        return "[heap] usedMb=${(runtime.totalMemory() - runtime.freeMemory()) / 1048576} " +
            "maxMb=${runtime.maxMemory() / 1048576} logChars=${lines.sumOf { it.length }} " +
            "lines=${lines.size} webUi=$webUi trim=$lastTrim"
    }
}
