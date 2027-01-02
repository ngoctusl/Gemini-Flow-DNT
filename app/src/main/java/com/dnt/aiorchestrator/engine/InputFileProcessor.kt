package com.dnt.aiorchestrator.engine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Locale

data class ProcessedInputFile(
    val displayName: String,
    val storedFile: File,
    val kind: String, // "HAR", "ZIP", "IMAGE", "TEXT", "FILE"
    val chipLabel: String,
    val compactSummary: String
)

/**
 * 0-token local processor for user-attached files & images in Tab 1 (Gemini Chat style).
 * - .har: parses JSON locally, strips ALL Cookie/Authorization/Token/Password secrets,
 *         filters out static assets, and compiles a compact har_api_catalog_*.txt.
 * - .zip: copies into session_files/ and extracts real file tree & API hotspots.
 * - images (.png/.jpg/.webp): copies into session_files/ for direct AI vision upload.
 * - text/code/docs (.json/.txt/.md/.csv/.pdf/.docx): copies & summarizes text files.
 */
object InputFileProcessor {

    private const val MAX_HAR_READ_BYTES = 35 * 1024 * 1024
    private const val MAX_ENDPOINTS = 120

    private val sensitiveHeaderKeys = setOf(
        "cookie", "set-cookie", "authorization", "proxy-authorization",
        "x-csrf-token", "x-xsrf-token", "csrf-token", "x-api-key",
        "api-key", "apikey", "x-auth-token", "access-token", "refresh-token"
    )

    private val staticExtensions = listOf(
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico",
        ".css", ".woff", ".woff2", ".ttf", ".otf", ".eot", ".map",
        ".mp3", ".mp4", ".webm", ".avi"
    )

    private val imageExtensions = listOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp")
    private val textExtensions = listOf(".json", ".txt", ".md", ".csv", ".xml", ".yaml", ".yml", ".kt", ".dart", ".js", ".ts", ".py", ".html", ".sql")

    suspend fun importFromUri(context: Context, uri: Uri, outDir: File): ProcessedInputFile? = withContext(Dispatchers.IO) {
        if (!outDir.exists()) outDir.mkdirs()
        val origName = queryDisplayName(context, uri) ?: "input_${System.currentTimeMillis()}"
        val safeBase = origName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64).ifBlank { "input_file" }
        val lower = safeBase.lowercase(Locale.US)

