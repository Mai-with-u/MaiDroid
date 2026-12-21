package org.maiwithu.maidroid

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import org.maiwithu.maidroid.appupdate.AppUpdateManager
import org.maiwithu.maidroid.backup.BackupManager
import org.maiwithu.maidroid.cleanup.StorageCleanupManager
import org.maiwithu.maidroid.diagnostics.CrashRecorder
import org.maiwithu.maidroid.diagnostics.DiagnosticsFiles
import org.maiwithu.maidroid.diagnostics.DiagnosticsManager
import org.maiwithu.maidroid.diagnostics.TerminalLogFiles
import org.maiwithu.maidroid.diagnostics.recentSystemCrashes
import org.maiwithu.maidroid.diagnostics.TerminalLogRecorder
import org.maiwithu.maidroid.diagnostics.logLatestProcessExitSummary
import org.maiwithu.maidroid.maibot.MaiBotConsoleLogRotator
import org.maiwithu.maidroid.maibot.MaiBotProcessSupervisor
import org.maiwithu.maidroid.maibot.update.MaiBotUpdateManager
import org.maiwithu.maidroid.maibot.update.recoverLegacySwap
import org.maiwithu.maidroid.oobe.OobeSetupManager
import org.maiwithu.maidroid.permission.hasExternalStoragePermission
import org.maiwithu.maidroid.pet.DesktopPetManager
import org.maiwithu.maidroid.pet.PetOverlayService
import org.maiwithu.maidroid.pet.PetRecordsActivity
import org.maiwithu.maidroid.pet.PetWindowLauncher
import org.maiwithu.maidroid.platform.napcat.NapCatPlatformManager
import org.maiwithu.maidroid.platform.napcat.NapCatProcessSupervisor
import org.maiwithu.maidroid.platform.qq.QqAdapterFiles
import org.maiwithu.maidroid.platform.qq.QqAdapterUpkeep
import org.maiwithu.maidroid.platform.qq.QqClientChoice
import org.maiwithu.maidroid.platform.qq.QqClientSwitcher
import org.maiwithu.maidroid.platform.qq.SnowLumaAdapterInstaller
import org.maiwithu.maidroid.platform.qqofficial.QqOfficialPlatformManager
import org.maiwithu.maidroid.platform.snowluma.SnowLumaPlatformManager
import org.maiwithu.maidroid.platform.snowluma.SnowLumaProcessSupervisor
import org.maiwithu.maidroid.remote.PowerTelemetryTracker
import org.maiwithu.maidroid.remote.RemoteOpsManager
import org.maiwithu.maidroid.runtime.ContainerCommandRunner
import org.maiwithu.maidroid.runtime.MirrorManager
import org.maiwithu.maidroid.runtime.NetworkMonitor
import org.maiwithu.maidroid.runtime.RuntimePaths
import org.maiwithu.maidroid.runtime.RuntimeReadiness
import org.maiwithu.maidroid.service.SafeExitManager
import org.maiwithu.maidroid.settings.AppSettings
import org.maiwithu.maidroid.ssh.ContainerSshManager
import org.maiwithu.maidroid.terminal.AnsiText
import org.maiwithu.maidroid.terminal.ContainerShellManager
import org.maiwithu.maidroid.terminal.TerminalLog

/**
 * 进程内所有长生命周期组件的唯一创建处（手动依赖注入）。
 *
 * Activity、Service、广播和 Compose 页面都通过 context.appDependencies 拿同一份实例，
 * 谁依赖谁在这里一眼就能看清。平台管理器、更新管理器创建时会启动后台轮询，
 * 所以都用 lazy 推迟到第一次使用（打开对应页面或服务第一次需要时）。
 */
internal class AppDependencies(context: Context) {
    private val appContext = context.applicationContext

    val settings = AppSettings()

    // ── 出错诊断：终端输出从进程一启动就落盘，最先创建，免得漏掉早期的日志 ─────
    val diagnosticsFiles = DiagnosticsFiles(appContext.filesDir)
    val terminalLogRecorder = TerminalLogRecorder(
        TerminalLogFiles(diagnosticsFiles.logsDir),
        startBanner = "===== MaiDroid ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) 启动，进程 ${Process.myPid()} ====="
    ).also {
        // 日志落盘通道就绪后立即补记上次进程退出摘要，防止莫名被杀后缺少取证记录
        runCatching { logLatestProcessExitSummary(appContext) }
    }
    // MaiDroid 自己闪退时记下堆栈和闪退前的终端输出，MaiDroidApplication 创建完依赖就接管未捕获异常
    val crashRecorder = CrashRecorder(
        diagnosticsFiles.crashesDir,
        header = {
            "MaiDroid ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}）· " +
                "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）"
        },
        recentLines = { TerminalLog.logs.value.map(AnsiText::plain) },
        systemCrashes = { recentSystemCrashes(appContext) }
    )

