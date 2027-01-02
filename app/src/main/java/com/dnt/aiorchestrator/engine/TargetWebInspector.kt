package com.dnt.aiorchestrator.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale

data class TargetWebMapResult(
    val mapFile: File,
    val compactSummary: String,
    val inspectedUrls: List<String>,
    val discoveredApiCount: Int,
    val discoveredRouteCount: Int
)

/**
 * 0-token local inspector that fetches any web URL(s) pasted in the user's goal
 * and extracts real navigation routes, forms/inputs, tech stack/font hints,
 * and discovered JS/API endpoints into target_web_map.txt before Round 1.
 */
object TargetWebInspector {

    private const val MAX_HTML_BYTES = 260_000
    private const val MAX_JS_BYTES = 300_000
    private const val CONNECT_TIMEOUT_MS = 9_000
    private const val READ_TIMEOUT_MS = 9_000
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val urlRegex = Regex("""(?i)\bhttps?://[^\s<>"']+""")
    private val titleRegex = Regex("""(?is)<title[^>]*>(.*?)</title>""")
    private val metaDescRegex = Regex("""(?is)<meta[^>]+name=["']description["'][^>]+content=["']([^"']+)["']""")
    private val linkRegex = Regex("""(?is)<a\s[^>]*href=["']([^"'#][^"']*)["'][^>]*>(.*?)</a>""")
    private val formRegex = Regex("""(?is)<form\s[^>]*>""")
    private val inputRegex = Regex("""(?is)<(?:input|textarea|select)\s[^>]*>""")
    private val buttonRegex = Regex("""(?is)<button[^>]*>(.*?)</button>""")
    private val scriptSrcRegex = Regex("""(?is)<script\s[^>]*src=["']([^"']+)["']""")
    private val fontHintRegex = Regex("""(?i)([A-Za-z0-9_./-]+\.(?:ttf|otf|woff2|woff))""")
    private val apiPathRegex = Regex("""["'](/(?:api|v[0-9]+|graphql|ocr|dict|dictionary|tu-dien|translate|dich|convert|phien-am|upload|search|auth|service)[A-Za-z0-9_./?=&:-]*)["']""")
    private val fetchCallRegex = Regex("""(?i)(?:fetch|axios\.(?:get|post|put|delete|patch))\s*\(\s*["']([^"']{2,140})["']""")

    fun extractUrlsFromPrompt(prompt: String): List<String> {
        val found = LinkedHashSet<String>()
        for (m in urlRegex.findAll(prompt)) {
            var raw = m.value.trim()
            while (raw.isNotEmpty() && raw.last() in charArrayOf('.', ',', ';', ':', '!', '?', '\u0029', ']', '\u007d', '"', '\'')) {
                raw = raw.dropLast(1)
            }
            if (raw.startsWith("http://", ignoreCase = true)) {
                raw = "http://" + raw.substring(7)
            } else if (raw.startsWith("https://", ignoreCase = true)) {
                raw = "https://" + raw.substring(8)
            }
            if (raw.length > 10) {
                found.add(raw)
            }
            if (found.size >= 2) break
        }
        return found.toList()
    }

