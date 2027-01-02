package com.dnt.aiorchestrator.web

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.util.Base64
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.dnt.aiorchestrator.model.AiSlot
import com.dnt.aiorchestrator.model.PreferredGeminiModel
import com.dnt.aiorchestrator.model.PreferredWebMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class AiWebBridge(
    private val context: Context,
    private val onLog: (String) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val webViews = LinkedHashMap<AiSlot, WebView>()
    private val pendingReplies = LinkedHashMap<AiSlot, CompletableDeferred<String>>()
    private val pendingReadyChecks = LinkedHashMap<AiSlot, CompletableDeferred<Boolean>>()
    private val pendingUploadFile = LinkedHashMap<AiSlot, File>()
    private val lastFileBySlot = LinkedHashMap<AiSlot, File>()
    private val ioExecutor = Executors.newCachedThreadPool()

    @Volatile
    private var latestCapturedFile: File? = null

    fun getLatestCapturedFile(): File? = latestCapturedFile

    fun setRollbackFile(file: File) {
        if (file.exists()) {
            latestCapturedFile = file
            onLog("[HỆ THỐNG] Đã chọn bản khôi phục làm gốc: ${file.name}")
        }
    }

    fun getSessionFilesDir(): File {
        val dir = File(context.filesDir, "session_files")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun listSessionZipFiles(): List<File> {
        val dir = File(context.filesDir, "session_files")
        if (!dir.exists()) return emptyList()
        return (dir.listFiles() ?: emptyArray())
            .filter { it.isFile && (it.name.endsWith(".zip", ignoreCase = true) || it.name.startsWith("diff_vong_") || it.name.startsWith("api_audit_vong_") || it.name.startsWith("target_web_map") || it.name.startsWith("har_api_catalog_") || it.name.startsWith("input_") || it.name.startsWith("specialists_vong_") || it.name.startsWith("coder_task_vong_")) }
            .sortedByDescending { it.lastModified() }
            .take(20)
    }

    fun getLastFileForSlot(slot: AiSlot): File? = lastFileBySlot[slot]

    suspend fun getCurrentUrlsMap(slots: List<AiSlot>): Map<String, String> {
        val deferred = CompletableDeferred<Map<String, String>>()
        mainHandler.post {
            val map = LinkedHashMap<String, String>()
            for (s in slots) {
                val u = webViews[s]?.url?.trim()
                if (!u.isNullOrEmpty() && u != "about:blank") {
                    map[s.name] = u
                }
            }
            deferred.complete(map)
        }
        return withTimeoutOrNull(2500L) { deferred.await() } ?: emptyMap()
    }

    suspend fun getCurrentUrl(slot: AiSlot): String {
        val deferred = CompletableDeferred<String>()
        mainHandler.post {
            deferred.complete(webViews[slot]?.url?.trim().orEmpty())
        }
        return withTimeoutOrNull(2000L) { deferred.await() }.orEmpty()
    }

    suspend fun isOnExistingChatUrl(slot: AiSlot): Boolean {
        val u = getCurrentUrl(slot)
        if (u.isBlank() || u == "about:blank") return false
        val low = u.lowercase()
        return Regex("gemini\\.google\\.com/(?:u/\\d+/)?app/[a-z0-9_-]{4,}").containsMatchIn(low) ||
            low.contains("gemini.google.com/gem/") ||
            low.contains("chatgpt.com/c/") ||
            low.contains("claude.ai/chat/") ||
            low.contains("deepseek.com/a/chat/s/")
    }

    suspend fun tryCaptureLatestFileFromReply(slot: AiSlot): File? {
        val wv = webViews[slot] ?: return latestCapturedFile
        val beforeTs = latestCapturedFile?.lastModified() ?: 0L
        val js = """
            (function() {
              try {
                var nodes = document.querySelectorAll('model-response, message-content, [data-message-author-role="assistant"], .markdown');
                var scope = nodes.length > 0 ? nodes[nodes.length - 1] : document;
                var candidates = scope.querySelectorAll('a[download], a[href*=".zip"], a[href*="/download"], button, [role="button"]');
                for (var i = candidates.length - 1; i >= 0; i--) {
                  var el = candidates[i];
                  var txt = ((el.innerText || el.getAttribute('aria-label') || el.getAttribute('title') || '')).toLowerCase();
                  var href = (el.getAttribute('href') || '').toLowerCase();
                  var isFile = el.hasAttribute('download') ||
                    href.indexOf('.zip') >= 0 || href.indexOf('download') >= 0 ||
                    txt.indexOf('.zip') >= 0 || txt.indexOf('.kt') >= 0 || txt.indexOf('.dart') >= 0 ||
                    txt.indexOf('.py') >= 0 || txt.indexOf('.html') >= 0 || txt.indexOf('tải xuống') >= 0 ||
                    txt.indexOf('download') >= 0;
                  if (isFile && el.offsetParent !== null) {
                    el.click();
                    AndroidAiBridge.onStatus('Đã tự bấm tải file từ phản hồi: ' + (txt || href).slice(0, 60));
                    return;
                  }
                }
              } catch (e) {}
            })();
        """.trimIndent()
        mainHandler.post { wv.evaluateJavascript(js, null) }
        for (i in 1..9) {
            delay(500L)
            val cur = latestCapturedFile
            if (cur != null && cur.lastModified() > beforeTs && cur.length() > 0) {
                return cur
            }
        }
        return latestCapturedFile
    }

    fun isMultiProfileSupported(): Boolean {
        return WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun createOrGetWebView(slot: AiSlot, initialUrl: String): WebView {
        webViews[slot]?.let { return it }

        val wv = WebView(context).apply {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                WebViewCompat.setProfile(this, slot.profileName)
                val profile = WebViewCompat.getProfile(this)
                profile.cookieManager.setAcceptCookie(true)
                profile.cookieManager.setAcceptThirdPartyCookies(this, true)
            } else {
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            }

            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadsImagesAutomatically = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = true

            val rawUa = settings.userAgentString ?: ""
            settings.userAgentString = rawUa
                .replace("; wv", "")
                .replace("Version/4.0 ", "")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    try {
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) && view != null) {
                            WebViewCompat.getProfile(view).cookieManager.flush()
                        } else {
                            CookieManager.getInstance().flush()
                        }
                    } catch (_: Exception) {}
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    val fileToUpload = pendingUploadFile.remove(slot)
                    if (fileToUpload != null && fileToUpload.exists() && filePathCallback != null) {
                        filePathCallback.onReceiveValue(arrayOf(Uri.fromFile(fileToUpload)))
                        onLog("[${slot.shortLabel}] Đã tự động nạp file đính kèm: ${fileToUpload.name}")
                        return true
                    }
                    return super.onShowFileChooser(webView, filePathCallback, fileChooserParams)
                }
            }
            setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    val cookieStr = try {
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                            WebViewCompat.getProfile(this).cookieManager.getCookie(url)
                        } else {
                            CookieManager.getInstance().getCookie(url)
                        }
                    } catch (_: Exception) {
                        null
                    }
                    downloadFileSilently(slot, url, userAgent, contentDisposition, mimeType, cookieStr)
                }
            }
            addJavascriptInterface(JsCallback(slot), "AndroidAiBridge")
            loadUrl(initialUrl)
        }

        webViews[slot] = wv
        return wv
    }

    suspend fun openFreshNewChat(
        slot: AiSlot,
        baseUrl: String,
        preferredModel: PreferredGeminiModel = PreferredGeminiModel.DEFAULT,
        preferredWebMode: PreferredWebMode = PreferredWebMode.DEFAULT
    ): Boolean {
        val wv = webViews[slot] ?: return false
        val cleanUrl = normalizeNewChatUrl(baseUrl)
        onLog("[${slot.shortLabel}] Đang mở cuộc trò chuyện mới ($cleanUrl)...")
        mainHandler.post {
            wv.loadUrl(cleanUrl)
        }
        delay(2200L)

        var ready = false
        for (attempt in 1..10) {
            if (checkInputReady(slot)) {
                ready = true
                break
            }
            delay(1400L)
        }

        if (ready && (preferredModel != PreferredGeminiModel.DEFAULT || preferredWebMode != PreferredWebMode.DEFAULT)) {
            applyPreferredModelAndMode(slot, preferredModel, preferredWebMode)
            delay(1400L)
        }
        onLog("[${slot.shortLabel}] ${if (ready) "Đã sẵn sàng!" else "Tải hơi chậm, tiếp tục thử gửi lệnh."}")
        return ready
    }

    fun applyPreferredModelAndMode(
        slot: AiSlot,
        model: PreferredGeminiModel,
        mode: PreferredWebMode
    ) {
        val wv = webViews[slot] ?: return
        if (model == PreferredGeminiModel.DEFAULT && mode == PreferredWebMode.DEFAULT) return
        val modelKw = JSONObject.quote(model.jsKeyword)
        val modeKws = JSONObject.quote(mode.jsKeywords)
        val js = """
            (function() {
              try {
                function isVisible(el) {
                  if (!el) return false;
                  var r = el.getBoundingClientRect();
                  return r.width > 0 && r.height > 0;
                }
                function getLabel(el) {
                  return ((el.innerText || el.textContent || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.getAttribute('title') || '')).toLowerCase().trim();
                }

                // Step 1: Toggle interaction mode (Chat / Task / Canvas) if configured
                var modeRaw = ($modeKws).toLowerCase().trim();
                if (modeRaw) {
                  var modeTokens = modeRaw.split('|');
                  var modeBtns = document.querySelectorAll('button, [role="button"], [role="tab"], [role="radio"]');
                  for (var m = 0; m < modeBtns.length; m++) {
                    var mb = modeBtns[m];
                    if (!isVisible(mb)) continue;
                    var mtxt = getLabel(mb);
                    if (mtxt.length > 48) continue;
                    var matchedMode = false;
                    for (var t = 0; t < modeTokens.length; t++) {
                      if (modeTokens[t] && mtxt.indexOf(modeTokens[t]) >= 0) {
                        matchedMode = true;
                        break;
                      }
                    }
                    if (matchedMode) {
                      var alreadyOn = mb.getAttribute('aria-pressed') === 'true' ||
                        mb.getAttribute('aria-selected') === 'true' ||
                        mb.getAttribute('aria-checked') === 'true';
                      if (!alreadyOn) {
                        mb.click();
                        AndroidAiBridge.onStatus('Đã tự bật chế độ: ' + modeTokens[0]);
                      }
                      break;
                    }
                  }
                }

                // Step 2: Select Gemini model (Neon / Helium / Argon / Carbon) via 2-step dropdown
                var targetModel = ($modelKw).toLowerCase().trim();
                if (!targetModel) return;

                var pickerHints = ['helium', 'neon', 'argon', 'carbon', 'flash', 'pro', 'thinking', 'model', 'mô hình', 'chọn mô hình'];
                var allBtns = document.querySelectorAll('button, [role="button"]');
                var pickerBtn = null;
                for (var i = 0; i < allBtns.length; i++) {
                  var b = allBtns[i];
                  if (!isVisible(b)) continue;
                  var txt = getLabel(b);
                  if (txt.length === 0 || txt.length > 60) continue;
                  var looksLikePicker = false;
                  for (var h = 0; h < pickerHints.length; h++) {
                    if (txt.indexOf(pickerHints[h]) >= 0) {
                      looksLikePicker = true;
                      break;
                    }
                  }
                  if (looksLikePicker) {
                    if (txt.indexOf(targetModel) >= 0 && b.getAttribute('aria-haspopup')) {
                      AndroidAiBridge.onStatus('Đang dùng sẵn model ' + ($modelKw));
                      return;
                    }
                    pickerBtn = b;
                    if (b.getAttribute('aria-haspopup') || txt.indexOf('model') >= 0 || txt.indexOf('mô hình') >= 0) {
                      break;
                    }
                  }
                }

                if (pickerBtn) {
                  var currentText = getLabel(pickerBtn);
                  if (currentText.indexOf(targetModel) >= 0) {
                    AndroidAiBridge.onStatus('Đang dùng sẵn model ' + ($modelKw));
                    return;
                  }
                  pickerBtn.click();
                  setTimeout(function() {
                    try {
                      var items = document.querySelectorAll('[role="menuitem"], [role="option"], [role="menuitemradio"], button, li, div[tabindex]');
                      for (var k = 0; k < items.length; k++) {
                        var item = items[k];
                        if (!isVisible(item) || item === pickerBtn) continue;
                        var itxt = getLabel(item);
                        if (itxt.indexOf(targetModel) >= 0 && itxt.length < 140) {
                          item.click();
                          AndroidAiBridge.onStatus('Đã tự chọn model ' + ($modelKw));
                          return;
                        }
                      }
                      AndroidAiBridge.onStatus('Không thấy mục model ' + ($modelKw) + ' trong danh sách, giữ nguyên model hiện tại.');
                    } catch (e2) {}
                  }, 520);
                }
              } catch (e) {}
            })();
        """.trimIndent()
        mainHandler.post { wv.evaluateJavascript(js, null) }
    }

    suspend fun isSlotReady(slot: AiSlot): Boolean = checkInputReady(slot)

    private suspend fun checkInputReady(slot: AiSlot): Boolean {
        val wv = webViews[slot] ?: return false
        val deferred = CompletableDeferred<Boolean>()
        pendingReadyChecks[slot] = deferred
        mainHandler.post {
            wv.evaluateJavascript(buildCheckInputReadyJs(), null)
        }
        val ok = withTimeoutOrNull(2000L) { deferred.await() } ?: false
        pendingReadyChecks.remove(slot)
        return ok
    }

    private fun normalizeNewChatUrl(url: String): String {
        val trimmed = url.trim()
        // Keep custom Gemini Gem URLs intact!
        if (trimmed.contains("gemini.google.com/gem/")) return trimmed
        return when {
            trimmed.contains("gemini.google.com/u/1") -> "https://gemini.google.com/u/1/app"
            trimmed.contains("gemini.google.com/u/2") -> "https://gemini.google.com/u/2/app"
            trimmed.contains("gemini.google.com/u/0") -> "https://gemini.google.com/u/0/app"
            trimmed.contains("gemini.google.com") -> "https://gemini.google.com/app"
            trimmed.contains("chatgpt.com") -> "https://chatgpt.com/"
            trimmed.contains("claude.ai") -> "https://claude.ai/new"
            trimmed.contains("deepseek.com") -> "https://chat.deepseek.com/"
            else -> trimmed
        }
    }

    fun clearSessionForSlot(slot: AiSlot, reloadUrl: String) {
        val wv = webViews[slot] ?: return
        mainHandler.post {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                val profile = WebViewCompat.getProfile(wv)
                profile.cookieManager.removeAllCookies {
                    profile.cookieManager.flush()
                    wv.clearCache(true)
                    wv.loadUrl(reloadUrl)
                }
            } else {
                CookieManager.getInstance().removeAllCookies {
                    CookieManager.getInstance().flush()
                    wv.clearCache(true)
                    wv.loadUrl(reloadUrl)
                }
            }
        }
    }

    fun getWebView(slot: AiSlot): WebView? = webViews[slot]

    fun removeSlotWebView(slot: AiSlot): WebView? {
        pendingReplies.remove(slot)?.cancel()
        pendingReadyChecks.remove(slot)?.cancel()
        pendingUploadFile.remove(slot)
        return webViews.remove(slot)
    }

    fun loadUrl(slot: AiSlot, url: String) {
        mainHandler.post {
            webViews[slot]?.loadUrl(url)
        }
    }

    fun reload(slot: AiSlot) {
        mainHandler.post {
            webViews[slot]?.reload()
        }
    }

    fun cancelAllPending() {
        val replies = pendingReplies.values.toList()
        pendingReplies.clear()
        replies.forEach { if (!it.isCompleted) it.cancel() }

        val checks = pendingReadyChecks.values.toList()
        pendingReadyChecks.clear()
        checks.forEach { if (!it.isCompleted) it.cancel() }
    }

    suspend fun sendPromptWithRetry(
        slot: AiSlot,
        prompt: String,
        stableSeconds: Int,
        maxRetries: Int = 2,
        attachFile: File? = null,
        timeoutMs: Long = 240_000L,
        allowPromptResend: Boolean = true
    ): String {
        var lastReply = ""
        val totalAttempts = if (allowPromptResend) maxRetries.coerceIn(0, 4) + 1 else 1
        for (attempt in 1..totalAttempts) {
            if (attachFile != null && attachFile.exists()) {
                attachFileToSlot(slot, attachFile)
                delay(1800L)
            }
            val reply = sendPromptAndWait(slot, prompt, stableSeconds, timeoutMs)
            lastReply = reply
            if (!isErrorOrEmptyReply(reply)) {
                return reply
            }
            if (!allowPromptResend) {
                onLog("[${slot.shortLabel}] Không bơm trùng lệnh mới (giữ 1 lệnh duy nhất). Đang thu lại phản hồi hiện có...")
                tryClickRetryButton(slot)
                delay(4000L)
                val fallback = captureLatestSyncFallback(slot)
                if (fallback.isNotBlank()) return fallback
                return lastReply
            }
            if (attempt < totalAttempts) {
                onLog("[${slot.shortLabel}] Phản hồi lỗi hoặc rỗng (${reply.length} ký tự). Đang tự thử gửi lại (${attempt + 1}/$totalAttempts)...")
                tryClickRetryButton(slot)
                delay(3000L)
            }
        }
        return lastReply
    }

    private fun isErrorOrEmptyReply(reply: String): Boolean {
        val clean = reply.trim()
        if (clean.length < 12) return true
        val low = clean.lowercase()
        val errorHints = listOf(
            "something went wrong",
            "đã xảy ra lỗi",
            "there was a problem",
            "unable to process",
            "network error",
            "lỗi kết nối",
            "please try again",
            "vui lòng thử lại"
        )
        return clean.length < 200 && errorHints.any { low.contains(it) }
    }

    private fun tryClickRetryButton(slot: AiSlot) {
        val wv = webViews[slot] ?: return
        val js = """
            (function() {
              try {
                var btns = document.querySelectorAll('button, [role="button"]');
                for (var i = 0; i < btns.length; i++) {
                  var b = btns[i];
                  var txt = ((b.innerText || b.getAttribute('aria-label') || '')).toLowerCase();
                  if ((txt.indexOf('try again') >= 0 || txt.indexOf('thử lại') >= 0 || txt.indexOf('regenerate') >= 0) && b.offsetParent !== null) {
                    b.click();
                    AndroidAiBridge.onStatus('Đã tự bấm nút Thử lại trên web.');
                    return;
                  }
                }
              } catch (e) {}
            })();
        """.trimIndent()
        mainHandler.post { wv.evaluateJavascript(js, null) }
    }

    fun attachFileToSlot(slot: AiSlot, file: File) {
        val wv = webViews[slot] ?: return
        if (!file.exists()) return
        pendingUploadFile[slot] = file
        onLog("[${slot.shortLabel}] Đang tự đính kèm file '${file.name}'...")
        val js = """
            (function() {
              try {
                var inputs = document.querySelectorAll('input[type="file"]');
                if (inputs.length > 0) {
                  inputs[inputs.length - 1].click();
                  return;
                }
                var btns = document.querySelectorAll('button, [role="button"]');
                for (var i = 0; i < btns.length; i++) {
                  var b = btns[i];
                  var txt = ((b.innerText || b.getAttribute('aria-label') || b.getAttribute('title') || '')).toLowerCase();
                  if ((txt.indexOf('upload') >= 0 || txt.indexOf('tải tệp') >= 0 || txt.indexOf('đính kèm') >= 0 || txt.indexOf('add file') >= 0 || txt.indexOf('thêm tệp') >= 0) && b.offsetParent !== null) {
                    b.click();
                    setTimeout(function() {
                      var ins = document.querySelectorAll('input[type="file"]');
                      if (ins.length > 0) ins[ins.length - 1].click();
                    }, 450);
                    return;
                  }
                }
              } catch (e) {}
            })();
        """.trimIndent()
        mainHandler.post { wv.evaluateJavascript(js, null) }
    }

    private fun downloadFileSilently(
        slot: AiSlot,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        cookieHeader: String?
    ) {
        ioExecutor.execute {
            try {
                val dir = File(context.filesDir, "session_files")
                if (!dir.exists()) dir.mkdirs()
                val rawName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                val target = File(dir, "${System.currentTimeMillis()}_$rawName")

                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 30000
                    if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                    if (!cookieHeader.isNullOrBlank()) setRequestProperty("Cookie", cookieHeader)
                }
                if (conn.responseCode in 200..299) {
                    conn.inputStream.use { input ->
                        FileOutputStream(target).use { output ->
                            input.copyTo(output)
                        }
                    }
                    latestCapturedFile = target
                    lastFileBySlot[slot] = target
                    onLog("[${slot.shortLabel}] Đã tự tải file ngầm: ${target.name} (${target.length() / 1024} KB)")
                }
                conn.disconnect()
            } catch (e: Exception) {
                onLog("[${slot.shortLabel}] Lỗi tải file ngầm: ${e.message}")
            }
        }
    }

    suspend fun sendPromptAndWait(
        slot: AiSlot,
        prompt: String,
        stableSeconds: Int,
        timeoutMs: Long = 240_000L
    ): String {
        val wv = webViews[slot] ?: throw IllegalStateException("Chưa khởi tạo WebView cho ${slot.shortLabel}")
        val deferred = CompletableDeferred<String>()
        pendingReplies[slot] = deferred

        val jsPayload = buildSendAndWatchJs(prompt, stableSeconds.coerceIn(4, 25) * 1000, (timeoutMs - 10_000L).coerceAtLeast(60_000L))
        mainHandler.post {
            wv.evaluateJavascript(jsPayload, null)
        }

        val result = withTimeoutOrNull(timeoutMs) {
            deferred.await()
        }
        pendingReplies.remove(slot)
        if (result == null) {
            onLog("[${slot.shortLabel}] Hết thời gian chờ tự động (${timeoutMs / 1000}s). Đang thu kết quả hiện có...")
            return captureLatestSyncFallback(slot)
        }
        return result
    }

    fun captureLatestNow(slot: AiSlot) {
        val wv = webViews[slot] ?: return
        mainHandler.post {
            wv.evaluateJavascript(buildImmediateCaptureJs(), null)
        }
    }

    suspend fun captureLatestTextNow(slot: AiSlot): String = captureLatestSyncFallback(slot)

    private suspend fun captureLatestSyncFallback(slot: AiSlot): String {
        val wv = webViews[slot] ?: return ""
        val deferred = CompletableDeferred<String>()
        pendingReplies[slot] = deferred
        mainHandler.post {
            wv.evaluateJavascript(buildImmediateCaptureJs(), null)
        }
        val text = withTimeoutOrNull(5000L) { deferred.await() } ?: ""
        pendingReplies.remove(slot)
        return text
    }

    inner class JsCallback(private val slot: AiSlot) {
        @JavascriptInterface
        fun onStatus(msg: String) {
            onLog("[${slot.shortLabel}] $msg")
        }

        @JavascriptInterface
        fun onInputReady(isReady: Boolean) {
            val d = pendingReadyChecks[slot]
            if (d != null && !d.isCompleted) {
                d.complete(isReady)
            }
        }

        @JavascriptInterface
        fun onResponseReady(text: String) {
            val clean = text.trim()
            val deferred = pendingReplies[slot]
            if (deferred != null && !deferred.isCompleted) {
                deferred.complete(clean)
            }
        }

        @JavascriptInterface
        fun onBlobFileCaptured(fileName: String, base64Data: String) {
            ioExecutor.execute {
                try {
                    val dir = File(context.filesDir, "session_files")
                    if (!dir.exists()) dir.mkdirs()
                    val safeName = fileName.ifBlank { "ai_output.txt" }.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val target = File(dir, "${System.currentTimeMillis()}_$safeName")
                    val pureB64 = base64Data.substringAfter("base64,", base64Data)
                    val bytes = Base64.decode(pureB64, Base64.DEFAULT)
                    target.writeBytes(bytes)
                    latestCapturedFile = target
                    lastFileBySlot[slot] = target
                    onLog("[${slot.shortLabel}] Đã tự thu file blob: ${target.name} (${bytes.size / 1024} KB)")
                } catch (e: Exception) {
                    onLog("[${slot.shortLabel}] Lỗi lưu file blob: ${e.message}")
                }
            }
        }
    }

    private fun buildCheckInputReadyJs(): String {
        return """
            (function() {
              var list = [
                'rich-textarea .ql-editor',
                '#prompt-textarea',
                'div.ProseMirror[contenteditable="true"]',
                'textarea[placeholder]',
                'div[contenteditable="true"][role="textbox"]',
                'div[contenteditable="true"]',
                'textarea'
              ];
              var found = false;
              for (var i = 0; i < list.length; i++) {
                var el = document.querySelector(list[i]);
                if (el && el.offsetParent !== null) { found = true; break; }
              }
              AndroidAiBridge.onInputReady(found);
            })();
        """.trimIndent()
    }

    private fun buildSendAndWatchJs(prompt: String, stableMs: Int, maxWaitMs: Long): String {
        val escapedPrompt = JSONObject.quote(prompt)
        return """
            (function() {
              try {
                if (window.__dntPollTimer) { clearInterval(window.__dntPollTimer); }
                if (window.__dntIdleWaitTimer) { clearInterval(window.__dntIdleWaitTimer); }
                var promptText = $escapedPrompt;
                var stableMs = $stableMs;
                var maxWaitMs = $maxWaitMs;

                function getLatestReplyText() {
                  var selectors = [
                    'model-response .markdown',
                    'message-content .markdown',
                    '[data-message-author-role="assistant"] .markdown',
                    '[data-message-author-role="assistant"]',
                    '.font-claude-message',
                    '[data-testid="chat-message-content"]',
                    '.ds-markdown',
                    'article .markdown'
                  ];
                  for (var s = 0; s < selectors.length; s++) {
                    var nodes = document.querySelectorAll(selectors[s]);
                    if (nodes && nodes.length > 0) {
                      var last = nodes[nodes.length - 1];
                      var t = (last.innerText || last.textContent || '').trim();
                      if (t.length > 0) return t;
                    }
                  }
                  return '';
                }

                function isVisible(el) {
                  if (!el) return false;
                  var r = el.getBoundingClientRect();
                  return r.width > 0 && r.height > 0 && el.offsetParent !== null;
                }

                function isStillGenerating() {
                  // 1. Explicit Stop / Cancel / Square icon buttons (VN + EN + Gemini Neon)
                  var stopSelectors = [
                    'button[aria-label*="Stop"]',
                    'button[aria-label*="stop"]',
                    'button[aria-label*="Dừng"]',
                    'button[aria-label*="dừng"]',
                    'button[aria-label*="Ngừng"]',
                    'button[aria-label*="ngừng"]',
                    'button[aria-label*="Cancel"]',
                    'button[data-testid="stop-button"]',
                    'button.stop-button',
                    'button.send-button.stop',
                    'mat-icon[fonticon="stop"]',
                    'mat-icon[data-mat-icon-name="stop"]',
                    'mat-icon[data-mat-icon-name="stop_circle"]',
                    '.stop-icon'
                  ];
                  for (var s = 0; s < stopSelectors.length; s++) {
                    var list = document.querySelectorAll(stopSelectors[s]);
                    for (var i = 0; i < list.length; i++) {
                      if (isVisible(list[i])) return true;
                    }
                  }

                  // 2. Active progress spinners / streaming bars on page
                  var spinners = document.querySelectorAll(
                    'mat-progress-spinner, mat-progress-bar, [role="progressbar"], .loading-indicator, .streaming-indicator'
                  );
                  for (var p = 0; p < spinners.length; p++) {
                    if (isVisible(spinners[p])) return true;
                  }

                  // 3. Gemini Neon Agentic "Đang suy nghĩ / Thinking" without final Copy/Like action bar
                  var responses = document.querySelectorAll('model-response');
                  if (responses && responses.length > 0) {
                    var lastResp = responses[responses.length - 1];
                    var hasFinalActions = !!lastResp.querySelector(
                      'message-actions button, button[aria-label*="Copy"], button[aria-label*="Sao chép"], button[aria-label*="Good response"], button[aria-label*="Phản hồi tốt"]'
                    );
                    if (!hasFinalActions) {
                      var respText = (lastResp.innerText || '').toLowerCase();
                      if (
                        respText.indexOf('đang suy nghĩ') >= 0 ||
                        respText.indexOf('thinking') >= 0 ||
                        respText.indexOf('đang kiểm tra') >= 0 ||
                        respText.indexOf('đang chạy') >= 0 ||
                        respText.indexOf('đang tìm') >= 0 ||
                        respText.indexOf('đang phân tích') >= 0
                      ) {
                        return true;
                      }
                    }
                  }
                  return false;
                }

                function findInputBox() {
                  var list = [
                    'rich-textarea .ql-editor',
                    '#prompt-textarea',
                    'div.ProseMirror[contenteditable="true"]',
                    'textarea[placeholder]',
                    'div[contenteditable="true"][role="textbox"]',
                    'div[contenteditable="true"]',
                    'textarea'
                  ];
                  for (var i = 0; i < list.length; i++) {
                    var el = document.querySelector(list[i]);
                    if (el && el.offsetParent !== null) return el;
                  }
                  return null;
                }

                function findSendButton() {
                  var list = [
                    'button.send-button',
                    'button[aria-label*="Send"]',
                    'button[aria-label*="Gửi"]',
                    'button[data-testid="send-button"]',
                    'button[type="submit"]'
                  ];
                  for (var i = 0; i < list.length; i++) {
                    var btn = document.querySelector(list[i]);
                    if (btn && !btn.disabled && btn.offsetParent !== null) return btn;
                  }
                  return null;
                }

                function getReplyCount() {
                  var selectors = [
                    'model-response',
                    'message-content',
                    '[data-message-author-role="assistant"]',
                    '.font-claude-message',
                    '.ds-markdown'
                  ];
                  var maxC = 0;
                  for (var i = 0; i < selectors.length; i++) {
                    var c = document.querySelectorAll(selectors[i]).length;
                    if (c > maxC) maxC = c;
                  }
                  return maxC;
                }
                function injectAndWatch() {
                  var baselineText = getLatestReplyText();
                  var baselineCount = getReplyCount();
                  var input = findInputBox();
                  if (!input) {
                    AndroidAiBridge.onStatus('Không tìm thấy ô nhập liệu (kiểm tra lại đăng nhập AI này).');
                    AndroidAiBridge.onResponseReady('');
                    return;
                  }

                  input.focus();
                  if (input.tagName === 'TEXTAREA' || input.tagName === 'INPUT') {
                    var setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value');
                    if (setter && setter.set) { setter.set.call(input, promptText); }
                    else { input.value = promptText; }
                    input.dispatchEvent(new Event('input', { bubbles: true }));
                  } else {
                    input.innerText = promptText;
                    input.dispatchEvent(new InputEvent('input', { bubbles: true, data: promptText }));
                  }

                  setTimeout(function() {
                    var sendBtn = findSendButton();
                    if (sendBtn) {
                      sendBtn.click();
                      AndroidAiBridge.onStatus('Đã bơm lệnh và bấm Gửi. Đang chờ AI trả lời...');
                    } else {
                      input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true }));
                      AndroidAiBridge.onStatus('Đã gửi lệnh bằng Enter. Đang chờ AI trả lời...');
                    }

                    var lastObserved = baselineText;
                    var hasChanged = false;
                    var lastChangeTs = Date.now();
                    var startTs = Date.now();
                    var idleStreak = 0;

                    window.__dntPollTimer = setInterval(function() {
                      var current = getLatestReplyText();
                      var generating = isStillGenerating();
                      var curCount = getReplyCount();
                      var elapsedSinceSend = Date.now() - startTs;
                      var isNewTurn = (curCount > baselineCount) || (elapsedSinceSend >= 3500 && current !== baselineText);
                      if (current.length > 0 && isNewTurn) {
                        if (current !== lastObserved || !hasChanged) {
                          lastObserved = current;
                          hasChanged = true;
                          lastChangeTs = Date.now();
                        }
                      }
                      if (generating) {
                        idleStreak = 0;
                        lastChangeTs = Date.now();
                      } else if (hasChanged) {
                        idleStreak++;
                      }
                      var elapsedStable = Date.now() - lastChangeTs;
                      if (hasChanged && !generating && idleStreak >= 2 && elapsedStable >= stableMs) {
                        clearInterval(window.__dntPollTimer);
                        AndroidAiBridge.onStatus('Đã nhận xong phản hồi (' + lastObserved.length + ' ký tự).');
                        AndroidAiBridge.onResponseReady(lastObserved);
                      } else if (Date.now() - startTs > maxWaitMs) {
                        clearInterval(window.__dntPollTimer);
                        AndroidAiBridge.onStatus('Chạm trần chờ (' + Math.round(maxWaitMs / 1000) + 's), đang thu kết quả hiện có.');
                        AndroidAiBridge.onResponseReady(lastObserved || '');
                      }
                    }, 1200);
                  }, 700);
                }

                // Pre-send lock: NEVER stack a new prompt while AI is still generating/thinking!
                if (isStillGenerating()) {
                  AndroidAiBridge.onStatus('AI đang chạy dở lệnh trước (Đang suy nghĩ) — tạm giữ lệnh mới, chờ xong hẳn mới gửi...');
                  var preIdleCount = 0;
                  var preWaitStart = Date.now();
                  window.__dntIdleWaitTimer = setInterval(function() {
                    if (!isStillGenerating()) {
                      preIdleCount++;
                      if (preIdleCount >= 2) {
                        clearInterval(window.__dntIdleWaitTimer);
                        injectAndWatch();
                      }
                    } else {
                      preIdleCount = 0;
                      if (Date.now() - preWaitStart > 300000) {
                        clearInterval(window.__dntIdleWaitTimer);
                        injectAndWatch();
                      }
                    }
                  }, 2000);
                } else {
                  injectAndWatch();
                }
              } catch (err) {
                AndroidAiBridge.onStatus('Lỗi JS Bridge: ' + err.message);
                AndroidAiBridge.onResponseReady('');
              }
            })();
        """.trimIndent()
    }

    private fun buildImmediateCaptureJs(): String {
        return """
            (function() {
              var selectors = [
                'model-response .markdown',
                'message-content .markdown',
                '[data-message-author-role="assistant"] .markdown',
                '[data-message-author-role="assistant"]',
                '.font-claude-message',
                '[data-testid="chat-message-content"]',
                '.ds-markdown',
                'article .markdown'
              ];
              for (var s = 0; s < selectors.length; s++) {
                var nodes = document.querySelectorAll(selectors[s]);
                if (nodes && nodes.length > 0) {
                  var t = (nodes[nodes.length - 1].innerText || nodes[nodes.length - 1].textContent || '').trim();
                  if (t.length > 0) {
                    AndroidAiBridge.onResponseReady(t);
                    return;
                  }
                }
              }
              AndroidAiBridge.onResponseReady('');
            })();
        """.trimIndent()
    }
}
