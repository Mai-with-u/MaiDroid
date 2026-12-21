package org.maiwithu.maidroid.terminal

import android.util.Log
import org.maiwithu.maidroid.diagnostics.Failure
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 全应用共享的“终端输出”：MaiBot、NapCat、sshd、OOBE、在线更新的输出都写到这里。
 *
 * 主页上的终端入口（竖屏 WebUI 页在展开后的侧边灵动胶囊内，其余页签见右下角独立圆形终端按钮，横屏见左侧栏底部）展示最近的 MAX_LOG_LINES 行；
 * 每行同时打到 logcat 的 TerminalLog 标签，真机排查时 `adb logcat -s TerminalLog` 就能拿到完整输出。
 * TerminalLogRecorder 订阅 lines 把每行写进日志文件，应用重启、闪退之后诊断包里还有之前的输出。
 *
 * 进程输出里的 ANSI 转义序列在入库前由 AnsiText 处理：光标移动、擦除这类序列按终端语义执行掉，
 * 只把 SGR 颜色留在 logs 里给终端面板上色；logcat 和 lines 拿到的是去掉全部转义序列的纯文本。
 */
object TerminalLog {
    private const val TAG = "TerminalLog"
    private const val MAX_LOG_LINES = 800

    // 只有业务层显式提交的失败才能触发上报。终端、插件和 SSH 打印的文字不能伪造事件。
    private val _failures = MutableSharedFlow<Failure>(
        extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    internal val failures = _failures.asSharedFlow()

    internal fun appendFailure(failure: Failure, log: (String) -> Unit = ::append) {
        log(failure.logLine())
        _failures.tryEmit(failure)
    }

    private val _logs = MutableStateFlow<List<String>>(emptyList())

    /** 最近 MAX_LOG_LINES 行，终端弹窗直接展示。行里还带着 SGR 颜色序列，要按文字匹配时先用 AnsiText.plain 转成纯文本。 */
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    // 逐行广播新日志的纯文本，给要靠日志判断状态的模块（如 QQ 官方机器人的连接报错）实时订阅；不重放历史，
    // 订阅方需要历史时自己读 logs。订阅方处理不过来时丢最旧的行，绝不阻塞写日志的线程。
    private val _lines = MutableSharedFlow<String>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val lines: SharedFlow<String> = _lines.asSharedFlow()

    // MaiBot、NapCat、SSH、在线更新会在不同线程同时写日志，用 CAS 更新避免互相覆盖丢行。
    fun append(line: String) {
        // 先解析转义序列：MaiBot 提示符重绘留下的 ESC[2D、ESC[J 等在这里执行掉，括号粘贴、显隐光标这类开关直接丢弃。
        // 入库的行只保留 SGR 颜色；订阅方和 logcat 用纯文本，免得关键字被颜色代码打断。解析放在 update 外面，CAS 重试时不重复做。
        val parsed = AnsiText.parse(line.limitLogLine())
        val stored = parsed.toSgrString().limitLogLine()
        _logs.update { existing ->
            // 仅截取并复制尾部 MAX_LOG_LINES - 1 条与新行进定长列表，避免每行日志产生两次全量拷贝与扩容。
            var keepFrom = existing.size
            var budget = 1024 * 1024 - stored.length
            while (keepFrom > 0 && existing.size - keepFrom < MAX_LOG_LINES - 1) {
                budget -= existing[keepFrom - 1].length
                if (budget < 0) break
                keepFrom--
            }
            val keptCount = existing.size - keepFrom
            ArrayList<String>(keptCount + 1).apply {
                addAll(existing.subList(keepFrom, existing.size))
                add(stored)
            }
        }
        _lines.tryEmit(parsed.text)
        Log.d(TAG, parsed.text)
    }
}