    suspend fun inspectUrlsInPrompt(prompt: String, outDir: File): TargetWebMapResult? = withContext(Dispatchers.IO) {
        val urls = extractUrlsFromPrompt(prompt)
        if (urls.isEmpty()) return@withContext null

        val fullReport = StringBuilder()
        val summarySb = StringBuilder()
        var totalApis = 0
        var totalRoutes = 0
        val inspected = ArrayList<String>()

        fullReport.append("=== BẢN ĐỒ CẤU TRÚC WEB & API MỤC TIÊU (SOI THỰC TẾ 0-TOKEN) ===\n")
        fullReport.append("Mục tiêu: Ngăn AI đoán mò URL API hoặc hiểu sai cấu trúc trang web người dùng dán vào.\n\n")

        for (targetUrl in urls) {
            val html = fetchText(targetUrl, MAX_HTML_BYTES)
            if (html.isNullOrBlank()) {
                fullReport.append("## URL: $targetUrl\n")
                fullReport.append("- Không tải được HTML trực tiếp (có thể bị chặn bot/CORS hoặc cần đăng nhập).\n")
                fullReport.append("- CHỈ DẪN BẮT BUỘC: Không đoán mò REST API. Dùng WebView Bridge tải trực tiếp trang này và bắt dữ liệu qua DOM/Network.\n\n")
                summarySb.append("URL $targetUrl: không tải được HTML tĩnh -> BẮT BUỘC dùng WebView Bridge, cấm đoán mò /api/.\n")
                continue
            }

            inspected.add(targetUrl)
            val baseUri = runCatching { URI(targetUrl) }.getOrNull()
            val originHost = baseUri?.host?.lowercase(Locale.US).orEmpty()

            val title = stripTags(titleRegex.find(html)?.groupValues?.getOrNull(1).orEmpty()).take(120)
            val desc = stripTags(metaDescRegex.find(html)?.groupValues?.getOrNull(1).orEmpty()).take(180)

            // 1. Sibling routes on same domain
            val routes = LinkedHashMap<String, String>()
            for (m in linkRegex.findAll(html)) {
                val href = m.groupValues[1].trim()
                val label = stripTags(m.groupValues[2]).take(48)
                val resolvedPath = resolveSameOriginPath(baseUri, originHost, href) ?: continue
                if (resolvedPath !in routes) {
                    routes[resolvedPath] = label
                }
                if (routes.size >= 20) break
            }
            totalRoutes += routes.size

            // 2. Forms, inputs & buttons
            val forms = formRegex.findAll(html).map { m ->
                val tag = m.value
                val action = extractAttr(tag, "action").ifBlank { "(inline)" }
                val method = extractAttr(tag, "method").ifBlank { "GET" }.uppercase(Locale.US)
                "$method $action"
            }.distinct().take(8).toList()

            val inputs = inputRegex.findAll(html).map { m ->
                val tag = m.value
                val type = extractAttr(tag, "type").ifBlank { "text" }
                val name = extractAttr(tag, "name").ifBlank { extractAttr(tag, "id") }
                val ph = extractAttr(tag, "placeholder").take(40)
                buildString {
                    append(type)
                    if (name.isNotBlank()) append(" name=$name")
                    if (ph.isNotBlank()) append(" hint='$ph'")
                }
            }.distinct().take(12).toList()

            val buttons = buttonRegex.findAll(html)
                .map { stripTags(it.groupValues[1]).take(40) }
                .filter { it.isNotBlank() }
                .distinct()
                .take(12)
                .toList()

            // 3. Tech stack & font hints
            val techHints = ArrayList<String>()
            if (html.contains("__NEXT_DATA__") || html.contains("/_next/")) techHints.add("Next.js SPA/SSR")
            if (html.contains("__NUXT__") || html.contains("/_nuxt/")) techHints.add("Nuxt.js")
            if (html.contains("vite", ignoreCase = true)) techHints.add("Vite SPA")
            if (html.contains("multipart/form-data", ignoreCase = true) || html.contains("type=\"file\"", ignoreCase = true)) techHints.add("Hỗ trợ Upload file/ảnh")
            if (html.contains("csrf", ignoreCase = true)) techHints.add("Có CSRF token")
            val fonts = fontHintRegex.findAll(html).map { it.groupValues[1] }.distinct().take(5).toList()

            // 4. Scan HTML + up to 3 same-origin JS bundles for real API endpoints
            val discoveredApis = LinkedHashSet<String>()
            collectApiPaths(html, discoveredApis)

            val scriptUrls = scriptSrcRegex.findAll(html)
                .map { it.groupValues[1].trim() }
                .mapNotNull { resolveSameOriginUrl(baseUri, originHost, it) }
                .filter { u ->
                    val low = u.lowercase(Locale.US)
                    !low.contains("gtag") && !low.contains("analytics") && !low.contains("clarity") && !low.contains("cloudflare")
                }
                .distinct()
                .take(3)
                .toList()

            for (jsUrl in scriptUrls) {
                val jsText = fetchText(jsUrl, MAX_JS_BYTES) ?: continue
                collectApiPaths(jsText, discoveredApis)
                if (discoveredApis.size >= 35) break
            }
            totalApis += discoveredApis.size

            // Write full detailed report
            fullReport.append("## URL: $targetUrl\n")
            if (title.isNotBlank()) fullReport.append("- Tiêu đề: $title\n")
            if (desc.isNotBlank()) fullReport.append("- Mô tả: $desc\n")
            if (techHints.isNotEmpty()) fullReport.append("- Công nghệ phát hiện: ${techHints.joinToString(", ")}\n")
            if (fonts.isNotEmpty()) fullReport.append("- Font chữ phát hiện: ${fonts.joinToString(", ")}\n")

            if (routes.isNotEmpty()) {
                fullReport.append("\n### Các trang / phân hệ cùng tên miền (${routes.size}):\n")
                for ((path, label) in routes) {
                    val lbl = if (label.isNotBlank()) " — $label" else ""
                    fullReport.append("- $path$lbl\n")
                }
            }
            if (forms.isNotEmpty() || inputs.isNotEmpty() || buttons.isNotEmpty()) {
                fullReport.append("\n### Form, ô nhập & nút bấm chính:\n")
                for (f in forms) fullReport.append("- Form: $f\n")
                for (inp in inputs) fullReport.append("- Input: $inp\n")
                if (buttons.isNotEmpty()) fullReport.append("- Nút bấm: ${buttons.joinToString(" | ")}\n")
            }
            if (discoveredApis.isNotEmpty()) {
                fullReport.append("\n### Endpoint API thực tế tìm thấy trong HTML/JS (${discoveredApis.size}):\n")
                for (ep in discoveredApis) fullReport.append("- $ep\n")
            } else {
                fullReport.append("\n### Endpoint API: Không thấy REST endpoint tĩnh công khai trong HTML/JS đầu.\n")
                fullReport.append("=> KHUYẾN NGHỊ BẮT BUỘC: Dùng WebView Bridge mở trực tiếp trang web + bắt kết quả DOM/Network hoặc hỗ trợ nhập/xuất file, TUYỆT ĐỐI KHÔNG tự bịa đường dẫn /api/.\n")
            }
            fullReport.append("\n")

            // Compact summary for prompt injection
            summarySb.append("- Trang: $targetUrl")
            if (title.isNotBlank()) summarySb.append(" ($title)")
            summarySb.append("\n")
            if (techHints.isNotEmpty()) summarySb.append("  Công nghệ: ${techHints.joinToString(", ")}\n")
            if (routes.isNotEmpty()) {
                val topRoutes = routes.entries.take(8).joinToString(", ") { e ->
                    if (e.value.isNotBlank()) "${e.key} [${e.value.take(22)}]" else e.key
                }
                summarySb.append("  Phân hệ cùng web: $topRoutes\n")
            }
            if (discoveredApis.isNotEmpty()) {
                summarySb.append("  API thật phát hiện (${discoveredApis.size}): ${discoveredApis.take(10).joinToString(", ")}\n")
            } else {
                summarySb.append("  API thật: Chưa thấy endpoint REST tĩnh -> BẮT BUỘC ưu tiên WebView Bridge / DOM Extractor hoặc xuất-nhập file, CẤM đoán mò /api/.\n")
            }
            if (fonts.isNotEmpty()) {
                summarySb.append("  Font web: ${fonts.take(3).joinToString(", ")}\n")
            }
        }

        if (!outDir.exists()) outDir.mkdirs()
        val outFile = File(outDir, "target_web_map.txt")
        outFile.writeText(fullReport.toString(), StandardCharsets.UTF_8)

        TargetWebMapResult(
            mapFile = outFile,
            compactSummary = summarySb.toString().trim().take(1400),
            inspectedUrls = inspected,
            discoveredApiCount = totalApis,
            discoveredRouteCount = totalRoutes
        )
    }

