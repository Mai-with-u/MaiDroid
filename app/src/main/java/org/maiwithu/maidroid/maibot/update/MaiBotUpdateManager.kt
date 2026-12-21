package org.maiwithu.maidroid.maibot.update

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.maiwithu.maidroid.diagnostics.Failure
import org.maiwithu.maidroid.diagnostics.FailureCause
import org.maiwithu.maidroid.diagnostics.FailureStep
import org.maiwithu.maidroid.diagnostics.backgroundScope
import org.maiwithu.maidroid.diagnostics.failureOf
import org.maiwithu.maidroid.maibot.MaiBotDependencyStep
import org.maiwithu.maidroid.maibot.MaiBotProcessSupervisor
import org.maiwithu.maidroid.runtime.ContainerCommandResult
import org.maiwithu.maidroid.runtime.ContainerCommandRunner
import org.maiwithu.maidroid.runtime.ContainerScript
import org.maiwithu.maidroid.runtime.MirrorManager
import org.maiwithu.maidroid.runtime.NetworkStatus
import org.maiwithu.maidroid.runtime.RuntimePaths
import org.maiwithu.maidroid.runtime.RuntimeReadiness
import org.maiwithu.maidroid.runtime.StorageSpace
import org.maiwithu.maidroid.runtime.flushFileSystems
import org.maiwithu.maidroid.service.MaiBotRuntimeService
import org.maiwithu.maidroid.terminal.TerminalLog
import org.maiwithu.maidroid.runtime.NetworkMonitor
import kotlinx.coroutines.flow.first

/** 在线更新弹窗所处的阶段：空闲 -> 检查中 -> 已是最新 / 有新版本 -> 更新中 -> 已更新，任一步出错进入失败。 */
internal enum class MaiBotUpdatePhase {
    Idle,
    Checking,
    UpToDate,
    Available,
    Updating,
    Updated,
    Failed
}

/** 失败发生在哪一步，决定弹窗里“重试”该重新检查、重新更新还是重新切换版本通道。 */
internal enum class MaiBotUpdateAction {
    Check,
    Apply,
    Restore,
    Repair,
    Switch
}

/**
 * 在线更新的界面状态：当前与上游版本、用户改过的源码文件数、进行中的步骤说明和失败原因（带错误码）。
 * switchTarget 是最近一次切换版本通道的目标：切换中、切换失败（重试时切回同一个通道）、刚切换完时有值，
 * 之后再检查或更新就清空，弹窗据此把“更新”的文案换成“切换”。
 */
internal data class MaiBotUpdateState(
    val phase: MaiBotUpdatePhase = MaiBotUpdatePhase.Idle,
    val branch: String? = null,
    val installed: MaiBotRevision? = null,
    val latest: MaiBotRevision? = null,
    val localChangeCount: Int = 0,
    val progressText: String? = null,
    val failure: Failure? = null,
    val failedAction: MaiBotUpdateAction? = null,
    val switchTarget: MaiBotChannel? = null
) {
    /** 失败说明，界面上的文案直接用它。 */
    val errorMessage: String? get() = failure?.message

    val isBusy: Boolean
        get() = phase == MaiBotUpdatePhase.Checking || phase == MaiBotUpdatePhase.Updating

    /** 当前所在的版本通道；还没读到分支或在别的分支上时为 null。 */
    val channel: MaiBotChannel?
        get() = MaiBotChannel.ofBranch(branch)
}

/**
 * 这次打开主界面要不要先自动升级 MaiBot：MaiDroid 刚更新过（上次打开时的版本号比现在小）、
 * OOBE 早已完成（新装的走 OOBE，装的就是最新版）、用户没在设置页打开“关闭 MaiBot 自动更新”。
 */
internal fun shouldAutoUpdateMaiBot(
    setupComplete: Boolean,
    lastLaunchedVersionCode: Int,
    currentVersionCode: Int,
    autoUpdateDisabled: Boolean
): Boolean = setupComplete && !autoUpdateDisabled && lastLaunchedVersionCode < currentVersionCode

// MaiDroid 更新后自动升级 MaiBot 的结果：没做成（不算失败，照常启动）、已是最新、升级完成、升级到一半失败。
private sealed interface AutoUpdateOutcome {
    data class Skipped(val reason: String) : AutoUpdateOutcome
    data object UpToDate : AutoUpdateOutcome
    data object Updated : AutoUpdateOutcome
    data class Failed(val failure: Failure) : AutoUpdateOutcome
}

