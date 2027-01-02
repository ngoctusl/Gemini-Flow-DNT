package com.dnt.aiorchestrator.engine

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import kotlin.math.abs

data class ZipDiffReport(
    val humanBadge: String,
    val warnings: List<String>,
    val syntaxErrors: List<String>,
    val diffTextFile: File?,
    val hasTruncationRisk: Boolean,
    val fileTreeSummary: String = "",
    val apiAuditFile: File? = null,
    val apiHotspotCount: Int = 0
)

object ZipDiffAnalyzer {

    private val CODE_EXTENSIONS = setOf(
        ".kt", ".java", ".dart", ".xml", ".gradle", ".kts", ".py",
        ".js", ".ts", ".jsx", ".tsx", ".html", ".css", ".json", ".yaml", ".yml", ".md"
    )

    fun analyze(
        prevZip: File?,
        newZip: File,
        outDir: File,
        cycleNumber: Int
    ): ZipDiffReport {
        if (!newZip.exists() || !newZip.name.endsWith(".zip", ignoreCase = true)) {
            return ZipDiffReport(
                humanBadge = "File mới: ${newZip.name}",
                warnings = emptyList(),
                syntaxErrors = emptyList(),
                diffTextFile = null,
                hasTruncationRisk = false
            )
        }

        val newEntries = readCodeEntries(newZip)
        val syntaxErrors = checkStaticSyntax(newEntries)
        val fileTree = buildFileTreeSummary(newEntries)
        val apiAudit = buildApiHiddenBugAudit(newEntries, outDir, cycleNumber)

        if (prevZip == null || !prevZip.exists() || !prevZip.name.endsWith(".zip", ignoreCase = true)) {
            val totalLines = newEntries.values.sumOf { it.lines().size }
            val synNote = if (syntaxErrors.isEmpty()) "Cú pháp tĩnh: Sạch" else "Phát hiện ${syntaxErrors.size} lỗi cú pháp tĩnh!"
            val apiNote = if (apiAudit.second > 0) " • ${apiAudit.second} điểm nóng API/catch" else ""
            return ZipDiffReport(
                humanBadge = "Bản gốc vòng $cycleNumber: ${newEntries.size} file code ($totalLines dòng) • $synNote$apiNote",
                warnings = emptyList(),
                syntaxErrors = syntaxErrors,
                diffTextFile = null,
                hasTruncationRisk = false,
                fileTreeSummary = fileTree,
                apiAuditFile = apiAudit.first,
                apiHotspotCount = apiAudit.second
            )
        }

        val oldEntries = readCodeEntries(prevZip)
        val added = ArrayList<String>()
        val deleted = ArrayList<String>()
        val modified = ArrayList<String>()
        val warnings = ArrayList<String>()
        var addedLinesTotal = 0
        var removedLinesTotal = 0

        val diffOut = StringBuilder()
        diffOut.append("=== BÁO CÁO SO SÁNH CODE THỰC TẾ (VÒNG $cycleNumber) ===\n")
        diffOut.append("Bản trước: ${prevZip.name} (${oldEntries.size} file code)\n")
        diffOut.append("Bản mới:   ${newZip.name} (${newEntries.size} file code)\n\n")

        for ((path, _) in oldEntries) {
            if (!newEntries.containsKey(path)) {
                deleted.add(path)
                warnings.add("Mất file cũ: $path")
            }
        }

        for ((path, newContent) in newEntries) {
            val oldContent = oldEntries[path]
            if (oldContent == null) {
                val nLines = newContent.lines().size
                added.add(path)
                addedLinesTotal += nLines
                diffOut.append("[+ FILE MỚI] $path ($nLines dòng)\n")
                diffOut.append(newContent.take(2500)).append("\n\n")
            } else if (oldContent != newContent) {
                val oldLines = oldContent.lines()
                val newLines = newContent.lines()
                val delta = newLines.size - oldLines.size
                if (delta >= 0) addedLinesTotal += delta else removedLinesTotal += (-delta)
                modified.add(path)

                if (oldLines.size >= 40 && newLines.size < (oldLines.size * 0.75)) {
                    val dropPct = (((oldLines.size - newLines.size) * 100) / oldLines.size)
                    warnings.add("Nghi cắt code cũ ở $path (giảm $dropPct%: ${oldLines.size} -> ${newLines.size} dòng)")
                }

                diffOut.append("[~ ĐÃ SỬA] $path (${oldLines.size} -> ${newLines.size} dòng)\n")
                appendCompactDiffSnippet(diffOut, oldLines, newLines)
                diffOut.append("\n")
            }
        }

        if (deleted.isNotEmpty()) {
            diffOut.append("\n[!!! FILE BỊ XÓA (${deleted.size})]\n")
            for (d in deleted) diffOut.append("- $d\n")
        }

        if (warnings.isNotEmpty()) {
            diffOut.append("\n[CẢNH BÁO CHỐNG HỎNG CODE CŨ]\n")
            for (w in warnings) diffOut.append("- $w\n")
        }

        if (syntaxErrors.isNotEmpty()) {
            diffOut.append("\n[LỖI CÚ PHÁP TĨNH PHÁT HIỆN CỤC BỘ]\n")
            for (se in syntaxErrors) diffOut.append("- $se\n")
        }

        if (!outDir.exists()) outDir.mkdirs()
        val diffFile = File(outDir, "diff_vong_${cycleNumber}_${System.currentTimeMillis()}.txt")
        diffFile.writeText(diffOut.toString().take(45_000), StandardCharsets.UTF_8)

        val riskFlag = warnings.isNotEmpty()
        val safetyText = when {
            syntaxErrors.isNotEmpty() -> "LỖI CÚ PHÁP (${syntaxErrors.size} lỗi cần vá ngay!)"
            riskFlag -> "CẢNH BÁO (${warnings.size} nghi vấn cắt/mất file cũ!)"
            else -> "An toàn — cú pháp sạch & không mất file cũ"
        }
        val badge = "Thay đổi thực tế: +${added.size} file mới, sửa ${modified.size} file, xóa ${deleted.size} file (+$addedLinesTotal/-$removedLinesTotal dòng) • $safetyText"

        return ZipDiffReport(
            humanBadge = badge,
            warnings = warnings,
            syntaxErrors = syntaxErrors,
            diffTextFile = diffFile,
            hasTruncationRisk = riskFlag,
            fileTreeSummary = fileTree,
            apiAuditFile = apiAudit.first,
            apiHotspotCount = apiAudit.second
        )
    }

