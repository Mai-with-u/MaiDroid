package org.maiwithu.maidroid.remote

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.maiwithu.maidroid.BuildConfig
import org.maiwithu.maidroid.MainActivity
import org.maiwithu.maidroid.R
import org.maiwithu.maidroid.diagnostics.CrashRecorder
import org.maiwithu.maidroid.diagnostics.anrFrames
import org.maiwithu.maidroid.diagnostics.DiagnosticsManager
import org.maiwithu.maidroid.diagnostics.Failure
import org.maiwithu.maidroid.diagnostics.FailureCause
import org.maiwithu.maidroid.diagnostics.FailureStep
import org.maiwithu.maidroid.diagnostics.backgroundScope
import org.maiwithu.maidroid.diagnostics.latestExitReasonText
import org.maiwithu.maidroid.diagnostics.updateRemoteFailureHints
import org.maiwithu.maidroid.maibot.maiBotRecentRunOutput
import org.maiwithu.maidroid.platform.qq.QqClientChoice
import org.maiwithu.maidroid.runtime.MirrorCategory
import org.maiwithu.maidroid.runtime.MirrorManager
import org.maiwithu.maidroid.runtime.NetworkStatus
import org.maiwithu.maidroid.runtime.NetworkMonitor
import org.maiwithu.maidroid.runtime.RuntimePaths
import org.maiwithu.maidroid.runtime.writeTextAtomically
import org.maiwithu.maidroid.settings.AppSettings
import org.maiwithu.maidroid.terminal.TerminalLog
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/**
 * 远程公告、动态排障热规则与无感匿名统计的进程级协调器。
 *
 * 1. 启动即从本地缓存恢复上次验签通过的清单（热规则零延迟生效），随后在打开界面及前台服务每小时后台增量刷新；
 * 2. 匹配当前设备环境的公告拆成顶部横幅列表（info/warning）与模态强提醒（blocker），开启系统栏提醒的新公告只推送一次通知；
 * 3. 匿名运行统计严格遵守用户开关与时间窗口节流：包括纯枚举指标，以及按指纹去重与脱敏清洗后的崩溃堆栈、安装与启动报错。
 */
