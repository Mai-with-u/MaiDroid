package org.maiwithu.maidroid.appupdate

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.maiwithu.maidroid.runtime.GitHubMirror
import org.maiwithu.maidroid.runtime.GitHubMirrors
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import org.maiwithu.maidroid.diagnostics.Failure
import org.maiwithu.maidroid.diagnostics.FailureCause
import org.maiwithu.maidroid.diagnostics.FailureStep
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * 按最近 3 秒的进度样本算下载速度，避免每 200 毫秒跳一次。换线路重新开始时 reset。
 * 只在下载所在的那个 IO 线程上调用，不用加锁。
 */
internal class DownloadSpeedMeter(private val windowNanos: Long = 3_000_000_000L) {
    private val samples = ArrayDeque<Pair<Long, Long>>()

    fun reset() {
        samples.clear()
    }

    /** 记一个样本（时间纳秒、已下载字节），返回每秒字节数；样本不够时返回 0。 */
    fun sample(nowNanos: Long, downloadedBytes: Long): Long {
        samples.addLast(nowNanos to downloadedBytes)
        while (samples.size > 2 && nowNanos - samples.first().first > windowNanos) samples.removeFirst()
        val (startNanos, startBytes) = samples.first()
        val elapsed = nowNanos - startNanos
        if (elapsed <= 0) return 0
        return (downloadedBytes - startBytes).coerceAtLeast(0) * 1_000_000_000L / elapsed
    }
}

/** 赛跑中胜出的线路和它给出的结果。 */
internal data class MirrorWin<T>(val mirror: GitHubMirror, val value: T)

/** 下载过程的回调，都在 IO 线程上调用。 */
internal interface ApkDownloadListener {
    /** 这一轮选中了哪条线路、从第几个字节开始下。 */
    fun onSourceChosen(source: String, startByte: Long)

    /** 进度，大约每 200 毫秒一次，结束时再报一次。totalBytes 未知时为 0。 */
    fun onProgress(downloadedBytes: Long, totalBytes: Long, source: String)

    /** 这条线路中途断开或卡住，接下来会重新选线路接着下。 */
    fun onSourceFailed(source: String, reason: String)
}

/**
 * 应用自更新的网络部分：查 GitHub 最新 Release、下载 APK。
 *
 * 国内直连 GitHub 不稳，两件事都同时向直连和所有镜像发请求（[GitHubMirrors.candidatesFor]），
 * 谁先给出有效结果就用谁，其余请求立刻取消：
 * - 查版本：先返回能解析的 Release JSON 的线路胜出（不代理 api.github.com 的镜像回 403，自然落选）；
 * - 下载：每条线路都从断点处发 Range 请求，先收满 512 KB 的胜出并接着把剩下的下完，
 *   这样选中的是此刻真正最快的线路；中途断开或 20 秒没有数据，就排除这条线路重新赛跑，从新的断点接着下。
 * 安装包直接流式写进 .part 文件，不整个读进内存。
 */
