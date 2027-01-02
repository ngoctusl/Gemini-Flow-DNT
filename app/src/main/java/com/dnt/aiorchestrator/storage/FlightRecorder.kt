package com.dnt.aiorchestrator.storage

import android.content.Context
import java.io.File
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

enum class LogFilter {
    ALL,
    JOURNEY,
    FILE_ZIP,
    ERRORS
}

enum class LogSeverity {
    INFO,
    PHASE,
    FILE,
    TRACE,
    WARN,
    ERROR
}

data class LogEntry(
    val timestamp: String,
    val severity: LogSeverity,
    val rawLine: String
) {
    fun formatted(): String = "[$timestamp] $rawLine"
}

class FlightRecorder(context: Context) {

    private val appContext = context.applicationContext
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val entries = ArrayList<LogEntry>(512)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val maxInMemoryLines = 2500
    private val maxDiskBytes = 400_000L

    private fun getLogFile(): File {
        val dir = File(appContext.filesDir, "session_logs")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "journey_latest.log")
    }

    @Synchronized
    fun loadPersistedLogs() {
        val f = getLogFile()
        if (!f.exists() || f.length() == 0L) return
        try {
            val lines = f.readLines(StandardCharsets.UTF_8)
            val tail = if (lines.size > maxInMemoryLines) lines.takeLast(maxInMemoryLines) else lines
            entries.clear()
            for (line in tail) {
                if (line.isBlank()) continue
                val parsed = parsePersistedLine(line)
                entries.add(parsed)
            }
        } catch (_: Exception) {
            // Ignore corrupt persisted log
        }
    }

    @Synchronized
    fun record(rawLine: String): LogEntry {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val clean = rawLine.replace("\r\n", "\n").trimEnd()
        val sev = classify(clean)
        val entry = LogEntry(ts, sev, clean)
        entries.add(entry)
        if (entries.size > maxInMemoryLines) {
            val drop = entries.size - maxInMemoryLines
            entries.subList(0, drop).clear()
        }
        val formattedLine = entry.formatted()
        ioExecutor.execute { appendToDisk(formattedLine) }
        return entry
    }

    @Synchronized
    fun clear() {
        entries.clear()
        ioExecutor.execute {
            try {
                val f = getLogFile()
                if (f.exists()) f.writeText("", StandardCharsets.UTF_8)
            } catch (_: Exception) {}
        }
    }

    @Synchronized
    fun getFilteredEntries(filter: LogFilter): List<LogEntry> {
        return when (filter) {
            LogFilter.ALL -> entries.toList()
            LogFilter.JOURNEY -> entries.filter {
                it.severity == LogSeverity.PHASE ||
                    it.severity == LogSeverity.INFO ||
                    it.severity == LogSeverity.WARN ||
                    it.severity == LogSeverity.ERROR ||
                    it.rawLine.contains("[AI]") ||
                    it.rawLine.contains("[QUORUM]") ||
                    it.rawLine.contains("[HYBRID JSON]")
            }
            LogFilter.FILE_ZIP -> entries.filter {
                it.severity == LogSeverity.FILE ||
                    it.rawLine.contains("[ZIP]", ignoreCase = true) ||
                    it.rawLine.contains("[FILE]", ignoreCase = true) ||
                    it.rawLine.contains(".zip", ignoreCase = true) ||
                    it.rawLine.contains("blob", ignoreCase = true) ||
                    it.rawLine.contains("Download", ignoreCase = true) ||
                    it.rawLine.contains("đính kèm", ignoreCase = true) ||
                    it.rawLine.contains("DIFF", ignoreCase = true)
            }
            LogFilter.ERRORS -> getErrorEntriesWithContext(contextBefore = 1)
        }
    }

    @Synchronized
    fun getErrorEntriesWithContext(contextBefore: Int = 2): List<LogEntry> {
        val pickedIndices = LinkedHashSet<Int>()
        for (i in entries.indices) {
            val sev = entries[i].severity
            if (sev == LogSeverity.ERROR || sev == LogSeverity.WARN) {
                val start = (i - contextBefore).coerceAtLeast(0)
                for (j in start..i) {
                    pickedIndices.add(j)
                }
            }
        }
        val out = ArrayList<LogEntry>(pickedIndices.size + 8)
        var prevIdx = -1
        for (idx in pickedIndices.sorted()) {
            if (prevIdx >= 0 && idx > prevIdx + 1) {
                out.add(LogEntry("------------", LogSeverity.TRACE, "------------------------------"))
            }
            out.add(entries[idx])
            prevIdx = idx
        }
        return out
    }

    @Synchronized
    fun getErrorReportText(): String {
        val errWithCtx = getErrorEntriesWithContext(contextBefore = 2)
        val tail = entries.takeLast(15)
        return buildString {
            if (errWithCtx.isEmpty()) {
                append("(Không có dòng [ERR]/[WARN] nào được ghi nhận.)\n")
            } else {
                append("--- CÁC LỖI & CẢNH BÁO KÈM NGỮ CẢNH TRƯỚC ĐÓ ---\n")
                for (e in errWithCtx) {
                    append(e.formatted()).append("\n")
                }
            }
            if (tail.isNotEmpty()) {
                append("\n--- 15 DÒNG HÀNH TRÌNH GẦN NHẤT ---\n")
                for (e in tail) {
                    append(e.formatted()).append("\n")
                }
            }
        }
    }

    @Synchronized
    fun getAllFormattedText(): String {
        if (entries.isEmpty()) return ""
        return entries.joinToString("\n") { it.formatted() }
    }

    @Synchronized
    fun getStats(): Triple<Int, Int, Int> {
        var warns = 0
        var errs = 0
        for (e in entries) {
            if (e.severity == LogSeverity.WARN) warns++
            else if (e.severity == LogSeverity.ERROR) errs++
        }
        return Triple(entries.size, errs, warns)
    }

    private fun appendToDisk(formattedLine: String) {
        try {
            val f = getLogFile()
            if (f.exists() && f.length() > maxDiskBytes) {
                val keep = f.readLines(StandardCharsets.UTF_8).takeLast(1200)
                f.writeText(keep.joinToString("\n") + "\n", StandardCharsets.UTF_8)
            }
            f.appendText(formattedLine + "\n", StandardCharsets.UTF_8)
        } catch (_: Exception) {}
    }

    private fun parsePersistedLine(line: String): LogEntry {
        if (line.startsWith("[") && line.length > 14 && line[13] == ']') {
            val ts = line.substring(1, 13)
            val body = line.substring(14).trimStart()
            return LogEntry(ts, classify(body), body)
        }
        if (line.startsWith("[") && line.length > 10 && line[9] == ']') {
            val ts = line.substring(1, 9)
            val body = line.substring(10).trimStart()
            return LogEntry(ts, classify(body), body)
        }
        return LogEntry("--:--:--", classify(line), line)
    }

    private fun classify(line: String): LogSeverity {
        val up = line.uppercase(Locale.US)
        return when {
            up.contains("[ERR]") || up.contains("[WEB_ERR]") || up.contains("LỖI:") ||
                up.contains("[PRE-FLIGHT LỖI]") || up.contains("THẤT BẠI") ||
                up.contains("❌") || up.contains("NGOẠI LỆ") -> LogSeverity.ERROR

            up.contains("[WARN]") || up.contains("CẢNH BÁO") || up.contains("⚠️") ||
                up.contains("HẾT THỜI GIAN") || up.contains("CHẠM TRẦN") ||
                up.contains("KHÔNG TÌM THẤY") || up.contains("KHÔNG THU ĐƯỢC") -> LogSeverity.WARN

            up.contains("[ZIP]") || up.contains("[FILE]") || up.contains("[HYBRID JSON]") ||
                up.contains("[SOI DIFF]") || up.contains("BLOB") ||
                up.contains("ĐÍNH KÈM") -> LogSeverity.FILE

            up.contains("[PHASE]") || line.startsWith("===") || line.startsWith("---") ||
                up.contains("⚡ TURBO") -> LogSeverity.PHASE

            up.contains("[DOM]") || up.contains("[TRACE]") -> LogSeverity.TRACE

            else -> LogSeverity.INFO
        }
    }
}
