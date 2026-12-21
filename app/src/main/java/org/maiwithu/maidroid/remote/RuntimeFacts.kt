package org.maiwithu.maidroid.remote

import java.io.File
import org.maiwithu.maidroid.runtime.RuntimePaths
import org.maiwithu.maidroid.platform.qq.QqAdapterFiles

// 仅读取限定格式的版本、通道和步骤，绝不上传自定义镜像 URL、路径或配置正文。
internal fun runtimeFacts(paths: RuntimePaths, lines: List<String>, complete: Boolean): Map<String, String> = buildMap {
    put("source", "task")
    val journal = org.maiwithu.maidroid.maibot.update.UpdateJournal(paths.rootfsDir)
    val root = paths.maiBotDir
    val version = Regex("""\d{1,4}\.\d{1,4}\.\d{1,4}""")
    fun first(path: String, prefix: String) = runCatching {
        File(root, path).takeIf { it.isFile && it.length() < 16384 }?.useLines { seq ->
            seq.firstOrNull { it.startsWith(prefix) }?.removePrefix(prefix)?.trim()
        }
    }.getOrNull()
    val process = Regex("""\[进程] seconds=(\d{1,9}) children=(\d{1,5}) exit=(-?\d{1,4})""")
    lines.firstNotNullOfOrNull(process::matchEntire)?.destructured?.let { (seconds, children, exit) ->
        put("seconds", seconds)
        put("children", children)
        put("exit", exit)
    }
    val probe = Regex("""\[PRoot] abi=([\w-]{1,20}) loader=(true|false) rootfs=(true|false) bootstrap=(true|false) probe=(-?\d{1,3})""")
    lines.firstNotNullOfOrNull(probe::matchEntire)?.destructured?.let { (abi, loader, rootfs, bootstrap, code) ->
        put("abi", abi)
        put("loader", loader)
        put("rootfs", rootfs)
        put("bootstrap", bootstrap)
        put("probe", code)
    }
    val heap = Regex("""\[heap] usedMb=(\d+) maxMb=(\d+) logChars=(\d+) lines=(\d+) webUi=(open|active|closed|paused) trim=(-?\d+)""")
    lines.firstNotNullOfOrNull(heap::matchEntire)?.destructured?.let { (used, max, chars, count, web, trim) ->
        put("heapMb", used)
        put("heapLimitMb", max)
        put("logChars", chars)
        put("logLines", count)
        put("webUi", web)
        put("trim", trim)
    }
    val sync = lines.indexOfLast { it.startsWith("[uv] sync version=") }
    if (sync >= 0) {
        version.find(lines[sync])?.let { put("uv", it.value) }
        val attempts = lines.drop(sync)
        attempts.lastOrNull { it.startsWith("[uv] source=") }?.substringAfter("=")?.let {
            val label = when (it) {
                "0" -> "tuna"
                "1" -> "aliyun"
                "2" -> "tencent"
                "3" -> "ustc"
                "4" -> "pypi"
                "5" -> "project"
                else -> "custom"
            }
            put("mirror", label)
        }
        put("retries", attempts.count { it.startsWith("[自动修复]") }.coerceAtMost(99).toString())
        if (attempts.any { "独立缓存重试" in it }) put("freshCache", "yes")
    }
    first(".venv/pyvenv.cfg", "version_info = ")?.let { version.find(it)?.let { v -> put("python", v.value) } }
    first(".git/HEAD", "ref: refs/heads/")?.takeIf { it == "dev" || it == "main" }?.let { put("branch", it) }
    runCatching {
        if (paths.maiBotPyproject.length() < 262144) QqAdapterFiles(paths).readMaiBotVersion() else null
    }.getOrNull()?.takeIf(version::matches)?.let { put("installedBot", it) }
    put("phase", when {
        !complete -> "setup"
        journal.pending -> runCatching { journal.read().method }.getOrDefault("resume")
        else -> "runtime"
    })
}