internal class AppUpdateClient(
    userAgent: String,
    private val gitHubMirrorsProvider: () -> List<GitHubMirror> = { GitHubMirrors.ALL },
    private val preferFirstMirror: () -> Boolean = { false }
) {
    private companion object {
        const val CHECK_TIMEOUT_MS = 20_000L
        const val PREFERRED_CHECK_TIMEOUT_MS = 8_000L
        const val PROBE_TIMEOUT_MS = 45_000L
        const val PREFERRED_PROBE_TIMEOUT_MS = 12_000L
        const val PROBE_BYTES = 512 * 1024
        const val BUFFER_BYTES = 64 * 1024
        const val MAX_RELEASE_JSON_BYTES = 2 * 1024 * 1024
        const val MAX_ROUNDS_WITHOUT_PROGRESS = 4
        const val ROUND_RETRY_DELAY_MS = 2_000L
        const val PROGRESS_INTERVAL_NANOS = 200_000_000L
    }

    // 读超时兼做卡住检测：连上后 20 秒收不到任何数据就判这条线路失败。
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("User-Agent", userAgent).build())
        }
        .build()

    @Volatile
    private var streamingCall: Call? = null

    /** 取消下载时调用：掐断正在流式读取的请求，让阻塞中的读立刻抛出异常退出。 */
    fun abortDownload() {
        streamingCall?.cancel()
    }

    /** 查最新正式版 Release；所有线路都失败或都不是有效的 Release 时返回 null。 */
    suspend fun fetchLatestRelease(apiUrl: String, onFailure: (Failure) -> Unit = {}): MirrorWin<AppRelease>? {
        val failures = ReleaseFailures()
        return fetchRelease(apiUrl, failures).also { if (it == null) onFailure(failures.summary()) }
    }

    private suspend fun fetchRelease(apiUrl: String, failures: ReleaseFailures): MirrorWin<AppRelease>? = withContext(Dispatchers.IO) {
        val candidates = GitHubMirrors.candidatesFor(apiUrl, gitHubMirrorsProvider())
        val requestBuilder: (GitHubMirror) -> Request = { mirror ->
            Request.Builder()
                .url(mirror.url(apiUrl))
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .build()
        }
        val acceptRelease: (GitHubMirror, Call, Response) -> AppRelease? = { _, _, response ->
            response.use {
                val body = it.body
                if (!it.isSuccessful) {
                    failures.http(it.code, it.header("X-RateLimit-Remaining") == "0" || it.header("Retry-After") != null)
                    null
                } else {
                    val text = body?.let(::readCapped)
                    val parsed = text?.let(::parseAppRelease)
                    if (parsed == null) failures.invalid(text)
                    parsed
                }
            }
        }
        // 用户手动锁定或自定义了 GitHub 镜像时，先优先尝试该首选源；仅在其不支持/失败后再放开其余线路并发兜底。
        if (preferFirstMirror() && candidates.size > 1) {
            val preferredWin = raceMirrors(
                mirrors = listOf(candidates.first()),
                timeoutMs = PREFERRED_CHECK_TIMEOUT_MS,
                request = requestBuilder,
                accept = acceptRelease, failed = failures::network
            )
            if (preferredWin != null) return@withContext preferredWin
            return@withContext raceMirrors(
                mirrors = candidates.drop(1),
                timeoutMs = CHECK_TIMEOUT_MS,
                request = requestBuilder,
                accept = acceptRelease, failed = failures::network
            )
        }
        raceMirrors(
            mirrors = candidates,
            timeoutMs = CHECK_TIMEOUT_MS,
            request = requestBuilder,
            accept = acceptRelease, failed = failures::network
        )
    }

    /**
     * 把 asset 下载到 partFile，已有的部分接着下。正常返回表示下完了（大小与 Release 一致）；
     * 连续几轮都没有任何进展时抛出 IOException，.part 保留，下次重试接着下。
     */
    suspend fun downloadApk(
        asset: AppReleaseAsset,
        partFile: File,
        listener: ApkDownloadListener
    ) = withContext(Dispatchers.IO) {
        partFile.parentFile?.mkdirs()
        val total = asset.size
        val allMirrors = GitHubMirrors.candidatesFor(asset.downloadUrl, gitHubMirrorsProvider())
        var excluded: GitHubMirror? = null
        var roundsWithoutProgress = 0
        var triedPreferredOnly = false

        while (true) {
            ensureActive()
            val start = partFile.length()
            if (total > 0 && start == total) return@withContext
            if (total > 0 && start > total) {
                // 比 Release 里的大小还大，肯定不是这个文件，从头下
                partFile.delete()
                continue
            }

            val usePreferredFirst = preferFirstMirror() && !triedPreferredOnly && excluded == null && allMirrors.size > 1
            val candidates = if (usePreferredFirst) {
                triedPreferredOnly = true
                listOf(allMirrors.first())
            } else {
                // 刚断开的线路这一轮先不参加，只剩它一条时照样用它
                allMirrors.filter { it != excluded }.ifEmpty { allMirrors }
            }
            val win = raceMirrors(
                mirrors = candidates,
                timeoutMs = if (usePreferredFirst) PREFERRED_PROBE_TIMEOUT_MS else PROBE_TIMEOUT_MS,
                request = { mirror ->
                    Request.Builder()
                        .url(mirror.url(asset.downloadUrl))
                        .header("Range", "bytes=$start-")
                        .build()
                },
                accept = { _, call, response -> openProbe(call, response, start, total) },
                discard = { it.close() }
            )

            if (win == null) {
                if (usePreferredFirst) {
                    excluded = allMirrors.first()
                    continue
                }
                roundsWithoutProgress++
                if (roundsWithoutProgress >= MAX_ROUNDS_WITHOUT_PROGRESS) {
                    throw IOException("GitHub 和所有镜像都连不上")
                }
                excluded = null
                delay(ROUND_RETRY_DELAY_MS)
                continue
            }

            val source = win.mirror.name
            val probe = win.value
            listener.onSourceChosen(source, probe.bodyStart)
            var written = 0L
            try {
                streamingCall = probe.call
                // 服务器不支持断点续传、从头发了整个文件时，覆盖掉已有的部分
                FileOutputStream(partFile, probe.bodyStart > 0).use { output ->
                    var downloaded = probe.bodyStart
                    var lastReport = 0L
                    fun write(bytes: ByteArray, count: Int) {
                        output.write(bytes, 0, count)
                        downloaded += count
                        written += count
                        val now = System.nanoTime()
                        if (now - lastReport >= PROGRESS_INTERVAL_NANOS) {
                            listener.onProgress(downloaded, total, source)
                            lastReport = now
                        }
                    }

                    write(probe.firstChunk, probe.firstChunk.size)
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        ensureActive()
                        val read = probe.input.read(buffer)
                        if (read < 0) break
                        write(buffer, read)
                    }
                    listener.onProgress(downloaded, total, source)
                }
                // 大小未知时只能以连接正常结束为准，后面的 SHA-256 和安装包核对会兜住不完整的文件
                if (total <= 0 || partFile.length() == total) return@withContext
                throw IOException("连接提前断开")
            } catch (e: IOException) {
                // 用户取消时请求被掐断也会走到这里，这时直接按取消退出
                ensureActive()
                listener.onSourceFailed(source, e.message ?: e.javaClass.simpleName)
                excluded = win.mirror
                roundsWithoutProgress = if (written > 0) 0 else roundsWithoutProgress + 1
                if (roundsWithoutProgress >= MAX_ROUNDS_WITHOUT_PROGRESS) {
                    throw IOException("下载反复中断：${e.message ?: e.javaClass.simpleName}")
                }
            } finally {
                streamingCall = null
                probe.close()
            }
        }
    }

    /** 一条线路的下载响应和它已经收到的前 512 KB；赢下赛跑的接着读 input。 */
    private class Probe(
        val call: Call,
        val response: Response,
        val input: InputStream,
        val bodyStart: Long,
        val firstChunk: ByteArray
    ) : Closeable {
        override fun close() {
            call.cancel()
            response.close()
        }
    }

    // 响应能接在断点后面才读前 512 KB；一个字节都没收到（又还没到文件末尾）不算有效。
    private fun openProbe(call: Call, response: Response, start: Long, total: Long): Probe? {
        val body = response.body ?: return null
        val bodyStart = rangeResponseStart(
            code = response.code,
            contentRange = response.header("Content-Range"),
            contentLength = body.contentLength(),
            contentType = response.header("Content-Type"),
            requestedStart = start,
            expectedTotal = total
        ) ?: return null
        val input = body.byteStream()
        val chunk = readUpTo(input, PROBE_BYTES)
        if (chunk.isEmpty() && (total <= 0 || bodyStart < total)) return null
        return Probe(call, response, input, bodyStart, chunk)
    }

    /**
     * 同时向每条线路发请求，accept 返回非 null 的第一个胜出，其余请求立刻取消。
     * accept 在 IO 线程上阻塞执行；返回 null 或抛异常时响应由这里关闭。
     * 胜出结果在超时或被取消之后才到的，交给 discard 释放（下载时要关掉连接）。
     */
    private suspend fun <T : Any> raceMirrors(
        mirrors: List<GitHubMirror>,
        timeoutMs: Long,
        request: (GitHubMirror) -> Request,
        accept: (GitHubMirror, Call, Response) -> T?,
        failed: (IOException) -> Unit = {},
        discard: (T) -> Unit = {}
    ): MirrorWin<T>? = coroutineScope {
        val lock = Any()
        var decided = false
        var winner: MirrorWin<T>? = null
        val finished = CompletableDeferred<Unit>()
        val calls = mirrors.map { it to client.newCall(request(it)) }

        val attempts = calls.map { (mirror, call) ->
            launch(Dispatchers.IO) {
                val value = attempt(mirror, call, accept, failed) ?: return@launch
                val won = synchronized(lock) {
                    if (decided) {
                        false
                    } else {
                        decided = true
                        winner = MirrorWin(mirror, value)
                        true
                    }
                }
                if (won) finished.complete(Unit) else discard(value)
            }
        }
        launch {
            attempts.joinAll()
            finished.complete(Unit)
        }

        var completedNormally = false
        try {
            withTimeoutOrNull(timeoutMs) { finished.await() }
            completedNormally = true
        } finally {
            val chosen = synchronized(lock) {
                decided = true
                winner
            }
            calls.forEach { (mirror, call) ->
                if (!completedNormally || mirror != chosen?.mirror) call.cancel()
            }
            if (!completedNormally && chosen != null) discard(chosen.value)
        }
        synchronized(lock) { winner }
    }

    private fun <T : Any> attempt(
        mirror: GitHubMirror,
        call: Call,
        accept: (GitHubMirror, Call, Response) -> T?,
        failed: (IOException) -> Unit
    ): T? {
        val response = try {
            call.execute()
        } catch (error: IOException) {
            if (!call.isCanceled()) failed(error)
            return null
        }
        return try {
            accept(mirror, call, response).also { if (it == null) response.close() }
        } catch (error: Exception) {
            if (error is IOException && !call.isCanceled()) failed(error)
            response.close()
            null
        }
    }

    // 镜像出错时可能回一大张网页，Release JSON 超过 2 MB 的一律当作无效。
    private fun readCapped(body: ResponseBody): String? {
        if (body.contentLength() > MAX_RELEASE_JSON_BYTES) return null
        val bytes = readUpTo(body.byteStream(), MAX_RELEASE_JSON_BYTES + 1)
        if (bytes.size > MAX_RELEASE_JSON_BYTES) return null
        return bytes.toString(Charsets.UTF_8)
    }

    private fun readUpTo(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream(minOf(limit, BUFFER_BYTES))
        val buffer = ByteArray(BUFFER_BYTES)
        while (output.size() < limit) {
            val read = input.read(buffer, 0, minOf(buffer.size, limit - output.size()))
            if (read < 0) break
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }
}