    private fun collectApiPaths(text: String, out: LinkedHashSet<String>) {
        for (m in apiPathRegex.findAll(text)) {
            val ep = m.groupValues[1].trim()
            if (ep.length in 4..120 && !ep.endsWith(".png") && !ep.endsWith(".jpg") && !ep.endsWith(".svg") && !ep.endsWith(".css")) {
                out.add(ep)
            }
            if (out.size >= 35) return
        }
        for (m in fetchCallRegex.findAll(text)) {
            val ep = m.groupValues[1].trim()
            if (ep.length in 3..130 && (ep.startsWith("/") || ep.startsWith("http"))) {
                out.add(ep)
            }
            if (out.size >= 35) return
        }
    }

    private fun fetchText(urlStr: String, maxBytes: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/javascript,*/*;q=0.8")
            }
            val code = conn.responseCode
            if (code !in 200..399) return null
            conn.inputStream.use { input ->
                val buf = ByteArray(8192)
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                while (total < maxBytes) {
                    val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
                out.toString("UTF-8")
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun resolveSameOriginPath(baseUri: URI?, originHost: String, href: String): String? {
        if (href.startsWith("javascript:", ignoreCase = true) || href.startsWith("mailto:", ignoreCase = true) || href.startsWith("tel:", ignoreCase = true)) {
            return null
        }
        return try {
            val resolved = if (baseUri != null) baseUri.resolve(href) else URI(href)
            val host = resolved.host?.lowercase(Locale.US).orEmpty()
            if (originHost.isNotEmpty() && host.isNotEmpty() && host != originHost) return null
            val path = resolved.path?.ifBlank { "/" } ?: "/"
            if (path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".ico") || path.endsWith(".css")) return null
            path
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveSameOriginUrl(baseUri: URI?, originHost: String, src: String): String? {
        return try {
            val resolved = if (baseUri != null) baseUri.resolve(src) else URI(src)
            val host = resolved.host?.lowercase(Locale.US).orEmpty()
            if (originHost.isNotEmpty() && host.isNotEmpty() && host != originHost) return null
            val str = resolved.toString()
            if (str.startsWith("http://") || str.startsWith("https://")) str else null
        } catch (_: Exception) {
            null
        }
    }

    private fun extractAttr(tag: String, attrName: String): String {
        val r = Regex("""(?i)\b$attrName\s*=\s*["']([^"']*)["']""")
        return r.find(tag)?.groupValues?.getOrNull(1)?.trim().orEmpty()
    }

    private fun stripTags(raw: String): String {
        return raw
            .replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&")
            .replace("&nbsp;", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
