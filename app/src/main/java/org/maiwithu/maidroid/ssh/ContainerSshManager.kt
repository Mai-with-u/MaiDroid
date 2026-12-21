package org.maiwithu.maidroid.ssh

import org.maiwithu.maidroid.terminal.useBoundedLines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import org.maiwithu.maidroid.runtime.countOwnChildProcesses
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.maiwithu.maidroid.diagnostics.Failure
import org.maiwithu.maidroid.diagnostics.FailureStep
import org.maiwithu.maidroid.diagnostics.backgroundScope
import org.maiwithu.maidroid.diagnostics.failureOf
import org.maiwithu.maidroid.runtime.ContainerCommandResult
import org.maiwithu.maidroid.runtime.ContainerCommandRunner
import org.maiwithu.maidroid.runtime.ContainerScript
import org.maiwithu.maidroid.runtime.MirrorManager
import org.maiwithu.maidroid.runtime.ProcessExitOutcome
import org.maiwithu.maidroid.runtime.RuntimeReadiness
import org.maiwithu.maidroid.runtime.killProot
import org.maiwithu.maidroid.settings.AppSettings
import org.maiwithu.maidroid.terminal.TerminalLog

/** 容器 sshd 的运行阶段。 */
internal enum class ContainerSshPhase {
    Idle,
    Starting,
    Running,
    Failed
}

/** 设置页“容器 SSH”一行展示的状态：是否开启、是否配置过、端口、运行阶段和失败原因。 */
internal data class ContainerSshState(
    val enabled: Boolean,
    val configured: Boolean,
    val port: Int,
    val phase: ContainerSshPhase,
    /** 启动失败时带错误码的原因。 */
    val failure: Failure?
) {
    val errorMessage: String? get() = failure?.message
    val isStarting: Boolean = phase == ContainerSshPhase.Starting
    val isRunning: Boolean = phase == ContainerSshPhase.Running
}

/**
 * 容器里的 sshd：按设置启停、保存端口和 root 密码，并把运行阶段暴露给设置页。
 * 启动顺序：检查容器 -> 配置 sshd（必要时 apt 安装）-> 清理残留 sshd -> 前台运行 sshd。
 */