/**
 * 判断一次断点续传请求的响应能不能接在已下载的部分后面，返回响应体对应的文件起始位置，不能用返回 null。
 *
 * - 206：Content-Range 的起点必须正是请求的位置，总长和 Release 里的大小一致（大小未知时不比）；
 * - 200：服务器不支持断点续传，整个文件从头发，返回 0，调用方要清掉已下载的部分重写；
 *   但 text/ 开头的类型是镜像的错误页，长度和 Release 不符也不是这个文件，都不用；
 * - 其它状态码（含 416）都不能用。
 */
internal fun rangeResponseStart(
    code: Int,
    contentRange: String?,
    contentLength: Long,
    contentType: String?,
    requestedStart: Long,
    expectedTotal: Long
): Long? {
    if (contentType?.trim()?.startsWith("text/", ignoreCase = true) == true) return null
    return when (code) {
        206 -> {
            val match = CONTENT_RANGE.matchEntire(contentRange?.trim().orEmpty()) ?: return null
            val start = match.groupValues[1].toLong()
            val total = match.groupValues[3].toLongOrNull()
            when {
                start != requestedStart -> null
                expectedTotal > 0 && total != null && total != expectedTotal -> null
                else -> start
            }
        }
        200 -> if (expectedTotal > 0 && contentLength >= 0 && contentLength != expectedTotal) null else 0L
        else -> null
    }
}