    private fun checkStaticSyntax(entries: Map<String, String>): List<String> {
        val errors = ArrayList<String>()
        for ((path, content) in entries) {
            val low = path.lowercase()
            if (low.endsWith(".xml")) {
                try {
                    val parser = Xml.newPullParser()
                    parser.setInput(StringReader(content))
                    var eventType = parser.eventType
                    while (eventType != XmlPullParser.END_DOCUMENT) {
                        eventType = parser.next()
                    }
                } catch (e: Exception) {
                    val msg = e.message?.lines()?.firstOrNull()?.take(120) ?: "XML không hợp lệ"
                    errors.add("XML lỗi tại $path: $msg")
                }
            } else if (low.endsWith(".kt") || low.endsWith(".java") || low.endsWith(".dart")) {
                val seenImports = HashSet<String>()
                var openBraces = 0
                var closeBraces = 0
                for (rawLine in content.lines()) {
                    val trimmed = rawLine.trim()
                    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
                    if (trimmed.startsWith("import ")) {
                        val imp = trimmed.removeSuffix(";").trim()
                        if (!seenImports.add(imp)) {
                            errors.add("Trùng import tại $path: $imp")
                        }
                    }
                    if (trimmed.contains("TODO" + '\u0028') ||
                        trimmed.contains("NotImplementedError") ||
                        trimmed.contains("UnimplementedError") ||
                        trimmed.contains("UnsupportedOperationException")
                    ) {
                        errors.add("Còn hàm chưa viết xong (stub/TODO) tại $path: ${trimmed.take(80)}")
                    }
                    // Strip simple double-quoted string literals before counting braces
                    val stripped = trimmed.replace(Regex("\"(\\\\.|[^\"\\\\])*\""), "\"\"")
                    for (ch in stripped) {
                        if (ch == '{') openBraces++
                        else if (ch == '}') closeBraces++
                    }
                }
                if (abs(openBraces - closeBraces) > 1) {
                    errors.add("Lệch dấu ngoặc nhọn tại $path (mở=$openBraces, đóng=$closeBraces)")
                }
            }
            if (errors.size >= 12) break
        }
        return errors
    }