internal class RemoteOpsManager(
    context: Context,
    private val settings: AppSettings,
    private val paths: RuntimePaths,
    private val crashRecorder: CrashRecorder,
    private val mirrors: MirrorManager,
    private val powerTelemetry: PowerTelemetryTracker? = null,
    private val network: NetworkMonitor,
    private val diagnosticsProvider: () -> DiagnosticsManager
) {
    companion object {
        const val ANNOUNCEMENT_CHANNEL_ID = "maidroid_announcements"
        const val EXTRA_ANNOUNCEMENT_ID = "org.maiwithu.maidroid.extra.ANNOUNCEMENT_ID"

        private const val MIN_FOREGROUND_REFRESH_MS = 5 * 60 * 1000L
        private const val BACKGROUND_POLL_INTERVAL_MS = 60 * 60 * 1000L
        internal const val ONLINE_HEARTBEAT_INTERVAL_SEC = 10 * 60L
        internal const val MIN_FORCED_HEARTBEAT_INTERVAL_SEC = 60L
        private const val OFFLINE_REPORT_TIMEOUT_MS = 3_000L
        private const val FAILURE_REPORT_COOLDOWN_MS = 60 * 60 * 1000L
        private const val AUTO_ERROR_COOLDOWN_SEC = 24 * 3600L
        private const val MAX_AUTO_ERRORS_PER_DAY = 8
        private const val NOTIFICATION_BASE_ID = 2200
        private val AUTO_ERROR_DAY_FORMAT: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

        fun createAnnouncementChannel(context: Context) {
            val channel = NotificationChannel(
                ANNOUNCEMENT_CHANNEL_ID,
                context.getString(R.string.notification_channel_announcements),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notification_channel_announcements_desc)
            }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private val appContext = context.applicationContext
    private val scope = backgroundScope("远程公告与诊断", Dispatchers.Main.immediate)
    private val refreshMutex = Mutex()
    private val autoErrorMutex = Mutex()
    private val heartbeatMutex = Mutex()
    private val client = RemoteOpsClient(
        userAgent = "MaiDroid/${BuildConfig.VERSION_NAME}",
        gitHubMirrorsProvider = mirrors::currentGitHubMirrors,
        preferFirstMirror = { mirrors.isManualSelection(MirrorCategory.GitHub) }
    )
    private val cacheFile = File(appContext.filesDir, "remote/manifest.json")
    private val reportBuild = "${BuildConfig.BUILD_TYPE}/${BuildConfig.VERSION_CODE}/${BuildConfig.VERSION_NAME}"
    private val pending = PendingReports(File(appContext.noBackupFilesDir, "pending-ops"))
    private val telemetryJson = Json { encodeDefaults = false }

    private var currentManifest: RemoteManifest = RemoteManifest()
    private var lastRefreshRealtimeMs = 0L
    private val sessionDismissedIds = ConcurrentHashMap.newKeySet<String>()
    private val lastFailureReportedMs = ConcurrentHashMap<String, Long>()

    private val _bannerAnnouncements = MutableStateFlow<List<RemoteAnnouncement>>(emptyList())
    val bannerAnnouncements: StateFlow<List<RemoteAnnouncement>> = _bannerAnnouncements.asStateFlow()

    private val _blockerAnnouncement = MutableStateFlow<RemoteAnnouncement?>(null)
    val blockerAnnouncement: StateFlow<RemoteAnnouncement?> = _blockerAnnouncement.asStateFlow()

    private val _focusedAnnouncement = MutableStateFlow<RemoteAnnouncement?>(null)
    val focusedAnnouncement: StateFlow<RemoteAnnouncement?> = _focusedAnnouncement.asStateFlow()

    @Serializable
    private data class TelemetryPayload(
        val installId: String,
        val event: String,
        val buildType: String,
        val appVersion: String,
        val versionCode: Int,
        val manufacturer: String,
        val model: String,
        val sdkInt: Int,
        val oobeStep: String? = null,
        val setupComplete: Boolean,
        val activeQqClient: String? = null,
        val errorCode: String? = null,
        val lastExitReason: String? = null,
        val power: PowerTelemetryPayload? = null
    )

    @Serializable
    private data class ErrorReportExtraPayload(
        val oobeStep: String? = null,
        val setupComplete: Boolean? = null,
        val activeQqClient: String? = null,
        val availableStorageMb: Long? = null,
        val availableMemMb: Long? = null,
        val lastExitReason: String? = null,
        val runtime: Map<String, String> = emptyMap()
    )

    @Serializable
    private data class ErrorReportPayload(
        val installId: String,
        val fingerprint: String,
        val buildType: String,
        val category: String,
        val errorCode: String,
        val appVersion: String,
        val versionCode: Int,
        val manufacturer: String,
        val model: String,
        val sdkInt: Int,
        val title: String,
        val message: String,
        val contextText: String,
        val extra: ErrorReportExtraPayload
    )

    init {
        scope.launch {
            val restored = withContext(Dispatchers.IO) {
                val raw = runCatching { cacheFile.takeIf { it.isFile }?.readText() }.getOrNull() ?: return@withContext null
                ManifestSignatureVerifier.verifyAndParse(raw, BuildConfig.REMOTE_SIGNING_PUBLIC_KEYS)
            }
            if (restored != null) {
                applyManifest(restored, notifySystemBar = false)
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            TerminalLog.failures.collect { reportFailure(it) }
        }
        scope.launch(Dispatchers.IO) {
            network.connected.collect { online ->
                if (!settings.telemetryEnabled) discardPendingReports()
                else if (online) {
                    flushPending()
                    reportPendingCrashIfNeeded()
                }
            }
        }
    }

    /** 供 Application.onCreate 显式唤起懒加载，确保终端失败监听在进程第一时间就位。 */
    fun ensureStarted() = Unit

    /** 打开界面或首次引导进入时触发刷新（默认 5 分钟内不重复拉取）。 */
    fun refreshOnForeground() {
        val now = SystemClock.elapsedRealtime()
        if (lastRefreshRealtimeMs > 0L && now - lastRefreshRealtimeMs < MIN_FOREGROUND_REFRESH_MS) {
            recomputeVisibleAnnouncements()
            return
        }
        triggerRefresh()
    }

    /** 后台常驻服务每小时轮询入口。 */
    fun refreshFromBackgroundService() {
        val now = SystemClock.elapsedRealtime()
        if (lastRefreshRealtimeMs > 0L && now - lastRefreshRealtimeMs < BACKGROUND_POLL_INTERVAL_MS) return
        triggerRefresh()
    }

    private fun triggerRefresh() {
        scope.launch {
            refreshMutex.withLock {
                if (!NetworkStatus.read(appContext).connected) return@withLock
                lastRefreshRealtimeMs = SystemClock.elapsedRealtime()
                when (
                    val res = client.fetchManifest(
                        baseUrl = BuildConfig.REMOTE_OPS_BASE_URL,
                        fallbackUrl = BuildConfig.REMOTE_MANIFEST_FALLBACK_URL,
                        cachedEtag = settings.remoteManifestEtag,
                        extraKeysSpec = BuildConfig.REMOTE_SIGNING_PUBLIC_KEYS
                    )
                ) {
                    ManifestFetchResult.NotModified -> recomputeVisibleAnnouncements()
                    is ManifestFetchResult.Updated -> {
                        res.etag?.let { settings.remoteManifestEtag = it }
                        withContext(Dispatchers.IO) {
                            runCatching { cacheFile.writeTextAtomically(res.rawEnvelopeJson) }
                        }
                        applyManifest(res.manifest, notifySystemBar = true)
                    }
                    ManifestFetchResult.Failed -> Unit
                }
            }
        }
    }

    /** 用户在横幅或弹窗上点关闭。可永久关闭的记入 MMKV，不可永久关闭的仅在本次进程会话收起。 */
    fun dismissAnnouncement(announcement: RemoteAnnouncement) {
        sessionDismissedIds.add(announcement.id)
        if (announcement.dismissible) {
            settings.dismissAnnouncement(announcement.id)
        }
        if (_focusedAnnouncement.value?.id == announcement.id) {
            _focusedAnnouncement.value = null
        }
        recomputeVisibleAnnouncements()
    }

    /** 用户点击系统通知栏的公告进入主界面时，聚焦弹出该条公告全文。 */
    fun focusAnnouncementById(id: String?) {
        if (id.isNullOrBlank()) return
        val target = currentManifest.announcements.firstOrNull { it.id == id } ?: return
        _focusedAnnouncement.value = target
    }

    fun clearFocusedAnnouncement() {
        _focusedAnnouncement.value = null
    }

    /**
     * 发送实时在线心跳并顺带携带当前电源/温度/CPU 匿名快照。
     * 应用升级后（versionCode 或 versionName 变化）无视节流立即上报一次，让看板旧版本计数同步减一。
     */
    fun reportOnlineHeartbeat(force: Boolean = false) {
        if (!settings.telemetryEnabled) return
        val probeSec = Instant.now().epochSecond
        if (!shouldSendOnlineHeartbeat(
                nowSec = probeSec,
                lastSentSec = settings.lastOnlineHeartbeatSeconds,
                lastVersionCode = settings.lastTelemetryReportedVersionCode,
                lastVersionName = settings.lastTelemetryReportedVersionName,
                currentVersionCode = BuildConfig.VERSION_CODE,
                currentVersionName = BuildConfig.VERSION_NAME,
                force = force
            )
        ) {
            return
        }
        scope.launch {
            heartbeatMutex.withLock {
                if (!settings.telemetryEnabled || !NetworkStatus.read(appContext).connected) return@withLock
                val nowSec = Instant.now().epochSecond
                if (!shouldSendOnlineHeartbeat(
                        nowSec = nowSec,
                        lastSentSec = settings.lastOnlineHeartbeatSeconds,
                        lastVersionCode = settings.lastTelemetryReportedVersionCode,
                        lastVersionName = settings.lastTelemetryReportedVersionName,
                        currentVersionCode = BuildConfig.VERSION_CODE,
                        currentVersionName = BuildConfig.VERSION_NAME,
                        force = force
                    )
                ) {
                    return@withLock
                }
                val payload = buildTelemetryPayload(event = "online_heartbeat", includePower = true)
                if (client.sendTelemetry(BuildConfig.REMOTE_OPS_BASE_URL, telemetryJson.encodeToString(payload))) {
                    settings.lastOnlineHeartbeatSeconds = nowSec
                    settings.lastTelemetryReportedVersionCode = BuildConfig.VERSION_CODE
                    settings.lastTelemetryReportedVersionName = BuildConfig.VERSION_NAME
                    flushPending()
                }
            }
        }
    }

    /** 兼容旧调用点：统一委派为实时在线心跳。 */
    fun reportDailyHeartbeat() = reportOnlineHeartbeat(force = false)

    /** 安全退出或低电量暂停时尽力在超时前通知服务端即时下线，绝不阻塞退出主流程。 */
    suspend fun reportOffline(timeoutMs: Long = OFFLINE_REPORT_TIMEOUT_MS) {
        if (!settings.telemetryEnabled) return
        withTimeoutOrNull(timeoutMs) {
            if (!NetworkStatus.read(appContext).connected) return@withTimeoutOrNull
            val payload = buildTelemetryPayload(event = "offline", includePower = true)
            client.sendTelemetry(BuildConfig.REMOTE_OPS_BASE_URL, telemetryJson.encodeToString(payload))
        }
    }

    fun reportOobeStep(stepName: String, complete: Boolean) {
        if (!settings.telemetryEnabled) return
        scope.launch {
            val payload = buildTelemetryPayload(
                event = "oobe_step",
                oobeStep = stepName,
                setupCompleteOverride = complete
            )
            client.sendTelemetry(BuildConfig.REMOTE_OPS_BASE_URL, telemetryJson.encodeToString(payload))
        }
    }

    // 仅发送枚举。恢复环境的事件指校验并切换完成，WebUI 是否启动另看运行状态。
    fun reportRecovery(method: String) {
        if (!settings.telemetryEnabled || method !in setOf("auto", "manual", "restore", "repair", "update", "rollback", "ssh", "apt", "appcheck", "git")) return
        scope.launch(Dispatchers.IO) {
            autoErrorMutex.withLock {
                if (!settings.telemetryEnabled) return@withLock
                val name = "recovery_$method"
                val file = pending.putRecovery(name, reportBuild)
                if (network.connected.value && sendRecovery(name)) file?.delete()
            }
        }
    }

    fun reportFailure(errorCode: String) {
        if (!settings.telemetryEnabled || errorCode.isBlank()) return
        val now = SystemClock.elapsedRealtime()
        val prev = lastFailureReportedMs[errorCode]
        if (prev != null && now - prev < FAILURE_REPORT_COOLDOWN_MS) return
        lastFailureReportedMs[errorCode] = now
        scope.launch {
            val payload = buildTelemetryPayload(event = "failure", errorCode = errorCode)
            client.sendTelemetry(BuildConfig.REMOTE_OPS_BASE_URL, telemetryJson.encodeToString(payload))
        }
    }

    /** 失败提示卡片就绪时同时记错误码计数，并将高价值失败送入脱敏自动聚合上报队列。 */
    fun reportFailure(failure: Failure) {
        reportFailure(failure.code)
        scheduleAutoErrorReport(failure.step, failure.cause, failure.message, failure.evidence)
    }

    /** 冷启或后台服务拉起时补报尚未送达过的最新本地崩溃堆栈 / 原生崩溃记录。 */
    fun reportPendingCrashIfNeeded() {
        if (!settings.telemetryEnabled) return
        scope.launch(Dispatchers.IO) {
            autoErrorMutex.withLock {
                if (!settings.telemetryEnabled || !NetworkStatus.read(appContext).connected) return@withLock
                val record = crashRecorder.latestCrash() ?: return@withLock
                if (record.timeMillis <= settings.lastAutoReportedCrashMillis) return@withLock
                val crashText = crashRecorder.readCrashFile(record)
                // 旧版本残留的本地崩溃文件不再按当前版本上报，记录为已处理以免升级后误导看板。
                val crashVersion = AutoErrorExtractor.extractCrashHeaderVersion(crashText)
                if (crashVersion != null && !crashVersion.equals(BuildConfig.VERSION_NAME, ignoreCase = true)) {
                    settings.lastAutoReportedCrashMillis = record.timeMillis
                    return@withLock
                }
                val redactor = diagnosticsProvider().createRedactor()
                val base = AutoErrorExtractor.buildCrashDraft(record.summary, crashText, redactor)
                val frames = if (record.fromSystem) anrFrames(appContext, record.timeMillis) else emptyList()
                val draft = if (frames.isEmpty()) base else base.copy(
                    contextText = base.contextText + frames.joinToString("\n    at ", prefix = "\n主线程\n    at ")
                )
                if (sendAutoErrorLocked(draft, draft.contextText.lines().filter { it.startsWith("[heap] ") })) {
                    settings.lastAutoReportedCrashMillis = record.timeMillis
                }
            }
        }
    }

    private fun scheduleAutoErrorReport(
        step: FailureStep,
        cause: FailureCause?,
        message: String,
        terminalPlainLines: List<String>
    ) {
        if (!settings.telemetryEnabled) return
        val category = AutoErrorExtractor.classifyForAutoReport(step, cause, message) ?: return
        // MD-CRASH 统一由 reportPendingCrashIfNeeded 从本地崩溃堆栈文件提取完整栈帧，不从无栈提示处上报空记录
        if (category == AutoErrorCategory.Crash) return

        scope.launch(Dispatchers.IO) {
            autoErrorMutex.withLock {
                if (!settings.telemetryEnabled) return@withLock
                val diag = diagnosticsProvider()
                val redactor = diag.createRedactor()
                val draft = when (category) {
                    AutoErrorCategory.Install -> AutoErrorExtractor.buildInstallDraft(
                        step = step,
                        cause = cause,
                        message = message,
                        terminalPlainLines = terminalPlainLines,
                        setupComplete = settings.setupComplete,
                        redactor = redactor
                    )
                    AutoErrorCategory.MaiBotBoot -> {
                        val recentRunLines = maiBotRecentRunOutput(terminalPlainLines).lines()
                        AutoErrorExtractor.buildMaiBotBootDraft(
                            step = step,
                            cause = cause,
                            message = message,
                            recentRunLines = recentRunLines,
                            fallbackLogTail = null,
                            redactor = redactor
                        )
                    }
                    AutoErrorCategory.Crash -> return@withLock
                }
                sendAutoErrorLocked(draft, terminalPlainLines)
            }
        }
    }

    private suspend fun sendAutoErrorLocked(draft: AutoErrorDraft, evidence: List<String> = emptyList()): Boolean {
        val nowSec = Instant.now().epochSecond
        if (settings.wasAutoErrorFingerprintReportedRecently(draft.fingerprint, nowSec, AUTO_ERROR_COOLDOWN_SEC)) {
            return true
        }
        val dayKey = AUTO_ERROR_DAY_FORMAT.format(LocalDate.now())
        if (!settings.canSendAutoErrorToday(dayKey, MAX_AUTO_ERRORS_PER_DAY)) {
            return true
        }

        val lightMeta = diagnosticsProvider().collectLightMeta()
        val activeQq = runCatching { QqClientChoice(paths).read().name.lowercase() }.getOrNull()
        val payload = ErrorReportPayload(
            installId = settings.telemetryInstallId(),
            fingerprint = draft.fingerprint,
            buildType = BuildConfig.BUILD_TYPE,
            category = draft.category.wireValue,
            errorCode = draft.errorCode,
            appVersion = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            sdkInt = Build.VERSION.SDK_INT,
            title = draft.title,
            message = draft.message,
            contextText = draft.contextText,
            extra = ErrorReportExtraPayload(
                // OOBE 完成后 settings.oobeStep 仍保留最后一步 Install，仅未完成引导时才上报步骤以免看板误导
                oobeStep = if (settings.setupComplete) null else settings.oobeStep,
                setupComplete = settings.setupComplete,
                activeQqClient = activeQq,
                availableStorageMb = lightMeta.availableStorageMb,
                availableMemMb = lightMeta.availableMemMb,
                lastExitReason = lightMeta.lastExitReason?.substringBefore("：")?.take(60),
                runtime = withContext(Dispatchers.IO) {
                    runtimeFacts(paths, evidence, settings.setupComplete)
                }
            )
        )
        if (!settings.telemetryEnabled) return false
        // HTTP 首次发送前即落盘。超长正文缩短后再编码，避免永久重试 413。
        val json = telemetryJson.encodeToString(payload)
        val bounded = if (json.toByteArray().size <= 23 * 1024) json else {
            val excerpt = payload.contextText.take(1800) + "\n…\n" + payload.contextText.takeLast(1200)
            telemetryJson.encodeToString(payload.copy(contextText = excerpt))
        }
        val file = pending.put(draft.fingerprint, bounded)
        if (!network.connected.value) return false
        return deliver(draft.fingerprint, bounded, nowSec, dayKey).also { if (it) file?.delete() }
    }

    private suspend fun deliver(fingerprint: String, body: String, now: Long, day: String): Boolean {
        if (!settings.telemetryEnabled || !client.sendErrorReport(BuildConfig.REMOTE_OPS_BASE_URL, body)) return false
        settings.markAutoErrorFingerprintReported(fingerprint, now)
        settings.recordAutoErrorSentToday(day)
        return true
    }

    private suspend fun sendRecovery(event: String): Boolean {
        val body = telemetryJson.encodeToString(buildTelemetryPayload(event = event))
        return settings.telemetryEnabled && client.sendTelemetry(BuildConfig.REMOTE_OPS_BASE_URL, body)
    }

    fun discardPendingReports() {
        scope.launch(Dispatchers.IO) { autoErrorMutex.withLock { pending.clear() } }
    }

    // 网络恢复、冷启动和心跳成功后重试。已确认、过期、跨版本和损坏的样本不重复送。
    private fun flushPending() {
        scope.launch(Dispatchers.IO) {
            autoErrorMutex.withLock {
                for (file in pending.entries()) {
                    if (!settings.telemetryEnabled || !network.connected.value) break
                    if (file.name.startsWith("recovery_")) {
                        if (pending.matchesRecovery(file, reportBuild) && !sendRecovery(file.name)) break
                        file.delete()
                        continue
                    }
                    val now = Instant.now().epochSecond
                    val day = AUTO_ERROR_DAY_FORMAT.format(LocalDate.now())
                    val payload = runCatching { telemetryJson.decodeFromString<ErrorReportPayload>(file.readText()) }.getOrNull()
                    if (payload == null || payload.fingerprint != file.name || payload.appVersion != BuildConfig.VERSION_NAME ||
                        payload.versionCode != BuildConfig.VERSION_CODE || payload.buildType != BuildConfig.BUILD_TYPE ||
                        payload.installId != settings.telemetryInstallId() ||
                        settings.wasAutoErrorFingerprintReportedRecently(file.name, now, AUTO_ERROR_COOLDOWN_SEC)) {
                        file.delete()
                        continue
                    }
                    if (!settings.canSendAutoErrorToday(day, MAX_AUTO_ERRORS_PER_DAY)) continue
                    val age = (now - file.lastModified() / 1000).coerceIn(0, 86400).toString()
                    val extra = payload.extra.copy(runtime = payload.extra.runtime + ("queueAge" to age))
                    if (!deliver(file.name, telemetryJson.encodeToString(payload.copy(extra = extra)), now, day)) break
                    file.delete()
                }
            }
        }
    }

    private suspend fun buildTelemetryPayload(
        event: String,
        oobeStep: String? = settings.oobeStep,
        setupCompleteOverride: Boolean = settings.setupComplete,
        errorCode: String? = null,
        includePower: Boolean = false
    ): TelemetryPayload = withContext(Dispatchers.IO) {
        val activeQq = runCatching { QqClientChoice(paths).read().name.lowercase() }.getOrNull()
        val power = if (includePower) powerTelemetry?.captureSnapshot() else null
        TelemetryPayload(
            installId = settings.telemetryInstallId(),
            event = event,
            buildType = BuildConfig.BUILD_TYPE,
            appVersion = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            sdkInt = Build.VERSION.SDK_INT,
            oobeStep = oobeStep,
            setupComplete = setupCompleteOverride,
            activeQqClient = activeQq,
            errorCode = errorCode,
            lastExitReason = latestExitReasonText(appContext),
            power = power
        )
    }

    private suspend fun applyManifest(manifest: RemoteManifest, notifySystemBar: Boolean) {
        currentManifest = manifest
        updateRemoteFailureHints(manifest.failureHints)
        val env = currentEnvironment()
        val matched = manifest.announcements.filter { it.matches(env) }
        publishVisibleState(matched)
        if (notifySystemBar) {
            postSystemNotificationsIfNeeded(matched)
        }
    }

    fun recomputeVisibleAnnouncements() {
        scope.launch {
            val env = currentEnvironment()
            publishVisibleState(currentManifest.announcements.filter { it.matches(env) })
        }
    }

    private fun publishVisibleState(matched: List<RemoteAnnouncement>) {
        val dismissed = settings.dismissedAnnouncementIds
        val visible = matched.filter { ann ->
            ann.id !in sessionDismissedIds && (!ann.dismissible || ann.id !in dismissed)
        }
        _blockerAnnouncement.value = visible.firstOrNull { it.level == AnnouncementLevel.Blocker }
        _bannerAnnouncements.value = visible.filter { it.level != AnnouncementLevel.Blocker }
    }

    private suspend fun currentEnvironment(): ClientEnvironment = withContext(Dispatchers.IO) {
        val activeQq = runCatching { QqClientChoice(paths).read().name.lowercase() }.getOrNull()
        ClientEnvironment(
            appVersion = BuildConfig.VERSION_NAME,
            manufacturer = Build.MANUFACTURER,
            sdkInt = Build.VERSION.SDK_INT,
            activeQqClient = activeQq,
            setupComplete = settings.setupComplete,
            nowEpochSeconds = Instant.now().epochSecond
        )
    }

    private fun postSystemNotificationsIfNeeded(matched: List<RemoteAnnouncement>) {
        if (!NotificationManagerCompat.from(appContext).areNotificationsEnabled()) return
        val alreadyNotified = settings.notifiedAnnouncementIds
        val manager = appContext.getSystemService(NotificationManager::class.java)
        matched
            .filter { it.notifySystemBar && it.id !in alreadyNotified }
            .forEach { ann ->
                settings.markAnnouncementNotified(ann.id)
                val intent = Intent(appContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(EXTRA_ANNOUNCEMENT_ID, ann.id)
                }
                val pending = PendingIntent.getActivity(
                    appContext,
                    ann.id.hashCode(),
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notification = NotificationCompat.Builder(appContext, ANNOUNCEMENT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_launcher_foreground)
                    .setContentTitle(ann.title)
                    .setContentText(ann.body)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(ann.body))
                    .setAutoCancel(true)
                    .setContentIntent(pending)
                    .build()
                manager.notify(NOTIFICATION_BASE_ID + (ann.id.hashCode() and 0x7FFF), notification)
            }
    }
}

/**
 * 判断此刻是否允许发送实时在线心跳：
 * 版本号或版本名一旦变化立即放行上报，让服务端立刻将旧版在线/设备计数迁出到新版本；
 * 同版本下，强制触发（前台切回、开机拉起）至少间隔 60 秒，后台巡检至少间隔 10 分钟。
 */
internal fun shouldSendOnlineHeartbeat(
    nowSec: Long,
    lastSentSec: Long,
    lastVersionCode: Int,
    lastVersionName: String,
    currentVersionCode: Int,
    currentVersionName: String,
    force: Boolean
): Boolean {
    if (lastVersionCode != currentVersionCode || lastVersionName != currentVersionName) {
        return true
    }
    if (lastSentSec <= 0L || nowSec < lastSentSec) {
        return true
    }
    val elapsed = nowSec - lastSentSec
    val minInterval = if (force) {
        RemoteOpsManager.MIN_FORCED_HEARTBEAT_INTERVAL_SEC
    } else {
        RemoteOpsManager.ONLINE_HEARTBEAT_INTERVAL_SEC
    }
    return elapsed >= minInterval
}