private val CONTENT_RANGE = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

// 保留各线路的失败类别和状态码，不记录请求地址、响应正文或令牌。
private class ReleaseFailures {
    private val reasons = java.util.concurrent.ConcurrentHashMap<FailureCause, String>()

    fun http(status: Int, limited: Boolean) {
        if (status == 429 || status == 403 && limited) reasons[FailureCause.RateLimited] = "接口限流"
        else reasons[FailureCause.HttpError] = "HTTP $status"
    }

    fun invalid(body: String?) {
        reasons[FailureCause.ReleaseInvalid] = when {
            body == null -> "响应为空或超过大小限制"
            body.trimStart().startsWith("<") -> "镜像返回了网页"
            else -> "无法解析发布信息"
        }
    }

    fun network(error: IOException) {
        val cause = when (error) {
            is java.net.UnknownHostException -> FailureCause.Dns
            is java.net.SocketTimeoutException -> FailureCause.Timeout
            is javax.net.ssl.SSLException -> FailureCause.Tls
            else -> FailureCause.ConnectionLost
        }
        reasons[cause] = cause.title
    }

    fun summary(): Failure {
        val ordered = listOf(FailureCause.RateLimited, FailureCause.ReleaseInvalid, FailureCause.HttpError,
            FailureCause.Tls, FailureCause.Dns, FailureCause.Timeout, FailureCause.ConnectionLost)
        val cause = ordered.firstOrNull { it in reasons.keys } ?: FailureCause.Timeout
        val detail = ordered.mapNotNull { reasons[it] }.joinToString("、").ifEmpty { cause.title }
        return Failure(FailureStep.AppUpdateCheck, "无法取得新版信息（$detail）", cause)
    }
}