    // ── 容器运行时：路径、就绪检查、命令执行与全链路镜像源测速 ───────────
    val runtimePaths = RuntimePaths.from(appContext)
    init {
        // 开机广播也能先于界面启动麦麦，必须在任何入口使用安装目录前收尾。
        runCatching { org.maiwithu.maidroid.platform.snowluma.SnowLumaFiles(runtimePaths).recoverSwap() }
            .onFailure { TerminalLog.append("[SnowLuma] 恢复安装目录失败：${it.message}") }
        runCatching { recoverLegacySwap(runtimePaths.rootfsDir) }
            .onFailure { TerminalLog.append("[官方恢复] 目录切换未完成，原文件已保留：${it.message}") }
        runCatching {
            val root = runtimePaths.maiBotDir
            val instances = java.io.File(root, "bots").listFiles().orEmpty()
            for (dir in listOf(root) + instances) {
                val plugins = java.io.File(dir, "plugins")
                if (!java.nio.file.Files.isSymbolicLink(dir.toPath()) &&
                    !java.nio.file.Files.isSymbolicLink(plugins.toPath())
                ) org.maiwithu.maidroid.platform.qq.recoverAdapterSwap(plugins)
            }
        }.onFailure { TerminalLog.append("[QQ] 恢复适配器失败：${it.message}") }
    }
    val runtimeReadiness = RuntimeReadiness(runtimePaths)
    val commandRunner = ContainerCommandRunner(runtimePaths, { remoteOps.reportRecovery(it) }) {
        hasExternalStoragePermission(appContext)
    }
    val mirrorManager: MirrorManager by lazy { MirrorManager(settings, runtimePaths.rootfsDir) }

