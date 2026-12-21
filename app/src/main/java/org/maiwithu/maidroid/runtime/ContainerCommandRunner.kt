package org.maiwithu.maidroid.runtime

import org.maiwithu.maidroid.terminal.useBoundedLines
import org.maiwithu.maidroid.diagnostics.commandEvidence
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** proot 容器内一次性命令的执行结果。 */
internal data class ContainerCommandResult(
    val exitCode: Int,
    val output: String
) {
    val success: Boolean get() = exitCode == 0

    /** 失败提示取最后一行非空输出：容器脚本通常在退出前才打印真正的失败原因。 */
    fun summary(): String =
        output.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.isNotEmpty() }
            ?: "命令退出码: $exitCode"
}

/**
 * 在 proot 容器里执行 ContainerScript 的唯一入口。
 *
 * 所有容器命令都以 rootfs 为工作目录、合并 stderr 并注入 proot 环境变量；
 * 调用方需要的额外环境变量（例如启动 MaiBot 时的协议 hash）通过 extraEnvironment 传入。
 */
internal class ContainerCommandRunner(
    private val paths: RuntimePaths,
    private val onRecovery: (String) -> Unit = {},
    mountExternalStorage: () -> Boolean = { true }
) {
    // apt 的列表、锁和 dpkg 状态由所有安装入口共享；一次只执行一份含安装函数的脚本。
    private val packageInstall = Mutex()
    private val uvInstall = Mutex()
    private val proot = ProotCommand(paths, mountExternalStorage)

    /** 脚本在宿主机上实际执行的 proot 命令行，供安装页和终端日志展示。 */
    fun commandLine(script: ContainerScript): List<String> = proot.commandLine(script)

    /** 交互式 PTY 终端拉起容器 Shell 的完整 proot 命令行（首项为 proot 可执行路径）。 */
    fun interactiveShellCommandLine(workingDirectory: String = InContainerPaths.MAIBOT_DIR): List<String> =
        proot.interactiveShellCommandLine(workingDirectory)

    /** 交互式 PTY 终端启动所需的宿主侧环境变量数组。 */
    fun interactiveShellEnvironment(): Array<String> = proot.interactiveShellEnvironment()

    // 常规 true 探针失败时，用相同加载器执行独立的 /bin/true，排除额外挂载和 shell。
    suspend fun probeLoader(): Int = withContext(Dispatchers.IO) {
        runCatching {
            val process = ProcessBuilder(paths.prootExecutable.absolutePath, "-r", paths.rootfsDir.absolutePath,
                "-w", "/", "/bin/true").apply {
                environment().putAll(proot.environment())
                redirectErrorStream(true)
            }.start()
            try {
                if (process.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)) process.exitValue() else -2
            } finally {
                if (process.isAlive) process.destroyForcibly()
                process.inputStream.close()
                process.outputStream.close()
            }
        }.getOrDefault(-1)
    }

    /** 立即把容器时区同步成手机当前时区（手机改时区时调用），返回容器现在用的时区名，没同步成返回 null。 */
    fun syncTimeZone(): String? = proot.syncTimeZone()

    /** 启动长驻的容器脚本（MaiBot、sshd、NapCat），输出读取和生命周期由调用方负责。 */
    fun start(script: ContainerScript, extraEnvironment: Map<String, String> = emptyMap()): Process {
        val processBuilder = ProcessBuilder(commandLine(script))
            .directory(paths.rootfsDir)
            .redirectErrorStream(true)
        processBuilder.environment().putAll(proot.environment())
        processBuilder.environment().putAll(extraEnvironment)
        return processBuilder.start()
    }

    /**
     * 执行一次性脚本：逐行回调输出 -> 等待退出 -> 返回有上限的输出。
     * 进程起不来时不抛异常，而是把原因当作一行输出回调出去并以退出码 -1 返回，
     * 这样调用方只需要处理一种失败形态。
     */
    suspend fun run(
        script: ContainerScript,
        extraEnvironment: Map<String, String> = emptyMap(),
        onLine: (String) -> Unit = {}
    ): ContainerCommandResult = if (script.installsUv) {
        uvInstall.withLock { execute(script, extraEnvironment, onLine) }
    } else if ("maidroid_apt_install()" in script.body || "dpkg --configure" in script.body) {
        packageInstall.withLock { execute(script, extraEnvironment, onLine) }
    } else {
        execute(script, extraEnvironment, onLine)
    }

    private suspend fun execute(
        script: ContainerScript,
        extraEnvironment: Map<String, String>,
        onLine: (String) -> Unit
    ): ContainerCommandResult = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        val process = try {
            start(script, extraEnvironment)
        } catch (e: Exception) {
            val message = e.message.orEmpty().ifBlank { e.javaClass.simpleName }
            onLine(message)
            return@withContext ContainerCommandResult(exitCode = -1, output = message)
        }

        try {
            val output = StringBuilder()
            process.inputStream.bufferedReader().useBoundedLines { lines ->
                lines.forEach { rawLine ->
                    val line = rawLine.trimEnd('\r')
                    // 只留诊断所需的尾部，防止安装命令持续输出撑满堆。
                    if (output.length > 1024 * 1024) {
                        val cut = output.indexOf("\n", output.length - 512 * 1024) + 1
                        if (cut > 0) {
                            val evidence = commandEvidence(output.substring(0, cut)).joinToString("\n")
                            output.replace(0, cut, "$evidence\n")
                        }
                    }
                    output.appendLine(line)
                    onLine(line)
                }
            }
            val exit = process.waitFor()
            if (exit == 0 && output.contains("[自动修复] 系统安装程序中断")) onRecovery("apt")
            if (exit != 0 && (exit == 137 || output.contains("Killed") || output.contains("exit status 137"))) {
                val elapsed = (System.nanoTime() - started) / 1_000_000_000L
                val children = runCatching { countOwnChildProcesses() }.getOrDefault(-1)
                val facts = "[进程] seconds=$elapsed children=$children exit=$exit"
                onLine(facts)
                // 放在末条用户摘要之前，避免改变安装页的失败提示。
                output.insert(0, "$facts\n")
                if (exit == 137) output.appendLine("命令退出码: 137")
            }
            ContainerCommandResult(exit, output.toString())
        } catch (e: Exception) {
            val message = e.message.orEmpty().ifBlank { e.javaClass.simpleName }
            onLine(message)
            ContainerCommandResult(exitCode = -1, output = message)
        } finally {
            // 读取中途出错时进程可能仍在跑，直接结束它，避免残留的 proot 进程占住容器。
            if (process.isAlive) {
                process.destroy()
            }
        }
    }
}
