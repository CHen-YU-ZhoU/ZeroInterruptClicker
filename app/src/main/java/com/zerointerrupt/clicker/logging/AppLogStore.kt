package com.zerointerrupt.clicker.logging

import android.content.Context
import android.os.Build
import android.util.Log
import com.zerointerrupt.clicker.BuildConfig
import com.zerointerrupt.clicker.model.ClickConfigStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class AppLogLevel(
    val code: Int,
    val label: String,
    val shortBadge: String
) {
    DEBUG(0, "debug", "DEBUG"),
    INFO(1, "info", "INFO"),
    WARNING(2, "warning", "WARN"),
    ERROR(3, "error", "ERROR"),
    SILENT(4, "silent", "SILENT"),
    CRASH(5, "crash", "CRASH");

    companion object {
        val selectableLevels: List<AppLogLevel> = listOf(DEBUG, INFO, WARNING, ERROR, SILENT)

        fun fromCode(code: Int): AppLogLevel = entries.firstOrNull { it.code == code } ?: INFO
    }
}

data class AppLogEntry(
    val id: Long,
    val timestampMs: Long,
    val level: AppLogLevel,
    val tag: String,
    val message: String,
    val detail: String = ""
) {
    fun formattedTimestamp(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        return fmt.format(Date(timestampMs))
    }

    fun formattedShortTime(): String {
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        return fmt.format(Date(timestampMs))
    }

    fun toJsonLine(): String = JSONObject().apply {
        put("id", id)
        put("ts", timestampMs)
        put("lv", level.code)
        put("tag", tag)
        put("msg", message)
        if (detail.isNotBlank()) {
            put("detail", detail)
        }
    }.toString()

    companion object {
        fun fromJsonLine(line: String): AppLogEntry? {
            if (line.isBlank()) return null
            return try {
                val obj = JSONObject(line)
                AppLogEntry(
                    id = obj.optLong("id", System.nanoTime()),
                    timestampMs = obj.optLong("ts", System.currentTimeMillis()),
                    level = AppLogLevel.fromCode(obj.optInt("lv", AppLogLevel.INFO.code)),
                    tag = obj.optString("tag", "APP"),
                    message = obj.optString("msg", ""),
                    detail = obj.optString("detail", "")
                )
            } catch (_: Throwable) {
                null
            }
        }
    }
}

object AppLogStore {
    private const val TAG = "AppLogStore"
    private const val LOG_DIR = "diagnostics"
    private const val LOG_FILE = "app_logs.jsonl"
    private const val MAX_ENTRIES = 600