internal class ContainerSshManager(
    private val settings: AppSettings,
    private val readiness: RuntimeReadiness,
    private val commandRunner: ContainerCommandRunner,
    private val mirrors: MirrorManager,
    private val onRecovery: (String) -> Unit
) {
    private companion object {
        const val STOP_JOIN_TIMEOUT_MS = 5_000L
    }

    private val scope = backgroundScope("容器 SSH", Dispatchers.Main.immediate)

    // 串行化启停、配置安装与残留清理阶段，避免用户启用后立即保存配置导致两轮 configure/cleanup 并发互杀。
    private val lifecycleMutex = Mutex()

    private var process: Process? = null
    private var monitorJob: Job? = null
    private var intentionallyStopped = false
    // 每次停止、重启或退出递增代数，让仍在跑 configure 的旧轮次感知取消后自动收手，不再起过期 sshd。
    private var configGeneration = 0L
    private val retry = SshRecovery()
    private val batteryPaused = MutableStateFlow(false)
    private var pendingRetry: Job? = null

    // 低电量时保留已经建立的会话，只暂停意外退出后的自动重启。
    fun setBatteryPaused(paused: Boolean) {
        batteryPaused.value = paused
    }

    private fun resetRecovery() {
        pendingRetry?.cancel()
        pendingRetry = null
        retry.reset()
    }

    // 安全退出开始后永久拦下启动请求；退出完成时整个应用进程都会结束，不需要复位。和上面几个字段一样只在主线程读写。
    private var shuttingDown = false

    private val _state = MutableStateFlow(readState(ContainerSshPhase.Idle))
    val state: StateFlow<ContainerSshState> = _state.asStateFlow()

    fun saveConfig(port: Int, rootPassword: String?) {
        val passwordToSave = rootPassword ?: settings.containerSshRootPassword
        settings.saveContainerSsh(port, passwordToSave)
        _state.update {
            readState(
                phase = when {
                    process?.isAlive == true -> ContainerSshPhase.Running
                    it.isStarting -> ContainerSshPhase.Starting
                    else -> ContainerSshPhase.Idle
                },
                failure = null
            )
        }
        if (settings.containerSshEnabled) {
            restart()
        }
    }

    fun setEnabled(enabled: Boolean) {
        settings.containerSshEnabled = enabled
        _state.update { readState(if (enabled) it.phase else ContainerSshPhase.Idle) }
        if (enabled) {
            resetRecovery()
            intentionallyStopped = false
            syncWithSettings()
        } else {
            stop()
        }
    }

    fun syncWithSettings() {
        if (settings.containerSshEnabled) {
            start()
        } else {
            stop()
        }
    }

    fun start() {
        if (shuttingDown || pendingRetry?.isActive == true) return
        val generation = configGeneration
        // 不在锁外改动 intentionallyStopped，确保紧接在 restart/stop 之后的 sync 启动按队列安全进入 startLocked。
        scope.launch {
            lifecycleMutex.withLock {
                if (!shuttingDown && settings.containerSshEnabled && generation == configGeneration) {
                    intentionallyStopped = false
                    startLocked()
                }
            }
        }
    }

    // 必须在 lifecycleMutex 内且主线程上下文调用；拉起 sshd 并把 waitFor 交给 monitorJob 后即释放锁，避免阻塞 stop/exit。
    private suspend fun startLocked() {
        if (shuttingDown || intentionallyStopped || !settings.containerSshEnabled ||
            process?.isAlive == true || monitorJob?.isActive == true
        ) {
            return
        }

        val port = settings.containerSshPort
        val password = settings.containerSshRootPassword
        if (!settings.containerSshConfigured || password.isBlank()) {
            fail(Failure(FailureStep.SshConfig, "还没有设置端口和 root 密码"))
            return
        }

        val startGen = configGeneration
        _state.update {
            readState(phase = ContainerSshPhase.Starting, failure = null)
        }

        val validationError = withContext(Dispatchers.IO) { readiness.containerProblem() }
        if (isAborted(startGen)) return
        if (validationError != null) {
            fail(Failure(FailureStep.SshSetup, validationError))
            return
        }

        TerminalLog.append("")
        TerminalLog.append("[ContainerSSH] configuring sshd on port $port")
        val aptMirrors = mirrors.resolveAptMirrors(allowSpeedTest = true)
        if (isAborted(startGen)) return
        val setupResult = runCommand(ContainerSshScripts.configure(port, password, aptMirrors))
        if (isAborted(startGen)) return
        if (!setupResult.success) {
            fail(failureOf(FailureStep.SshSetup, setupResult.summary(), setupResult.output))
            return
        }

        runCommand(ContainerSshScripts.cleanup())
        if (isAborted(startGen)) return

        TerminalLog.append("[ContainerSSH] starting sshd on port $port")
        val currentProcess = try {
            withContext(Dispatchers.IO) { commandRunner.start(ContainerSshScripts.launch(port)) }
        } catch (e: Exception) {
            if (!isAborted(startGen)) {
                fail(failureOf(FailureStep.SshStart, e.message.orEmpty().ifBlank { "sshd 没能启动" }))
            }
            return
        }
        if (isAborted(startGen)) {
            withContext(Dispatchers.IO) { currentProcess.killProot() }
            return
        }

        process = currentProcess
        _state.update {
            readState(phase = ContainerSshPhase.Running, failure = null)
        }
        monitorJob = scope.launch(Dispatchers.IO) { monitorProcess(currentProcess, startGen) }
        if (retry.recovering) scope.launch {
            // 进程刚创建时可能立即退出。存活一段时间后才计自愈。
            delay(30_000)
            if (process === currentProcess && currentProcess.isAlive && !isAborted(startGen) &&
                retry.confirmRunning()) onRecovery("ssh")
        }
    }

    private fun isAborted(startGen: Long): Boolean =
        shuttingDown || intentionallyStopped || !settings.containerSshEnabled || startGen != configGeneration

    // 在 IO 线程阻塞读取 sshd 输出与退出码，切回主线程时仅在仍持有同一进程引用时更新状态，防止旧轮次退出覆盖新态。
    private suspend fun monitorProcess(currentProcess: Process, startGen: Long) {
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            currentProcess.inputStream.bufferedReader().useBoundedLines { lines ->
                lines.forEach { rawLine ->
                    val line = rawLine.trimEnd('\r')
                    if (line.isNotBlank()) {
                        TerminalLog.append("[ContainerSSH] $line")
                    }
                }
            }
            val exitCode = currentProcess.waitFor()
            val uptime = android.os.SystemClock.elapsedRealtime() - started
            val children = runCatching { countOwnChildProcesses() }.getOrDefault(-1)
            val facts = "[进程] seconds=${uptime / 1000} children=$children exit=$exitCode"
            TerminalLog.append("[ContainerSSH] sshd exited with code: $exitCode $facts")
            withContext(Dispatchers.Main.immediate) {
                if (process !== currentProcess) return@withContext
                process = null
                monitorJob = null
                if (isAborted(startGen)) {
                    _state.update { readState(ContainerSshPhase.Idle, failure = null) }
                    return@withContext
                }
                val wait = retry.waitMs(exitCode, uptime)
                if (wait != null) {
                    _state.update { readState(ContainerSshPhase.Starting, failure = null) }
                    TerminalLog.append("[ContainerSSH] sshd 被终止，${wait / 1000} 秒后重试，低电量时等待恢复")
                    pendingRetry = scope.launch {
                        delay(wait)
                        batteryPaused.first { !it }
                        lifecycleMutex.withLock {
                            pendingRetry = null
                            if (!isAborted(startGen) && process == null) startLocked()
                        }
                    }
                } else {
                    fail(Failure(FailureStep.SshStart, "sshd 意外退出，退出码 $exitCode", evidence = listOf(facts)))
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            withContext(Dispatchers.Main.immediate) {
                if (process !== currentProcess) return@withContext
                process = null
                monitorJob = null
                if (!intentionallyStopped && !shuttingDown) {
                    fail(failureOf(FailureStep.SshStart, e.message.orEmpty().ifBlank { "sshd 没能启动" }))
                }
            }
        }
    }

    fun stop() {
        intentionallyStopped = true
        configGeneration++
        resetRecovery()
        scope.launch {
            lifecycleMutex.withLock {
                stopLocked()
                _state.update { readState(ContainerSshPhase.Idle, failure = null) }
            }
        }
    }

    /**
     * 安全退出：拦下之后的启动 -> 停掉 sshd 并清理残留，挂起到停完。
     * sshd 没有要保存的数据，照常结束即可；SSH 开关的设置不动，下次打开 MaiDroid 照旧按设置启动。
     */
    suspend fun stopForExit(): ProcessExitOutcome = withContext(Dispatchers.Main.immediate) {
        shuttingDown = true
        intentionallyStopped = true
        configGeneration++
        resetRecovery()
        lifecycleMutex.withLock {
            val wasRunning = process?.isAlive == true || monitorJob?.isActive == true
            stopLocked()
            _state.update { readState(ContainerSshPhase.Idle, failure = null) }
            if (wasRunning) ProcessExitOutcome.Exited else ProcessExitOutcome.NotRunning
        }
    }

    private fun restart() {
        if (shuttingDown) return
        intentionallyStopped = true
        configGeneration++
        resetRecovery()
        scope.launch {
            lifecycleMutex.withLock {
                stopLocked()
                if (!shuttingDown && settings.containerSshEnabled) {
                    intentionallyStopped = false
                    startLocked()
                } else {
                    _state.update { readState(ContainerSshPhase.Idle, failure = null) }
                }
            }
        }
    }

    // 在 lifecycleMutex 内执行：先摘除引用并强杀旧 proot 与残留 sshd，再等待读日志监控协程收尾。
    private suspend fun stopLocked() {
        val currentProcess = process
        process = null
        val runningMonitor = monitorJob
        monitorJob = null
        withContext(Dispatchers.IO) {
            currentProcess?.killProot()
            runCommand(ContainerSshScripts.cleanup())
        }
        withTimeoutOrNull(STOP_JOIN_TIMEOUT_MS) { runningMonitor?.join() }
    }

    // sshd 配置与清理命令的输出统一加 [ContainerSSH] 前缀写进终端日志。
    private suspend fun runCommand(script: ContainerScript): ContainerCommandResult =
        commandRunner.run(script) { line ->
            if (line.isNotBlank()) {
                TerminalLog.append("[ContainerSSH] $line")
            }
        }

    private fun fail(failure: Failure) {
        resetRecovery()
        TerminalLog.append("[ContainerSSH] failed: ${failure.message}")
        TerminalLog.appendFailure(failure)
        _state.update {
            readState(
                phase = ContainerSshPhase.Failed,
                failure = failure
            )
        }
    }

    private fun readState(
        phase: ContainerSshPhase,
        failure: Failure? = null
    ): ContainerSshState =
        ContainerSshState(
            enabled = settings.containerSshEnabled,
            configured = settings.containerSshConfigured,
            port = settings.containerSshPort,
            phase = phase,
            failure = failure
        )
}

// 重试预算与恢复确认分开，避免反复存活几十秒的进程不停重启。
internal class SshRecovery {
    private var attempts = 0
    var recovering = false
        private set

    fun reset() {
        attempts = 0
        recovering = false
    }

    fun waitMs(exitCode: Int, uptimeMs: Long): Long? {
        if (exitCode != 137) return null
        if (uptimeMs >= 600_000) reset()
        if (attempts >= 2) return null
        recovering = true
        return if (attempts++ == 0) 5_000L else 30_000L
    }

    fun confirmRunning(): Boolean = recovering.also { recovering = false }
}