/**
 * MaiBot 在线更新：检查上游 -> 停止麦麦 -> 切换源码 -> 同步依赖 -> 重启麦麦。
 * 切换版本通道（正式版 main / 测试版 dev）也走这一套，只是拉取的是目标分支，见 [switchChannel]。
 *
 * 进程级单例，切到后台或关掉设置页后更新照常进行，回到设置页能看到最新进度。
 * 每次打开应用进入主页时主界面会调 [checkOnLaunch] 自动查一次，查到新版本就弹窗提醒；
 * MaiDroid 更新后的第一次启动改调 [updateAfterAppUpgrade]，在唤醒页上直接升级。
 * 所有命令输出都会写进终端日志，失败时可以在终端里看完整过程。
 */
internal class MaiBotUpdateManager(
    private val appContext: Context,
    private val paths: RuntimePaths,
    private val readiness: RuntimeReadiness,
    private val commandRunner: ContainerCommandRunner,
    private val maiBotProcess: MaiBotProcessSupervisor,
    private val mirrors: MirrorManager,
    private val network: NetworkMonitor,
    private val onRecovery: (String) -> Unit = {}
) {
    companion object {
        // 写进终端输出（TerminalLog）的行首前缀，不是 logcat 标签。
        private const val LOG_PREFIX = "[MaiBot 更新]"
    }

    private val scope = backgroundScope("MaiBot 在线更新", Dispatchers.Main.immediate)
    private var job: Job? = null

    private val journal = UpdateJournal(paths.rootfsDir)
    private var reconnect: Job? = null
    private var revisionJob: Job? = null

    private val _state = MutableStateFlow(MaiBotUpdateState())
    val state: StateFlow<MaiBotUpdateState> = _state.asStateFlow()

    /**
     * 上次在线更新、切换通道或自动升级做到一半被打断了（应用闪退、被系统结束、断电）：源码可能只切了一半、依赖可能没装完。
     * 主界面打开时据此先调 updateAfterAppUpgrade 把它做完，再拉起麦麦。
     */
    fun hasInterruptedUpdate(): Boolean = journal.pending

    private val _launchPrompt = MutableStateFlow(false)

    /** 启动时的自动检查查到了上游新版本、用户还没关掉提醒：主界面据此在主页上弹出更新弹窗。 */
    val launchPrompt: StateFlow<Boolean> = _launchPrompt.asStateFlow()

    // 正在进行的这次检查是不是启动时的自动检查：是的话查到新版本要弹窗提醒，查失败了不打扰用户。
    // 用户在设置页打开 MaiBot 更新弹窗后改回 false，结果直接显示在那个弹窗里。
    private var checkingOnLaunch = false

    /**
     * 设置页打开时读一次当前安装的版本，只读本地仓库，不联网也不打断麦麦。
     * 与检查、更新互不阻塞；若检查或更新已经先写入了版本信息，以它们的结果为准。
     */
    fun loadInstalledRevision() {
        if (revisionJob?.isActive == true || _state.value.installed != null) return
        revisionJob = scope.launch {
            if (validationError() != null) return@launch
            val result = runCommand(MaiBotUpdateScripts.installedRevision(), logOutput = false)
            val report = parseMaiBotUpdateReport(result.output)
            if (!result.success || report.installed == null) return@launch
            _state.update {
                if (it.installed != null) {
                    it
                } else {
                    it.copy(
                        branch = report.branch,
                        installed = report.installed,
                        localChangeCount = report.localChangeCount ?: it.localChangeCount
                    )
                }
            }
        }
    }

    /** 检查更新：经 GitHub 镜像拉取上游最新提交并与当前版本比较，不改动工作区，麦麦照常运行。 */
    fun checkForUpdate() {
        if (!resumeIfPending()) startCheck(onLaunch = false)
    }

    /**
     * 打开应用进入主页时自动检查一次：和手动检查走同一套流程（只拉取上游提交，不动工作区，麦麦照常启动运行），
     * 查到新版本时置位 [launchPrompt]，主页弹窗提醒用户更新；已是最新、拉取失败都不提示。
     * 正在更新时跳过，不打断。
     */
    fun checkOnLaunch() = startCheck(onLaunch = true)

    /** 不再弹启动提醒：用户关掉了提醒弹窗，或者自己在设置页打开了 MaiBot 更新弹窗（结果改在那里显示）。 */
    fun dismissLaunchPrompt() {
        checkingOnLaunch = false
        _launchPrompt.value = false
    }

    private fun startCheck(onLaunch: Boolean) {
        if (job?.isActive == true) return
        checkingOnLaunch = onLaunch
        job = scope.launch {
            beginAction(MaiBotUpdatePhase.Checking, "正在通过 GitHub 镜像获取上游版本...")
            validationError()?.let { error ->
                failCheck(Failure(FailureStep.UpdatePrecheck, error))
                return@launch
            }
            // 没连网时直接说，不用等各条 GitHub 线路都超时；启动时的自动检查照旧只记日志
            NetworkStatus.read(appContext).offlineFailure(FailureStep.UpdateFetch)?.let { failure ->
                failCheck(failure)
                return@launch
            }

            TerminalLog.append("")
            TerminalLog.append("$LOG_PREFIX 检查上游版本")
            val gitHubMirrors = mirrors.resolveGitHubMirrors(allowSpeedTest = true)
            val script = MaiBotUpdateScripts.fetchLatest(gitHubMirrors = gitHubMirrors)
            var result = runCommand(script)
            // 仅重跑获取提交的只读检查，不重复执行检出或依赖变更。
            val killed = !result.success && (result.exitCode == 137 || result.output.lineSequence().any { it.trim() == "Killed" })
            if (killed && network.connected.value) {
                kotlinx.coroutines.delay(3_000)
                if (network.connected.value) result = runCommand(script)
            }
            val report = parseMaiBotUpdateReport(result.output)
            applyReport(report)
            if (!result.success || report.installed == null || report.latest == null) {
                failCheck(failureOf(FailureStep.UpdateFetch, "获取上游版本失败：${result.summary()}", result.output))
                return@launch
            }
            if (killed) onRecovery("git")
            // 上游有新提交、但它支持的数据库版本比麦麦现在的库旧（dev 回退提交时会这样）：不提供更新，说明原因
            if (report.hasUpdate) {
                maiBotDatabaseDowngradeMessage(report, target = null)?.let { message ->
                    failCheck(Failure(FailureStep.UpdateFetch, message, FailureCause.DatabaseDowngrade))
                    return@launch
                }
            }

            val phase = if (report.hasUpdate) {
                MaiBotUpdatePhase.Available
            } else {
                MaiBotUpdatePhase.UpToDate
            }
            TerminalLog.append(
                if (report.hasUpdate) {
                    "$LOG_PREFIX 发现新版本 ${report.latest.shortCommit}，当前 ${report.installed.shortCommit}"
                } else {
                    "$LOG_PREFIX 已是最新版本 ${report.installed.shortCommit}"
                }
            )
            _state.update {
                it.copy(phase = phase, progressText = null, failure = null, failedAction = null)
            }
            // 启动检查查到新版本：主页弹窗提醒，用户点“更新并重启”就地更新
            if (report.hasUpdate && checkingOnLaunch) {
                TerminalLog.append("$LOG_PREFIX 弹窗提醒更新")
                _launchPrompt.value = true
            }
        }
    }

    // 检查这一步失败：用户自己点的检查照常报错；启动时的自动检查只记日志（含错误码）、退回空闲，不在设置页挂一条没人问过的失败。
    private fun failCheck(failure: Failure) {
        if (!checkingOnLaunch) {
            fail(MaiBotUpdateAction.Check, failure)
            return
        }
        TerminalLog.append("$LOG_PREFIX 启动时检查更新没有成功：${failure.message}")
        TerminalLog.appendFailure(failure)
        _state.update { it.copy(phase = MaiBotUpdatePhase.Idle, progressText = null) }
    }

    private suspend fun <T> switchExclusively(block: suspend () -> T): T =
        paths.maiBotFilesMutex.withLock { maiBotProcess.runWhileStopped(block) }

    fun applyUpdate() = startUpdate(MaiBotUpdateAction.Apply)
    fun switchChannel(channel: MaiBotChannel) = startUpdate(MaiBotUpdateAction.Switch, channel)
    fun restoreOfficial(channel: MaiBotChannel) = startUpdate(MaiBotUpdateAction.Restore, channel)
    fun retryRepair() = startUpdate(MaiBotUpdateAction.Repair)

    suspend fun repairIfNeeded(): Boolean {
        if (job?.isActive == true || hasInterruptedUpdate()) return false
        val missing = withContext(Dispatchers.IO) {
            readiness.isMaiBotSourceReady() && !readiness.isMaiBotDependencyReady()
        }
        if (!missing || job?.isActive == true || hasInterruptedUpdate()) return false
        retryRepair()
        job?.join()
        return true
    }

    // 服务可先于界面启动。只有磁盘上确实有未完成的步骤时才执行续装。
    fun resumeIfPending(): Boolean {
        if (!hasInterruptedUpdate()) return false
        applyUpdate()
        return true
    }

    private fun startUpdate(action: MaiBotUpdateAction, channel: MaiBotChannel? = null) {
        if (job?.isActive == true) return
        job = scope.launch {
            beginAction(MaiBotUpdatePhase.Updating, "正在检查安装状态...", channel)
            val failure = try {
                when {
                    action == MaiBotUpdateAction.Restore -> fetchAndApply(requireNotNull(channel), restore = true)
                    hasInterruptedUpdate() -> resumePending()
                    action == MaiBotUpdateAction.Repair ->
                        runUpdate(PendingUpdate(null, stage = UpdateStage.Repair, method = "repair"))
                    else -> fetchAndApply(channel, restore = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Failure(FailureStep.UpdateReset, "更新中断：${e.message ?: e.javaClass.simpleName}")
            }
            if (failure == null) {
                _state.update { it.copy(phase = MaiBotUpdatePhase.Updated, progressText = null, failure = null) }
            } else {
                fail(action, failure)
                if (action == MaiBotUpdateAction.Repair || hasInterruptedUpdate()) _launchPrompt.value = true
            }
        }
    }

    private suspend fun fetchAndApply(channel: MaiBotChannel?, restore: Boolean): Failure? {
        val problem = if (restore) withContext(Dispatchers.IO) { readiness.containerProblem() } else validationError()
        if (problem != null) return Failure(FailureStep.UpdatePrecheck, problem)
        (NetworkStatus.read(appContext).offlineFailure(FailureStep.UpdateFetch) ?: updateSpaceShortage())?.let { return it }
        val replaceGit = restore && !runCommand(MaiBotUpdateScripts.checkRepository(), false).success
        val sources = mirrors.resolveGitHubMirrors()
        showProgress(MaiBotUpdatePhase.Updating, if (replaceGit) "正在恢复官方 Git 仓库..." else "正在拉取上游提交...")
        val script = if (replaceGit) MaiBotUpdateScripts.prepareRepository(requireNotNull(channel), sources)
            else MaiBotUpdateScripts.fetchLatest(channel?.branch, sources)
        val result = runCommand(script)
        val report = parseMaiBotUpdateReport(result.output)
        if (!result.success || report.latest == null || (!replaceGit && report.installed == null)) {
            return failureOf(FailureStep.UpdateFetch, "获取源码失败：${result.summary()}", result.output)
        }
        return applyFetched(report, channel, restore, replaceGit)
    }

    private suspend fun applyFetched(
        report: MaiBotUpdateReport,
        channel: MaiBotChannel? = null,
        restore: Boolean = false,
        replaceGit: Boolean = false
    ): Failure? {
        maiBotDatabaseDowngradeMessage(report, channel)?.let {
            return Failure(FailureStep.UpdateReset, it, FailureCause.DatabaseDowngrade)
        }
        val target = channel ?: MaiBotChannel.ofBranch(report.branch)
            ?: return Failure(FailureStep.UpdatePrecheck, "无法识别官方通道，请选择恢复官方安装")
        val previous = MaiBotChannel.ofBranch(report.currentBranch)?.let {
            GitRevision(it, requireNotNull(report.installed).commit)
        }
        return runUpdate(PendingUpdate(
            GitRevision(target, requireNotNull(report.latest).commit), previous,
            if (replaceGit) UpdateStage.RestoreGit else UpdateStage.Checkout,
            if (restore) "restore" else "update"
        ))
    }

    private suspend fun resumePending(): Failure? {
        val plan = withContext(Dispatchers.IO) { journal.read() }
        if (plan.stage == UpdateStage.Sync) {
            // SSH 可能在中断期间改了 HEAD。不能用不同版本的源码完成本轮同步。
            val revision = runCommand(MaiBotUpdateScripts.installedRevision(), false)
            val current = parseMaiBotUpdateReport(revision.output)
            if (!revision.success || current.installed?.commit != plan.target?.commit ||
                current.currentBranch != plan.target?.channel?.branch) {
                return Failure(FailureStep.UpdateReset, "续装期间仓库已变化，请在设置中恢复官方安装")
            }
            applyReport(current)
        }
        return runUpdate(plan, resuming = true)
    }

    private suspend fun runUpdate(plan: PendingUpdate, resuming: Boolean = false): Failure? {
        // 拉取失败时不运行 uv。切换前确认工具可用，只有 uv sync 必须在停机后执行。
        val sources = mirrors.resolveGitHubMirrors(allowSpeedTest = false)
        for (step in listOf(MaiBotDependencyStep.Uv, MaiBotDependencyStep.Python)) {
            showProgress(MaiBotUpdatePhase.Updating, step.progressText)
            val result = runCommand(step.script(sources))
            if (!result.success) return step.failure(result)
        }
        val indexes = mirrors.resolvePyPiMirrors(allowSpeedTest = !resuming)
        val packages = MaiBotDependencyStep.Packages
        if (!resuming && plan.target != null) {
            val check = runCommand(MaiBotUpdateScripts.preflight(plan))
            maiBotDatabaseDowngradeMessage(parseMaiBotUpdateReport(check.output), plan.target.channel)?.let {
                return Failure(FailureStep.UpdateReset, it, FailureCause.DatabaseDowngrade)
            }
            if (!check.success) return failureOf(FailureStep.UpdatePrecheck, check.summary(), check.output)
        }
        if (!resuming) withContext(Dispatchers.IO) { check(flushFileSystems()) { "拉取的提交尚未落盘" } }
        showProgress(MaiBotUpdatePhase.Updating, "正在停止麦麦...")
        try {
            return switchExclusively {
                withContext(Dispatchers.IO) {
                    journal.execute(plan, checkout = { pending ->
                        val message = if (pending.method == "rollback") "依赖安装失败，正在恢复上一个提交..."
                            else "正在切换到 ${pending.target?.commit?.take(7)}..."
                        showProgress(MaiBotUpdatePhase.Updating, message)
                        TerminalLog.append("$LOG_PREFIX $message")
                        val result = runCommand(MaiBotUpdateScripts.checkout(pending))
                        val report = parseMaiBotUpdateReport(result.output)
                        if (result.success && report.installed?.commit == pending.target?.commit) {
                            applyReport(report)
                            null
                        } else failureOf(FailureStep.UpdateReset, "检出失败：${result.summary()}", result.output)
                    }, sync = {
                        showProgress(MaiBotUpdatePhase.Updating, packages.progressText)
                        val result = runCommand(packages.script(sources, indexes))
                        when {
                            !result.success -> packages.failure(result)
                            !readiness.isMaiBotDependencyReady() -> Failure(FailureStep.VenvCheck, "虚拟环境未就绪，请重新同步")
                            else -> {
                                if (plan.method == "restore") {
                                    val cleanup = runCommand(MaiBotUpdateScripts.cleanupRepository())
                                    if (!cleanup.success) TerminalLog.append("$LOG_PREFIX Git 临时目录清理失败：${cleanup.summary()}")
                                }
                                null
                            }
                        }
                    }, completed = { method ->
                        _state.update { it.copy(latest = if (method == "rollback") null else it.installed) }
                        scope.launch { onRecovery(method) }
                    })
                }
            }
        } finally {
            if (!hasInterruptedUpdate()) restartMaiBot()
        }
    }

    /**
     * MaiDroid 更新后第一次启动时自动升级 MaiBot，唤醒页上显示进度；挂起到整个过程结束
     * （过程本身在更新管理器自己的作用域里跑，界面关掉也会做完）。
     * 检查期间允许旧环境继续运行，仅在实际切换或续装时停机。
     * 拉取上游 -> 有新版本或源码被改过就还原改动、切到上游、重装依赖 -> 放开并拉起麦麦。
     * 已是最新就直接拉起；拉取失败不打扰，照常拉起现在的版本，之后的启动检查和设置页里都还能更新；
     * 更新失败时弹出 MaiBot 更新弹窗说明原因，可以重试。
     * 上次更新做到一半被打断了（hasInterruptedUpdate）时不联网检查，而是照着记录把那次更新做完（resumePending）。
     */
    suspend fun updateAfterAppUpgrade() {
        if (job?.isActive == true) return
        checkingOnLaunch = false
        val resuming = hasInterruptedUpdate()
        val updateJob = scope.launch {
            if (resuming) {
                beginAction(MaiBotUpdatePhase.Updating, "上次更新 MaiBot 时被打断了，正在接着做完...")
                TerminalLog.append("")
                TerminalLog.append("$LOG_PREFIX 上次更新做到一半被打断了，启动麦麦前先把它做完")
            } else {
                beginAction(MaiBotUpdatePhase.Checking, "MaiDroid 已更新，正在检查 MaiBot 新版本...")
                TerminalLog.append("")
                TerminalLog.append("$LOG_PREFIX MaiDroid 已更新，后台检查 MaiBot 上游版本")
            }
            // 只有上次更新未完成时才需要在启动前进入维护。
            val outcome = try {
                if (resuming) {
                    resumePending()?.let { AutoUpdateOutcome.Failed(it) } ?: AutoUpdateOutcome.Updated
                } else checkAndAutoUpdate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AutoUpdateOutcome.Failed(
                    Failure(FailureStep.UpdateReset, "更新时出了意外错误：${e.message ?: e.javaClass.simpleName}")
                )
            }

            when (outcome) {
                is AutoUpdateOutcome.Skipped -> {
                    TerminalLog.append("$LOG_PREFIX 这次没有自动升级（${outcome.reason}），照常启动现在的版本")
                    _state.update { it.copy(phase = MaiBotUpdatePhase.Idle, progressText = null) }
                }
                AutoUpdateOutcome.UpToDate -> {
                    TerminalLog.append("$LOG_PREFIX 已是最新版本 ${_state.value.installed?.shortCommit.orEmpty()}")
                    _state.update {
                        it.copy(phase = MaiBotUpdatePhase.UpToDate, progressText = null, failure = null)
                    }
                }
                AutoUpdateOutcome.Updated -> {
                    TerminalLog.append("$LOG_PREFIX 自动升级完成：${_state.value.installed?.shortCommit.orEmpty()}")
                    _state.update {
                        it.copy(
                            phase = MaiBotUpdatePhase.Updated,
                            progressText = null,
                            failure = null,
                            failedAction = null
                        )
                    }
                }
                // 升级到一半失败：弹出 MaiBot 更新弹窗，说明原因并给“重试更新”
                is AutoUpdateOutcome.Failed -> {
                    fail(MaiBotUpdateAction.Apply, outcome.failure)
                    _launchPrompt.value = true
                }
            }
        }
        job = updateJob
        updateJob.join()
    }

    // 后台检查，确认需要更新后才进入维护：检查 -> （需要时）还原并切到上游、重装依赖。拉取失败、已是最新且没改过源码时不动源码。
    private suspend fun checkAndAutoUpdate(): AutoUpdateOutcome {
        validationError()?.let { return AutoUpdateOutcome.Skipped(it) }
        (NetworkStatus.read(appContext).offlineFailure(FailureStep.UpdateFetch) ?: updateSpaceShortage())?.let {
            return AutoUpdateOutcome.Skipped(it.message)
        }
        val gitHubMirrors = mirrors.resolveGitHubMirrors(allowSpeedTest = true)
        val result = runCommand(MaiBotUpdateScripts.fetchLatest(gitHubMirrors = gitHubMirrors))
        val report = parseMaiBotUpdateReport(result.output)
        applyReport(report)
        if (!result.success || report.installed == null || report.latest == null) {
            return AutoUpdateOutcome.Skipped("获取上游版本失败：${result.summary()}")
        }
        // 上游新提交会让数据库降级（dev 回退了提交）：这次不升级，照常拉起现在的版本，不弹失败
        if (report.hasUpdate) {
            maiBotDatabaseDowngradeMessage(report, target = null)?.let { return AutoUpdateOutcome.Skipped(it) }
        }
        // 已是最新但源码被改过时也还原一次：MaiDroid 不支持在手机上改源码，误改的文件趁这次恢复
        if (!report.hasUpdate && (report.localChangeCount ?: 0) == 0) return AutoUpdateOutcome.UpToDate
        TerminalLog.append(
            if (report.hasUpdate) {
                "$LOG_PREFIX 发现新版本 ${report.latest.shortCommit}，当前 ${report.installed.shortCommit}，开始升级"
            } else {
                "$LOG_PREFIX 已是最新版本，但有 ${report.localChangeCount} 个源码文件被改动过，还原为上游版本"
            }
        )
        return applyFetched(report)?.let { AutoUpdateOutcome.Failed(it) } ?: AutoUpdateOutcome.Updated
    }

    // 更新可能在后台跑完：Android 12+ 不允许后台新拉前台服务，此时服务通常仍在运行，直接让进程管理器启动麦麦。
    private fun restartMaiBot() {
        val serviceStarted = runCatching { MaiBotRuntimeService.start(appContext) }.isSuccess
        if (!serviceStarted) {
            maiBotProcess.start()
        }
    }

    // 新源码加上可能新增的依赖包要几百 MB；装到一半空间满了，源码和依赖会对不上
    private fun updateSpaceShortage(): Failure? =
        StorageSpace.shortageFailure(FailureStep.UpdatePrecheck, paths.appFilesDir, StorageSpace.MAIBOT_UPDATE_BYTES, "更新 MaiBot")

    private suspend fun validationError(): String? = withContext(Dispatchers.IO) {
        val containerProblem = readiness.containerProblem()
        when {
            containerProblem != null -> containerProblem
            !readiness.isMaiBotSourceReady() -> "MaiBot 源码尚未安装"
            !paths.maiBotGitDir.exists() -> "MaiBot 目录缺少 Git 信息，请在设置的“MaiBot 更新”中选择“恢复官方安装”"
            else -> null
        }
    }

    // 落盘边界由续装记录控制，查询命令无需同步整个文件系统。
    private suspend fun runCommand(
        script: ContainerScript,
        logOutput: Boolean = true
    ): ContainerCommandResult {
        val result = commandRunner.run(script) { line ->
            if (logOutput && line.isNotBlank()) TerminalLog.append(line)
        }
        return result
    }

    // 脚本即使中途失败也可能已经打印了部分结果（如当前版本），有值的字段都同步进状态。
    private fun applyReport(report: MaiBotUpdateReport) {
        _state.update {
            it.copy(
                branch = report.branch ?: it.branch,
                installed = report.installed ?: it.installed,
                latest = report.latest ?: it.latest,
                localChangeCount = report.localChangeCount ?: it.localChangeCount
            )
        }
    }

    // 每个入口（检查、更新、切换通道、自动升级）开始时调一次：记下这次是不是切换通道，弹窗按它选文案。
    private fun beginAction(phase: MaiBotUpdatePhase, text: String, switchTarget: MaiBotChannel? = null) {
        _state.update { it.copy(switchTarget = switchTarget) }
        showProgress(phase, text)
    }

    private fun showProgress(phase: MaiBotUpdatePhase, text: String) {
        _state.update {
            it.copy(phase = phase, progressText = text, failure = null, failedAction = null)
        }
    }

    // 失败说明和错误码都写进终端日志（诊断包靠错误码那一行找出最近的失败），弹窗显示错误码和建议。
    private fun fail(action: MaiBotUpdateAction, failure: Failure) {
        // 等待网络不占更新锁，手动重试成功后不再重复执行。
        if (journal.pending && !network.connected.value && reconnect?.isActive != true) {
            reconnect = scope.launch {
                network.connected.first { it }
                job?.join()
                reconnect = null
                if (journal.pending) resumeIfPending()
            }
        }
        TerminalLog.append("$LOG_PREFIX 失败：${failure.message}")
        TerminalLog.appendFailure(failure)
        _state.update {
            it.copy(
                phase = MaiBotUpdatePhase.Failed,
                progressText = null,
                failure = failure,
                failedAction = action
            )
        }
    }
}