    private val initialized = AtomicBoolean(false)
    private val idGen = AtomicLong(System.currentTimeMillis() * 1000L)
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "zi-log-writer").apply { isDaemon = true }
    }
    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var captureEnabled: Boolean = false

    @Volatile
    private var minLevel: AppLogLevel = AppLogLevel.INFO

    private val entriesBuffer = ArrayDeque<AppLogEntry>(MAX_ENTRIES + 16)

    private val _entries = MutableStateFlow<List<AppLogEntry>>(emptyList())
    val entries: StateFlow<List<AppLogEntry>> = _entries.asStateFlow()

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val settings = ClickConfigStore.loadSettings(ctx)
        captureEnabled = settings.logCaptureEnabled
        minLevel = AppLogLevel.fromCode(settings.logLevel)

        if (!initialized.compareAndSet(false, true)) return

        loadPersistedEntriesAsync(ctx)
        installUncaughtExceptionHandler(ctx)
    }

    fun updateConfig(context: Context, enabled: Boolean, levelCode: Int) {
        appContext = context.applicationContext
        val nextLevel = AppLogLevel.fromCode(levelCode)
        val wasEnabled = captureEnabled
        captureEnabled = enabled
        minLevel = nextLevel

        if (enabled && !wasEnabled) {
            recordInternal(
                level = AppLogLevel.INFO,
                tag = "LOGGER",
                message = "已开启日志捕获（等级：${nextLevel.label}）",
                detail = buildEnvironmentHeader(),
                forceWrite = true,
                syncDisk = false
            )
        }
    }

    fun d(tag: String, message: String, detail: String = "") {
        log(AppLogLevel.DEBUG, tag, message, detail)
    }

    fun i(tag: String, message: String, detail: String = "") {
        log(AppLogLevel.INFO, tag, message, detail)
    }

    fun w(tag: String, message: String, detail: String = "") {
        log(AppLogLevel.WARNING, tag, message, detail)
    }

    fun e(tag: String, message: String, detail: String = "", throwable: Throwable? = null) {
        val fullDetail = buildDetailWithThrowable(detail, throwable)
        log(AppLogLevel.ERROR, tag, message, fullDetail)
    }

    fun log(level: AppLogLevel, tag: String, message: String, detail: String = "") {
        if (!captureEnabled) return
        if (minLevel == AppLogLevel.SILENT && level != AppLogLevel.CRASH) return
        if (level.code < minLevel.code) return
        recordInternal(
            level = level,
            tag = tag,
            message = message,
            detail = detail,
            forceWrite = false,
            syncDisk = false
        )
    }

    fun captureDiagnosticSnapshot(engineSummary: String) {
        val ctx = appContext ?: return
        ioExecutor.execute {
            val logcatTail = collectRecentLogcatTail()
            val detail = buildString {
                appendLine(buildEnvironmentHeader())
                appendLine()
                appendLine("=== 引擎快照 ===")
                appendLine(engineSummary.ifBlank { "无引擎快照数据" })
                if (logcatTail.isNotBlank()) {
                    appendLine()
                    appendLine("=== 进程近期 Logcat ===")
                    append(logcatTail)
                }
            }.trimEnd()
            recordInternal(
                level = AppLogLevel.INFO,
                tag = "DIAG",
                message = "已采集环境与崩溃诊断快照",
                detail = detail,
                forceWrite = true,
                syncDisk = true
            )
            // Ensure appContext kept warm
            appContext = ctx
        }
    }

    fun deleteEntry(id: Long): Pair<AppLogEntry, Int>? {
        val removedPair: Pair<AppLogEntry, Int>
        val snapshot: List<AppLogEntry>
        synchronized(lock) {
            val idx = entriesBuffer.indexOfFirst { it.id == id }
            if (idx < 0) return null
            val removed = entriesBuffer.removeAt(idx)
            removedPair = removed to idx
            snapshot = entriesBuffer.toList().asReversed()
        }
        _entries.value = snapshot
        rewriteDiskAsync()
        return removedPair
    }

    fun restoreEntry(entry: AppLogEntry, indexInBuffer: Int) {
        val snapshot: List<AppLogEntry>
        synchronized(lock) {
            if (entriesBuffer.any { it.id == entry.id }) return
            val targetIdx = indexInBuffer.coerceIn(0, entriesBuffer.size)
            entriesBuffer.add(targetIdx, entry)
            while (entriesBuffer.size > MAX_ENTRIES) {
                entriesBuffer.removeFirst()
            }
            snapshot = entriesBuffer.toList().asReversed()
        }
        _entries.value = snapshot
        rewriteDiskAsync()
    }

    fun clearAll() {
        synchronized(lock) {
            entriesBuffer.clear()
        }
        _entries.value = emptyList()
        ioExecutor.execute {
            try {
                logFile()?.delete()
            } catch (_: Throwable) {
            }
        }
    }

    fun formatSingleEntry(entry: AppLogEntry): String = buildString {
        append("[${entry.formattedTimestamp()}] [${entry.level.shortBadge}] [${entry.tag}] ")
        append(entry.message)
        if (entry.detail.isNotBlank()) {
            append('\n')
            append(entry.detail)
        }
    }

    fun exportText(filteredEntries: List<AppLogEntry>): String = buildString {
        appendLine("ZeroInterruptClicker 诊断日志导出")
        appendLine(buildEnvironmentHeader())
        appendLine("导出时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        appendLine("日志条数: ${filteredEntries.size}")
        appendLine("------------------------------------------------------------")
        filteredEntries.asReversed().forEach { entry ->
            appendLine(formatSingleEntry(entry))
            appendLine()
        }
    }.trimEnd()

    private fun installUncaughtExceptionHandler(context: Context) {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val stack = throwableToString(throwable)
                val detail = buildString {
                    appendLine(buildEnvironmentHeader())
                    appendLine("Thread: ${thread.name} (id=${thread.id})")
                    appendLine()
                    append(stack)
                }
                val summary = "${throwable.javaClass.simpleName}: ${throwable.message ?: "未捕获致命异常"}"
                // Always persist fatal crash synchronously so crashes are never lost on process death.
                appContext = context.applicationContext
                recordInternal(
                    level = AppLogLevel.CRASH,
                    tag = "CRASH",
                    message = summary,
                    detail = detail,
                    forceWrite = true,
                    syncDisk = true
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to persist crash log", t)
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun recordInternal(
        level: AppLogLevel,
        tag: String,
        message: String,
        detail: String,
        forceWrite: Boolean,
        syncDisk: Boolean
    ) {
        if (!forceWrite && !captureEnabled) return
        val entry = AppLogEntry(
            id = idGen.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = tag.ifBlank { "APP" },
            message = message.trim().ifBlank { "(empty)" },
            detail = detail.trim()
        )
        val snapshot: List<AppLogEntry>
        val needTrimRewrite: Boolean
        synchronized(lock) {
            entriesBuffer.addLast(entry)
            var trimmed = false
            while (entriesBuffer.size > MAX_ENTRIES) {
                entriesBuffer.removeFirst()
                trimmed = true
            }
            needTrimRewrite = trimmed
            snapshot = entriesBuffer.toList().asReversed()
        }
        _entries.value = snapshot

        if (syncDisk) {
            persistEntrySync(entry, needTrimRewrite)
        } else {
            ioExecutor.execute {
                persistEntrySync(entry, needTrimRewrite)
            }
        }
    }

    private fun persistEntrySync(entry: AppLogEntry, rewriteAll: Boolean) {
        val file = logFile() ?: return
        try {
            file.parentFile?.mkdirs()
            if (rewriteAll) {
                val lines = synchronized(lock) { entriesBuffer.map { it.toJsonLine() } }
                file.writeText(lines.joinToString("\n", postfix = if (lines.isEmpty()) "" else "\n"))
            } else {
                file.appendText(entry.toJsonLine() + "\n")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Persist log failed", t)
        }
    }

    private fun rewriteDiskAsync() {
        ioExecutor.execute {
            val file = logFile() ?: return@execute
            try {
                file.parentFile?.mkdirs()
                val lines = synchronized(lock) { entriesBuffer.map { it.toJsonLine() } }
                file.writeText(lines.joinToString("\n", postfix = if (lines.isEmpty()) "" else "\n"))
            } catch (t: Throwable) {
                Log.w(TAG, "Rewrite log file failed", t)
            }
        }
    }

    private fun loadPersistedEntriesAsync(context: Context) {
        ioExecutor.execute {
            val file = File(File(context.filesDir, LOG_DIR), LOG_FILE)
            if (!file.exists()) return@execute
            try {
                val parsed = file.readLines()
                    .mapNotNull { AppLogEntry.fromJsonLine(it) }
                    .takeLast(MAX_ENTRIES)
                val maxId = parsed.maxOfOrNull { it.id } ?: 0L
                if (maxId >= idGen.get()) {
                    idGen.set(maxId + 1L)
                }
                val snapshot: List<AppLogEntry>
                synchronized(lock) {
                    val existing = entriesBuffer.toList()
                    entriesBuffer.clear()
                    parsed.forEach { entriesBuffer.addLast(it) }
                    existing.forEach { item ->
                        if (entriesBuffer.none { it.id == item.id }) {
                            entriesBuffer.addLast(item)
                        }
                    }
                    while (entriesBuffer.size > MAX_ENTRIES) {
                        entriesBuffer.removeFirst()
                    }
                    snapshot = entriesBuffer.toList().asReversed()
                }
                _entries.value = snapshot
            } catch (t: Throwable) {
                Log.w(TAG, "Load persisted logs failed", t)
            }
        }
    }

    private fun logFile(): File? {
        val ctx = appContext ?: return null
        return File(File(ctx.filesDir, LOG_DIR), LOG_FILE)
    }

    private fun buildEnvironmentHeader(): String = buildString {
        append("App: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) | ")
        append("Device: ${Build.MANUFACTURER} ${Build.MODEL} | ")
        append("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) | ")
        append("ABI: ${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}")
    }

    private fun buildDetailWithThrowable(detail: String, throwable: Throwable?): String {
        if (throwable == null) return detail
        val stack = throwableToString(throwable)
        return if (detail.isBlank()) stack else "$detail\n\n$stack"
    }

    private fun throwableToString(throwable: Throwable): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        throwable.printStackTrace(pw)
        pw.flush()
        return sw.toString()
    }

    private fun collectRecentLogcatTail(): String {
        return try {
            val pid = android.os.Process.myPid()
            val proc = ProcessBuilder(
                "logcat", "-d", "-v", "time", "-t", "80", "--pid=$pid"
            ).redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().use { it.readText() }
            proc.destroy()
            text.trim().takeLast(6000)
        } catch (_: Throwable) {
            ""
        }
    }
}