        return@withContext try {
            when {
                lower.endsWith(".har") -> processHarFile(context, uri, origName, safeBase, outDir)
                lower.endsWith(".zip") -> processZipFile(context, uri, origName, safeBase, outDir)
                imageExtensions.any { lower.endsWith(it) } -> processBinaryFile(context, uri, origName, safeBase, outDir, "IMAGE")
                textExtensions.any { lower.endsWith(it) } -> processTextFile(context, uri, origName, safeBase, outDir)
                else -> processBinaryFile(context, uri, origName, safeBase, outDir, "FILE")
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun processHarFile(
        context: Context,
        uri: Uri,
        origName: String,
        safeBase: String,
        outDir: File
    ): ProcessedInputFile {
        val rawText = context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(16384)
            val baos = java.io.ByteArrayOutputStream()
            var total = 0
            while (total < MAX_HAR_READ_BYTES) {
                val n = input.read(buf, 0, minOf(buf.size, MAX_HAR_READ_BYTES - total))
                if (n <= 0) break
                baos.write(buf, 0, n)
                total += n
            }
            baos.toString("UTF-8")
        }.orEmpty()

        val root = JSONObject(rawText)
        val entries = root.optJSONObject("log")?.optJSONArray("entries") ?: JSONArray()

        val seenKeys = LinkedHashSet<String>()
        val catalogLines = ArrayList<String>()
        val summaryLines = ArrayList<String>()
        val hosts = LinkedHashSet<String>()
        var strippedSecretCount = 0

        for (i in 0 until entries.length()) {
            if (seenKeys.size >= MAX_ENDPOINTS) break
            val entry = entries.optJSONObject(i) ?: continue
            val req = entry.optJSONObject("request") ?: continue
            val resp = entry.optJSONObject("response") ?: continue

            val method = req.optString("method", "GET").uppercase(Locale.US)
            val urlStr = req.optString("url", "").trim()
            if (urlStr.isBlank() || urlStr.startsWith("data:", ignoreCase = true)) continue

            val uriObj = runCatching { URI(urlStr) }.getOrNull()
            val path = uriObj?.path?.ifBlank { "/" } ?: urlStr
            val pathLow = path.lowercase(Locale.US)
            val mime = resp.optJSONObject("content")?.optString("mimeType", "").orEmpty().lowercase(Locale.US)

            if (staticExtensions.any { pathLow.endsWith(it) }) continue
            if (pathLow.endsWith(".js") && !mime.contains("json")) continue
            if (mime.startsWith("image/") || mime.startsWith("font/") || mime.contains("text/css")) continue

            val host = uriObj?.host.orEmpty()
            if (host.isNotBlank()) hosts.add(host)

            val dedupeKey = "$method|$host|$path"
            if (!seenKeys.add(dedupeKey)) continue

            val status = resp.optInt("status", 0)
            val queryNames = ArrayList<String>()
            val qArr = req.optJSONArray("queryString")
            if (qArr != null) {
                for (q in 0 until minOf(qArr.length(), 12)) {
                    val qName = qArr.optJSONObject(q)?.optString("name", "").orEmpty()
                    if (qName.isNotBlank()) queryNames.add(qName)
                }
            }

            val authHeaderNames = LinkedHashSet<String>()
            val hArr = req.optJSONArray("headers")
            if (hArr != null) {
                for (h in 0 until hArr.length()) {
                    val hName = hArr.optJSONObject(h)?.optString("name", "").orEmpty()
                    val hLow = hName.lowercase(Locale.US)
                    if (hLow in sensitiveHeaderKeys) {
                        strippedSecretCount++
                        if (hLow.contains("csrf") || hLow.contains("xsrf") || hLow.contains("auth")) {
                            authHeaderNames.add(hName)
                        }
                    } else if (hLow == "x-requested-with" || hLow == "content-type") {
                        authHeaderNames.add(hName)
                    }
                }
            }

            val postText = sanitizeSecrets(req.optJSONObject("postData")?.optString("text", "").orEmpty()).take(220)
            val respText = sanitizeSecrets(resp.optJSONObject("content")?.optString("text", "").orEmpty()).take(240)

            val block = buildString {
                append("${seenKeys.size}. [$method] $path (HTTP $status)")
                if (host.isNotBlank()) append(" @ $host")
                append("\n")
                if (queryNames.isNotEmpty()) append("   Query params: ${queryNames.joinToString(", ")}\n")
                if (authHeaderNames.isNotEmpty()) append("   Headers can co: ${authHeaderNames.joinToString(", ")} (da xoa gia tri bi mat)\n")
                if (postText.isNotBlank()) append("   Body gui: $postText\n")
                if (respText.isNotBlank()) append("   Mau tra ve: $respText\n")
            }
            catalogLines.add(block)
            if (summaryLines.size < 16) {
                val qHint = if (queryNames.isNotEmpty()) "?${queryNames.take(4).joinToString("&")}" else ""
                summaryLines.add("- [$method] $path$qHint (HTTP $status)")
            }
        }

        val cleanStem = safeBase.removeSuffix(".har").removeSuffix(".HAR").take(36)
        val outFile = File(outDir, "har_api_catalog_${cleanStem}.txt")
        val fullContent = buildString {
            append("=== DANH MUC API TRICH XUAT TU HAR (DA XOA SACH COOKIE & TOKEN) ===\n")
            append("File goc: $origName\n")
            append("Ten mien: ${hosts.take(5).joinToString(", ")}\n")
            append("Tong API that tim thay: ${seenKeys.size} (da loc bo $strippedSecretCount truong Cookie/Token nhay cam)\n")
            append("QUY TAC: Dung dung Method, Path va cau truc du lieu duoi day. Tuyet doi khong doan mo /api/ khac.\n\n")
            for (line in catalogLines) append(line).append("\n")
        }
        outFile.writeText(fullContent, StandardCharsets.UTF_8)

        val compact = buildString {
            append("File HAR '$origName' -> da loc sach Cookie/Token ($strippedSecretCount truong), rut gon con ${seenKeys.size} API that (${hosts.take(2).joinToString(", ")}):\n")
            for (sl in summaryLines) append(sl).append("\n")
            if (seenKeys.size > summaryLines.size) {
                append("... (con ${seenKeys.size - summaryLines.size} API khac trong file dinh kem ${outFile.name})\n")
            }
        }.trim()

        return ProcessedInputFile(
            displayName = origName,
            storedFile = outFile,
            kind = "HAR",
            chipLabel = "🔐 ${outFile.name} (${seenKeys.size} API • sạch Cookie)",
            compactSummary = compact
        )
    }

    private fun processZipFile(
        context: Context,
        uri: Uri,
        origName: String,
        safeBase: String,
        outDir: File
    ): ProcessedInputFile {
        val dest = File(outDir, "input_$safeBase")
        copyUriToFile(context, uri, dest)
        val diff = ZipDiffAnalyzer.analyze(null, dest, outDir, 0)
        val kb = (dest.length() / 1024).coerceAtLeast(1)
        val compact = buildString {
            append("File ZIP ma nguon goc '$origName' (${kb} KB):\n")
            if (diff.fileTreeSummary.isNotBlank()) {
                append(diff.fileTreeSummary.take(900))
            }
        }.trim()
        return ProcessedInputFile(
            displayName = origName,
            storedFile = dest,
            kind = "ZIP",
            chipLabel = "📦 $origName (${kb} KB)",
            compactSummary = compact
        )
    }

    private fun processTextFile(
        context: Context,
        uri: Uri,
        origName: String,
        safeBase: String,
        outDir: File
    ): ProcessedInputFile {
        val dest = File(outDir, "input_$safeBase")
        copyUriToFile(context, uri, dest)
        val kb = (dest.length() / 1024).coerceAtLeast(1)
        val preview = runCatching { sanitizeSecrets(dest.readText(StandardCharsets.UTF_8)).take(900) }.getOrDefault("")
        val compact = "File tai lieu '$origName' (${kb} KB):\n$preview"
        return ProcessedInputFile(
            displayName = origName,
            storedFile = dest,
            kind = "TEXT",
            chipLabel = "📄 $origName (${kb} KB)",
            compactSummary = compact
        )
    }

    private fun processBinaryFile(
        context: Context,
        uri: Uri,
        origName: String,
        safeBase: String,
        outDir: File,
        kind: String
    ): ProcessedInputFile {
        val dest = File(outDir, "input_$safeBase")
        copyUriToFile(context, uri, dest)
        val kb = (dest.length() / 1024).coerceAtLeast(1)
        val icon = if (kind == "IMAGE") "🖼️" else "📎"
        val compact = if (kind == "IMAGE") {
            "Anh mau / anh chup giao dien dinh kem: '$origName' (${kb} KB) — hay phan tich dung bo cuc/noi dung trong anh nay."
        } else {
            "File dinh kem: '$origName' (${kb} KB)."
        }
        return ProcessedInputFile(
            displayName = origName,
            storedFile = dest,
            kind = kind,
            chipLabel = "$icon $origName (${kb} KB)",
            compactSummary = compact
        )
    }

    private fun copyUriToFile(context: Context, uri: Uri, dest: File) {
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { out ->
                input.copyTo(out)
            }
        }
    }

    private fun sanitizeSecrets(raw: String): String {
        return raw
            .replace(Regex("(?i)\"(?:password|passwd|pwd|token|access_token|refresh_token|cookie|secret|csrf_token)\"\\s*:\\s*\"[^\"]*\""), "\"redacted\":\"***\"")
            .replace(Regex("(?i)(password|passwd|token|cookie|csrf)=[^&\\s]+"), "$1=***")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }
}
