package org.maiwithu.maidroid.diagnostics

// dpkg 失败后还会继续解包，保存首个错误附近的行以及最终摘要。只接收单条命令的输出。
private val packageError = Regex("""^(?:dpkg(?:-deb)?: error|E: |W: GPG error:|\s*Unknown error executing apt-key|Killed\s*$)""")

internal fun commandEvidence(output: String): List<String> {
    val first = ArrayList<String>()
    val tail = ArrayDeque<String>()
    val markers = ArrayList<String>()
    var after = 0
    var found = false
    for (raw in output.lineSequence()) {
        val line = raw.take(380)
        if (line.startsWith(AUTO_FIX_LOG_PREFIX)) {
            first.clear()
            tail.clear()
            found = false
            after = 0
        }
        if ((line.startsWith("[进程] ") || line.startsWith("[uv] ") || line.startsWith(AUTO_FIX_LOG_PREFIX)) && markers.size < 24) markers.add(line)
        if (!found && packageError.containsMatchIn(line)) {
            first.addAll(tail.takeLast(3))
            found = true
            after = 8
        }
        if (after > 0) {
            first.add(line)
            after--
        }
        if (tail.size == 38) tail.removeFirst()
        tail.addLast(line)
    }
    return markers + (first + tail).distinct().filterNot { it in markers }
}