    // ── 容器里的长驻进程与功能模块 ───────────────────────────────────────
    // MaiBot 控制台日志兜底轮转：worker-console.log 不滚动，MaiDroid 侧按大小 copytruncate（见类注释）。
    val maiBotConsoleLogRotator: MaiBotConsoleLogRotator by lazy {
        MaiBotConsoleLogRotator(runtimePaths).also { it.start() }
    }
    val maiBotProcess: MaiBotProcessSupervisor by lazy {
        maiBotConsoleLogRotator // 先保证控制台日志轮转跑起来
        MaiBotProcessSupervisor(runtimePaths, runtimeReadiness, commandRunner, mirrorManager, networkMonitor)
    }
    val containerSsh: ContainerSshManager by lazy {
        ContainerSshManager(settings, runtimeReadiness, commandRunner, mirrorManager) { remoteOps.reportRecovery(it) }
    }
    // 本机交互式容器终端会话（懒启动，跨打开/关闭与转屏保活，安全退出时统一关闭）
    val containerShell: ContainerShellManager by lazy {
        ContainerShellManager(appContext, runtimePaths, runtimeReadiness, commandRunner)
    }
    // MaiBot 侧的 SnowLuma 适配器：消息平台页安装 NapCat、SnowLuma 和两边启动前的换装共用一个，迁移配置时靠它的锁串行。
    private val snowLumaAdapterInstaller: SnowLumaAdapterInstaller by lazy {
        SnowLumaAdapterInstaller(QqAdapterFiles(runtimePaths), commandRunner, mirrorManager)
    }
    private val qqAdapterUpkeep: QqAdapterUpkeep by lazy {
        QqAdapterUpkeep(QqAdapterFiles(runtimePaths), snowLumaAdapterInstaller, maiBotProcess)
    }
    // 个人 QQ 的两种协议端（NapCat、SnowLuma）二选一：启用哪个记在容器里，两个监管器只拉起被启用的那个。
    private val qqClientChoice: QqClientChoice by lazy { QqClientChoice(runtimePaths) }
    val qqClientSwitcher: QqClientSwitcher by lazy {
        QqClientSwitcher(qqClientChoice, napCatProcess, snowLumaProcess)
    }
    val napCatProcess: NapCatProcessSupervisor by lazy {
        NapCatProcessSupervisor(runtimePaths, commandRunner, qqAdapterUpkeep, qqClientChoice, mirrorManager)
    }
    val snowLumaProcess: SnowLumaProcessSupervisor by lazy {
        SnowLumaProcessSupervisor(runtimePaths, commandRunner, qqAdapterUpkeep, qqClientChoice, mirrorManager)
    }
    val napCat: NapCatPlatformManager by lazy {
        NapCatPlatformManager(
            appContext, settings, runtimePaths, runtimeReadiness, commandRunner, napCatProcess,
            snowLumaAdapterInstaller, qqClientSwitcher, networkMonitor, mirrorManager
        )
    }
    val snowLuma: SnowLumaPlatformManager by lazy {
        SnowLumaPlatformManager(
            appContext, settings, runtimePaths, runtimeReadiness, commandRunner, snowLumaProcess,
            snowLumaAdapterInstaller, qqClientSwitcher, networkMonitor, mirrorManager
        )
    }
    val qqOfficial: QqOfficialPlatformManager by lazy {
        QqOfficialPlatformManager(appContext, runtimePaths, runtimeReadiness, commandRunner, maiBotProcess, mirrorManager)
    }
    val maiBotUpdater: MaiBotUpdateManager by lazy {
        MaiBotUpdateManager(appContext, runtimePaths, runtimeReadiness, commandRunner, maiBotProcess, mirrorManager, networkMonitor) {
            remoteOps.reportRecovery(it)
        }
    }
    // “反馈问题”：收集版本、设备、容器和进程状态，打码后生成诊断包；只读文件，不创建平台管理器。
    val diagnostics: DiagnosticsManager by lazy {
        DiagnosticsManager(
            appContext,
            settings,
            runtimePaths,
            runtimeReadiness,
            diagnosticsFiles,
            terminalLogRecorder,
            maiBotProcess,
            powerTelemetry
        )
    }
    // 本机悬浮桌宠管理：挂载在扩展组件页，不随容器默认开机自启。
    val desktopPet: DesktopPetManager by lazy {
        DesktopPetManager(
            context = appContext,
            settings = settings,
            runtimePaths = runtimePaths,
            launcher = object : PetWindowLauncher {
                override fun startOverlay(context: Context) {
                    PetOverlayService.start(context)
                }

                override fun openRecords(context: Context) {
                    context.startActivity(
                        Intent(context, PetRecordsActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }

                override fun closeRecords() {
                    PetRecordsActivity.closeIfOpen()
                }
            }
        )
    }

    // 设置页和“空间不足”提示里的“清理空间”：量各类缓存的大小，删掉勾选的。
    val storageCleanup: StorageCleanupManager by lazy {
        StorageCleanupManager(runtimePaths, runtimeReadiness, commandRunner)
    }
    // 各组件配置与记忆库自动备份：支持默认 /sdcard/MaiDroid/Backups 与 SAF 自定义目录双模式。
    val backupManager: BackupManager by lazy {
        BackupManager(appContext, settings, runtimePaths, BuildConfig.VERSION_NAME)
    }
    // 设置页的“安全退出”：先在主线程关掉悬浮桌宠与交互终端会话，再让上面几个长驻进程正常退出后关闭应用，由前台服务执行。
    val safeExit: SafeExitManager by lazy {
        SafeExitManager(
            settings = settings,
            maiBotProcess = maiBotProcess,
            napCatProcess = napCatProcess,
            snowLumaProcess = snowLumaProcess,
            containerSsh = containerSsh,
            stopDesktopPet = { desktopPet.stop() },
            stopContainerShell = { containerShell.stopForExit() }
        )
    }

    // 手机有没有网：断网失败后等网络恢复自动重试用
    val networkMonitor: NetworkMonitor by lazy { NetworkMonitor(appContext) }

    // 首次引导的执行者放在进程级：界面被划掉、转屏都不打断正在装的，重新打开时接着显示进度
    val oobeSetup: OobeSetupManager by lazy {
        OobeSetupManager(
            appContext,
            settings,
            runtimePaths,
            runtimeReadiness,
            commandRunner,
            maiBotProcess,
            networkMonitor,
            mirrorManager
        ) { remoteOps.reportRecovery(it) }
    }

    // ── MaiDroid 应用本体的在线更新与远程公告诊断（与容器无关） ────────────────
    val powerTelemetry: PowerTelemetryTracker by lazy {
        PowerTelemetryTracker(appContext, settings)
    }
    val appUpdater: AppUpdateManager by lazy {
        AppUpdateManager(appContext, BuildConfig.VERSION_NAME, BuildConfig.APP_UPDATE_API_URL, mirrorManager, networkMonitor) { remoteOps.reportRecovery(it) }
    }
    val remoteOps: RemoteOpsManager by lazy {
        RemoteOpsManager(
            appContext,
            settings,
            runtimePaths,
            crashRecorder,
            mirrorManager,
            powerTelemetry,
            networkMonitor
        ) { diagnostics }
    }
}

/** 取应用级的 AppDependencies；任何 Context（Activity、Service、Compose 的 LocalContext）都可以用。 */
internal val Context.appDependencies: AppDependencies
    get() = (applicationContext as MaiDroidApplication).dependencies