    private fun buildApiHiddenBugAudit(
        entries: Map<String, String>,
        outDir: File,
        cycleNumber: Int
    ): Pair<File?, Int> {
        val codeExts = setOf(".kt", ".java", ".dart", ".js", ".ts", ".py")
        val priorityHints = listOf("api", "service", "bridge", "network", "http", "repo", "client", "loader", "sync", "auth")
        val sortedPaths = entries.keys
            .filter { p -> codeExts.any { p.lowercase().endsWith(it) } }
            .sortedBy { p -> if (priorityHints.any { p.lowercase().contains(it) }) 0 else 1 }

        val sb = StringBuilder()
        sb.append("=== BÁO CÁO QUÉT ĐIỂM NÓNG LỖI NGẦM & WEB API (VÒNG $cycleNumber) ===\n")
        sb.append("Tự động trích xuất các dòng code có nguy cơ nuốt lỗi catch, giới hạn phân trang, gọi API/Cookie/CSRF hoặc hardcode tham số.\n\n")

        var totalHotspots = 0
        for (path in sortedPaths) {
            val content = entries[path] ?: continue
            val lines = content.lines()
            val fileHits = ArrayList<String>()
            for (idx in lines.indices) {
                val raw = lines[idx]
                val low = raw.trim().lowercase()
                if (low.isEmpty() || low.startsWith("//") || low.startsWith("*") || low.startsWith("/*")) continue

                val tag = when {
                    low.contains("catch") && (low.contains("{}") || low.contains("empty") || low.contains("null") || low.contains("[]") || (idx + 1 < lines.size && lines[idx + 1].trim().let { it == "\u007d" || it.startsWith("return empty") || it.startsWith("return []") || it.startsWith("return null") })) ->
                        "SILENT_CATCH"
                    low.contains("limit=") || low.contains("limit:") || low.contains("pagesize") || low.contains("per_page") ->
                        "PAGINATION_LIMIT"
                    low.contains("fetch") || low.contains("xmlhttprequest") || low.contains("httpurlconnection") ||
                        low.contains("http.get") || low.contains("http.post") || low.contains("dio.") ||
                        low.contains("evaluatejavascript") || low.contains("csrf") || low.contains("cookie") || low.contains("authorization") ->
                        "WEB_API_CALL"
                    low.contains("jsondecode") || low.contains("jsonobject") || low.contains("jsonarray") ->
                        "JSON_PARSE"
                    low.contains("caphoc =") || low.contains("hocky =") || low.contains("localhost") || low.contains("127.0.0.1") ->
                        "HARDCODED_PARAM"
                    else -> null
                }

                if (tag != null) {
                    totalHotspots++
                    val prevCtx = if (idx > 0) lines[idx - 1].trim().take(100) else ""
                    val nextCtx = if (idx + 1 < lines.size) lines[idx + 1].trim().take(100) else ""
                    fileHits.add("  L${idx + 1} [$tag]: ${raw.trim().take(150)}" +
                        (if (tag == "SILENT_CATCH" && nextCtx.isNotEmpty()) " | next: $nextCtx" else "") +
                        (if (tag == "WEB_API_CALL" && prevCtx.isNotEmpty() && prevCtx.contains("url", ignoreCase = true)) " | prev: $prevCtx" else ""))
                    if (fileHits.size >= 14) break
                }
            }
            if (fileHits.isNotEmpty()) {
                sb.append("[FILE] $path\n")
                for (h in fileHits) sb.append(h).append("\n")
                sb.append("\n")
            }
            if (sb.length >= 34_000) break
        }

        if (totalHotspots == 0) return Pair(null, 0)
        if (!outDir.exists()) outDir.mkdirs()
        val auditFile = File(outDir, "api_audit_vong_${cycleNumber}_${System.currentTimeMillis()}.txt")
        auditFile.writeText(sb.toString().take(38_000), StandardCharsets.UTF_8)
        return Pair(auditFile, totalHotspots)
    }

    private fun buildFileTreeSummary(entries: Map<String, String>): String {
        if (entries.isEmpty()) return ""
        val sb = StringBuilder()
        val sortedPaths = entries.keys.sorted()
        for ((idx, path) in sortedPaths.withIndex()) {
            if (idx >= 60) {
                sb.append("... (+").append(sortedPaths.size - 60).append(" file khác)\n")
                break
            }
            val lines = entries[path]?.lines()?.size ?: 0
            sb.append("- ").append(path).append(" (").append(lines).append(" dòng)\n")
            if (sb.length >= 2600) break
        }
        return sb.toString().trim()
    }

    private fun readCodeEntries(zipFile: File): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        try {
            ZipFile(zipFile).use { zf ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val rawName = entry.name.replace('\\', '/')
                    val normPath = if (rawName.contains('/')) rawName.substringAfter('/') else rawName
                    val low = normPath.lowercase()
                    if (CODE_EXTENSIONS.none { low.endsWith(it) }) continue
                    if (entry.size > 400_000L) continue
                    val text = zf.getInputStream(entry).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
                    result[normPath] = text
                }
            }
        } catch (_: Exception) {
            // Return whatever was parsed
        }
        return result
    }

    private fun appendCompactDiffSnippet(sb: StringBuilder, oldLines: List<String>, newLines: List<String>) {
        val oldSet = oldLines.map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()
        val newSet = newLines.map { it.trim() }.filter { it.isNotEmpty() }.toHashSet()

        var shownRemoved = 0
        for (line in oldLines) {
            val t = line.trim()
            if (t.isNotEmpty() && !newSet.contains(t)) {
                sb.append("  - ").append(line.take(160)).append("\n")
                shownRemoved++
                if (shownRemoved >= 20) break
            }
        }
        var shownAdded = 0
        for (line in newLines) {
            val t = line.trim()
            if (t.isNotEmpty() && !oldSet.contains(t)) {
                sb.append("  + ").append(line.take(160)).append("\n")
                shownAdded++
                if (shownAdded >= 30) break
            }
        }
    }
}
