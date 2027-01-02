package com.dnt.aiorchestrator.web

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.ConsoleMessage
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.dnt.aiorchestrator.model.AiSlot
import com.dnt.aiorchestrator.model.PreferredGeminiModel
import com.dnt.aiorchestrator.model.PreferredWebMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class AiWebBridge(
    private val context: Context,
    private val onLog: (String) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val webViews = LinkedHashMap<AiSlot, WebView>()
    private val pendingReplies = LinkedHashMap<AiSlot, CompletableDeferred<String>>()
    private val pendingReadyChecks = LinkedHashMap<AiSlot, CompletableDeferred<Boolean>>()
    private val pendingUploadFile = LinkedHashMap<AiSlot, File>()
    private val pendingUploadResult = LinkedHashMap<AiSlot, CompletableDeferred<Boolean>>()
    private val activeRunId = LinkedHashMap<AiSlot, Long>()
    private val runIdGen = AtomicLong(1L)
    private val lastFileBySlot = LinkedHashMap<AiSlot, File>()
    private val ioExecutor = Executors.newCachedThreadPool()
    private val lastConsoleErrMs = LinkedHashMap<AiSlot, Long>()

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

    suspend fun tryCaptureLatestFileFromReply(
        slot: AiSlot,
        maxWaitSeconds: Int = 16,
        allowDownloadFallback: Boolean = true,
        onlyLatestResponse: Boolean = true
    ): File? {
        val wv = webViews[slot] ?: return latestCapturedFile
        val beforeTs = latestCapturedFile?.lastModified() ?: 0L
        val triggerStartMs = System.currentTimeMillis()
        val waitSecs = maxWaitSeconds.coerceIn(3, 25)
        val scanDesc = if (onlyLatestResponse) "phản hồi mới nhất" else "3 phản hồi gần nhất"
        onLog("[ZIP] [${slot.shortLabel}] Bắt đầu quét thẻ tải .zip trong $scanDesc (chờ tối đa ${waitSecs}s)...")
        val js = """
            (function() {
              try {
                function isVis(el) {
                  if (!el) return false;
                  var r = el.getBoundingClientRect();
                  return r.width > 0 && r.height > 0;
                }
                function getLabel(el) {
                  return ((el.innerText || el.textContent || '') + ' ' + (el.getAttribute('aria-label') || '') + ' ' + (el.getAttribute('title') || '')).toLowerCase().trim();
                }

                var onlyLatest = $onlyLatestResponse;
                var nodes = document.querySelectorAll('model-response, message-content, [data-message-author-role="assistant"]');
                var scopes = [];
                if (nodes.length > 0) scopes.push(nodes[nodes.length - 1]);
                if (!onlyLatest && nodes.length > 1) scopes.push(nodes[nodes.length - 2]);
                if (!onlyLatest && nodes.length > 2) scopes.push(nodes[nodes.length - 3]);
                if (scopes.length === 0) scopes.push(document);

                for (var sc = 0; sc < scopes.length; sc++) {
                  var scope = scopes[sc];

                  // Priority 1: Direct .zip / download links (including blob: and googleusercontent)
                  var links = scope.querySelectorAll('a[download], a[href*=".zip"], a[href*="download"], a[href^="blob:"]');
                  for (var li = links.length - 1; li >= 0; li--) {
                    var a = links[li];
                    if (!isVis(a)) continue;
                    var href = (a.getAttribute('href') || '').trim();
                    var atxt = getLabel(a);
                    if (href.indexOf('blob:') === 0) {
                      fetch(href).then(function(r) { return r.blob(); }).then(function(b) {
                        var fr = new FileReader();
                        fr.onloadend = function() {
                          var fn = a.getAttribute('download') || (atxt.indexOf('.zip') >= 0 ? atxt.split(/\s+/)[0] : 'ai_output.zip');
                          AndroidAiBridge.onBlobFileCaptured(fn, String(fr.result || ''));
                        };
                        fr.readAsDataURL(b);
                      }).catch(function() { a.click(); });
                      AndroidAiBridge.onStatus('Đang tải trực tiếp file blob từ phản hồi...');
                      return;
                    }
                    a.click();
                    AndroidAiBridge.onStatus('Đã tự bấm link tải file: ' + (atxt || href).slice(0, 60));
                    return;
                  }

                  // Priority 2: Gemini Web File Chips & Download icon buttons
                  var chips = scope.querySelectorAll('button, [role="button"], [tabindex="0"], mat-icon[fonticon="download"], mat-icon[data-mat-icon-name="download"]');
                  for (var ci = chips.length - 1; ci >= 0; ci--) {
                    var el = chips[ci];
                    if (!isVis(el)) continue;
                    var txt = getLabel(el);
                    var isDlIcon = (el.tagName === 'MAT-ICON');
                    var looksZip = txt.indexOf('.zip') >= 0 || txt.indexOf('tải xuống') >= 0 || txt.indexOf('download') >= 0 || txt.indexOf('tải tệp') >= 0 || isDlIcon;
                    if (!looksZip) continue;
                    var target = isDlIcon ? (el.closest('button, a, [role="button"]') || el) : el;
                    target.click();
                    AndroidAiBridge.onStatus('Đã tự bấm nút/thẻ tải file ZIP: ' + (txt || 'download').slice(0, 60));
                    return;
                  }

                  // Priority 3: Any text node showing *.zip inside a clickable card
                  var allEls = scope.querySelectorAll('span, div, p');
                  var zipTextHits = 0;
                  for (var ei = allEls.length - 1; ei >= 0; ei--) {
                    var cel = allEls[ei];
                    if (cel.children.length > 3 || !isVis(cel)) continue;
                    var ctxt = (cel.innerText || '').trim();
                    if (ctxt.length >= 5 && ctxt.length <= 120 && ctxt.toLowerCase().indexOf('.zip') >= 0) {
                      zipTextHits++;
                      var clickParent = cel.closest('a, button, [role="button"], [tabindex]') || cel;
                      clickParent.click();
                      AndroidAiBridge.onStatus('[ZIP] Đã tự bấm thẻ file ZIP (Tầng 3): ' + ctxt.slice(0, 60));
                      return;
                    }
                  }
                }
                var lastScope = scopes[0];
                var allA = lastScope.querySelectorAll('a[href]');
                var allB = lastScope.querySelectorAll('button, [role="button"]');
                var sampleA = [];
                for (var sa = Math.max(0, allA.length - 3); sa < allA.length; sa++) {
                  sampleA.push((allA[sa].innerText || allA[sa].getAttribute('href') || '').trim().slice(0, 40));
                }
                var rawTxt = (lastScope.innerText || '');
                var hasZipWord = rawTxt.toLowerCase().indexOf('.zip') >= 0;
                AndroidAiBridge.onStatus('[DOM] Không khớp thẻ tải ZIP | scopes=' + scopes.length + ' | a=' + allA.length + ' | btn=' + allB.length + ' | textHasZip=' + hasZipWord + ' | sampleA=' + sampleA.join('; '));
              } catch (e) {
                AndroidAiBridge.onStatus('[DOM] Lỗi quét thẻ ZIP: ' + e.message);
              }
            })();
        """.trimIndent()
        mainHandler.post { wv.evaluateJavascript(js, null) }
        // Wait up to 16 seconds for multi-MB ZIP capture via DownloadListener or blob hook
        val totalTicks = waitSecs * 2
        for (i in 1..totalTicks) {
            delay(500L)
            val cur = latestCapturedFile
            if (cur != null && cur.lastModified() > beforeTs && cur.length() > 0) {
                val waitSec = String.format(java.util.Locale.US, "%.1f", (System.currentTimeMillis() - triggerStartMs) / 1000.0)
                onLog("[ZIP] [${slot.shortLabel}] Thu thành công sau ${waitSec}s: ${cur.name} (${cur.length() / 1024} KB)")
                return cur
            }
        }
        if (allowDownloadFallback) {
            onLog("[ZIP] [${slot.shortLabel}] Hết ${waitSecs}s chờ WebView — chuyển sang quét dự phòng thư mục Download/ (3 phút gần đây)...")
            val fromDownloads = importRecentZipFromDownloads(triggerStartMs - 180_000L)
            if (fromDownloads != null) {
                latestCapturedFile = fromDownloads
                lastFileBySlot[slot] = fromDownloads
                onLog("[ZIP] [${slot.shortLabel}] Đã đồng bộ file ZIP mới từ thư mục Download (kiểu GitHub Push): ${fromDownloads.name} (${fromDownloads.length() / 1024} KB)")
                return fromDownloads
            }
        }
        onLog("[WARN] [${slot.shortLabel}] Không thu được file .zip mới nào sau ${waitSecs}s.")
        return latestCapturedFile
    }

    private fun importRecentZipFromDownloads(minModifiedMs: Long): File? {
        return try {
            val dir = getSessionFilesDir()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val projection = arrayOf(
                    MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.DATE_MODIFIED
                )
                val selection = "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
                val args = arrayOf("%.zip")
                val sort = "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                context.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    args,
                    sort
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(0)
                        val name = cursor.getString(1) ?: return null
                        val modSec = cursor.getLong(2)
                        val modMs = modSec * 1000L
                        if (modMs >= minModifiedMs) {
                            val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                            val target = File(dir, "dl_${modSec}_$safeName")
                            if (!target.exists()) {
                                val uri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString())
                                context.contentResolver.openInputStream(uri)?.use { input ->
                                    target.outputStream().use { out -> input.copyTo(out) }
                                }
                            }
                            if (target.exists() && target.length() > 0) return target
                        }
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val newest = dlDir?.listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".zip", ignoreCase = true) && it.lastModified() >= minModifiedMs }
                    ?.maxByOrNull { it.lastModified() }
                if (newest != null) {
                    val safeName = newest.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val target = File(dir, "dl_${newest.lastModified()}_$safeName")
                    if (!target.exists()) newest.copyTo(target, overwrite = true)
                    if (target.exists() && target.length() > 0) return target
                }
            }
            null
        } catch (_: Exception) {
            null
        }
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

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        val host = request.url?.host ?: "?"
                        onLog("[WEB_ERR] [${slot.shortLabel}] Lỗi tải trang ($host): code=${error?.errorCode} ${error?.description}")
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    val code = errorResponse?.statusCode ?: 0
                    val isMain = request?.isForMainFrame == true
                    val reqUrl = request?.url?.toString() ?: ""
                    if (code >= 400 && (isMain || reqUrl.contains("download", ignoreCase = true) || reqUrl.contains(".zip", ignoreCase = true))) {
                        val host = request?.url?.host ?: "?"
                        val path = (request?.url?.path ?: "").take(60)
                        onLog("[WEB_ERR] [${slot.shortLabel}] HTTP $code tại $host$path")
                    }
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
                        pendingUploadResult.remove(slot)?.complete(true)
                        onLog("[FILE] [${slot.shortLabel}] Đã tự động nạp file đính kèm: ${fileToUpload.name}")
                        return true
                    }
                    return super.onShowFileChooser(webView, filePathCallback, fileChooserParams)
                }

                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage != null && consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        val now = System.currentTimeMillis()
                        val prev = lastConsoleErrMs[slot] ?: 0L
                        if (now - prev >= 5000L) {
                            lastConsoleErrMs[slot] = now
                            val msg = (consoleMessage.message() ?: "").replace("\n", " ").take(150)
                            if (msg.isNotBlank()) {
                                onLog("[WEB_ERR] [${slot.shortLabel}] JS Console: $msg")
                            }
                        }
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }
            setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
                val scheme = url.substringBefore(":", "unknown")
                val host = try { Uri.parse(url).host ?: "local" } catch (_: Exception) { "local" }
                onLog("[ZIP] [${slot.shortLabel}] DownloadListener kích hoạt | scheme=$scheme | host=$host | mime=${mimeType ?: "?"} | len=$contentLength | disp=${(contentDisposition ?: "").take(80)}")
                if (url.startsWith("blob:", ignoreCase = true)) {
                    val guessedName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                        .ifBlank { "ai_output.zip" }
                    captureBlobUrlInWebView(this, url, guessedName)
                } else if (url.startsWith("http://") || url.startsWith("https://")) {
                    downloadFileSilently(slot, this, url, userAgent, contentDisposition, mimeType)
                } else {
                    onLog("[WARN] [${slot.shortLabel}] Bỏ qua URL tải không hỗ trợ: scheme=$scheme")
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

    fun stopSlotTimers(slot: AiSlot) {
        activeRunId[slot] = -1L
        val wv = webViews[slot] ?: return
        val js = "(function(){try{window.__dntRunId=-1;if(window.__dntActiveTimers){for(var i=0;i<window.__dntActiveTimers.length;i++){clearInterval(window.__dntActiveTimers[i]);clearTimeout(window.__dntActiveTimers[i]);}window.__dntActiveTimers=[];}if(window.__dntPollTimer){clearInterval(window.__dntPollTimer);window.__dntPollTimer=null;}if(window.__dntIdleWaitTimer){clearInterval(window.__dntIdleWaitTimer);window.__dntIdleWaitTimer=null;}window.__dntTick=null;}catch(e){}})();"
        mainHandler.post { wv.evaluateJavascript(js, null) }
    }

    fun removeSlotWebView(slot: AiSlot): WebView? {
        stopSlotTimers(slot)
        pendingReplies.remove(slot)?.cancel()
        pendingReadyChecks.remove(slot)?.cancel()
        pendingUploadResult.remove(slot)?.cancel()
        pendingUploadFile.remove(slot)
        activeRunId.remove(slot)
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
        webViews.keys.toList().forEach { stopSlotTimers(it) }
        val replies = pendingReplies.values.toList()
        pendingReplies.clear()
        replies.forEach { if (!it.isCompleted) it.cancel() }

        val checks = pendingReadyChecks.values.toList()
        pendingReadyChecks.clear()
        checks.forEach { if (!it.isCompleted) it.cancel() }

        val uploads = pendingUploadResult.values.toList()
        pendingUploadResult.clear()
        uploads.forEach { if (!it.isCompleted) it.cancel() }
        pendingUploadFile.clear()
    }

    suspend fun sendPromptWithRetry(
        slot: AiSlot,
        prompt: String,
        stableSeconds: Int,
        maxRetries: Int = 2,
        attachFile: File? = null,
        timeoutMs: Long = 240_000L,
        allowPromptResend: Boolean = true,
        fallbackPromptIfAttachFails: String? = null
    ): String {
        var lastReply = ""
        val totalAttempts = if (allowPromptResend) maxRetries.coerceIn(0, 4) + 1 else 1
        var usedInlineFallback = false
        for (attempt in 1..totalAttempts) {
            val attemptStart = System.currentTimeMillis()
            var effectivePrompt = prompt
            var effectiveAttachDesc = if (attachFile != null && attachFile.exists() && !usedInlineFallback) "${attachFile.name} (${attachFile.length() / 1024} KB)" else "không"
            if (attachFile != null && attachFile.exists() && !usedInlineFallback) {
                val attachedOk = attachFileToSlot(slot, attachFile)
                if (attachedOk) {
                    delay(2200L)
                } else if (!fallbackPromptIfAttachFails.isNullOrBlank()) {
                    onLog("[WARN] [${slot.shortLabel}] Đính kèm '${attachFile.name}' không kích hoạt được -> tự động chuyển sang gửi nội dung trực tiếp trong tin nhắn!")
                    effectivePrompt = fallbackPromptIfAttachFails
                    effectiveAttachDesc = "fallback-inline"
                    usedInlineFallback = true
                } else {
                    delay(1200L)
                }
            } else if (usedInlineFallback && !fallbackPromptIfAttachFails.isNullOrBlank()) {
                effectivePrompt = fallbackPromptIfAttachFails
                effectiveAttachDesc = "fallback-inline"
            }
            val promptPreview = effectivePrompt.replace("\n", " ").replace(Regex("\\s+"), " ").trim().take(100)
            onLog("[AI] Gửi -> ${slot.shortLabel} (lần $attempt/$totalAttempts) | ${effectivePrompt.length} ký tự | đính kèm=$effectiveAttachDesc | stable=${stableSeconds}s | timeout=${timeoutMs / 1000}s | '${promptPreview}...'")
            val reply = sendPromptAndWait(slot, effectivePrompt, stableSeconds, timeoutMs)
            val elapsedSec = String.format(java.util.Locale.US, "%.1f", (System.currentTimeMillis() - attemptStart) / 1000.0)
            val isErr = isErrorOrEmptyReply(reply)
            val replyPreview = reply.replace("\n", " ").replace(Regex("\\s+"), " ").trim().take(120)
            onLog("[AI] <- ${slot.shortLabel} xong sau ${elapsedSec}s | ${reply.length} ký tự | lỗi=$isErr | '${replyPreview}'")
            lastReply = reply
            if (!isErr) {
                if (!usedInlineFallback && attachFile != null && !fallbackPromptIfAttachFails.isNullOrBlank() && isMissingAttachmentReply(reply)) {
                    onLog("[WARN] [${slot.shortLabel}] AI báo không nhận được tệp '${attachFile.name}' -> tự động gửi lại bằng nội dung trực tiếp!")
                    usedInlineFallback = true
                    val fbStart = System.currentTimeMillis()
                    val fbReply = sendPromptAndWait(slot, fallbackPromptIfAttachFails, stableSeconds, timeoutMs)
                    val fbSec = String.format(java.util.Locale.US, "%.1f", (System.currentTimeMillis() - fbStart) / 1000.0)
                    onLog("[AI] <- ${slot.shortLabel} (fallback) xong sau ${fbSec}s | ${fbReply.length} ký tự")
                    if (!isErrorOrEmptyReply(fbReply)) return fbReply
                }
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
        if (clean.length < 45) return true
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

    private fun isMissingAttachmentReply(reply: String): Boolean {
        val low = reply.lowercase()
        val hints = listOf(
            "không có trong tin nhắn",
            "không nhận được tệp đính kèm",
            "chưa được đính kèm",
            "không thấy file đính kèm",
            "không thấy tệp đính kèm",
            "không đính kèm tệp",
            "file is missing",
            "no file attached",
            "didn't attach",
            "not attached"
        )
        return hints.any { low.contains(it) }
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

    private fun guessMimeTypeForAttach(file: File): String {
        val name = file.name.lowercase()
        return when {
            name.endsWith(".json") -> "application/json"
            name.endsWith(".txt") || name.endsWith(".log") -> "text/plain"
            name.endsWith(".md") -> "text/markdown"
            name.endsWith(".csv") -> "text/csv"
            name.endsWith(".zip") -> "application/zip"
            name.endsWith(".png") -> "image/png"
            name.endsWith(".jpg") || name.endsWith(".jpeg") -> "image/jpeg"
            name.endsWith(".webp") -> "image/webp"
            name.endsWith(".pdf") -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    suspend fun attachFileToSlot(slot: AiSlot, file: File): Boolean {
        val wv = webViews[slot] ?: return false
        if (!file.exists()) return false
        val isImageFile = file.name.endsWith(".png", true) || file.name.endsWith(".jpg", true) || file.name.endsWith(".jpeg", true) || file.name.endsWith(".webp", true)
        onLog("[FILE] [${slot.shortLabel}] Đang tự đính kèm file '${file.name}' (${(file.length() / 1024).coerceAtLeast(1)} KB)...")

        // Layer 1 (v1.0.35): Direct JS DataTransfer / ClipboardEvent injection for files <= 250 KB (works even on background WebViews without user gesture!)
        if (file.length() in 1L..256_000L) {
            val dtDeferred = CompletableDeferred<Boolean>()
            pendingUploadResult[slot]?.cancel()
            pendingUploadResult[slot] = dtDeferred
            try {
                val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                val qB64 = JSONObject.quote(b64)
                val qName = JSONObject.quote(file.name)
                val qMime = JSONObject.quote(guessMimeTypeForAttach(file))
                val dtJs = """
                    (function() {
                      try {
                        var bin = atob($qB64);
                        var bytes = new Uint8Array(bin.length);
                        for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
                        var f = new File([bytes], $qName, { type: $qMime, lastModified: Date.now() });
                        var dt = new DataTransfer();
                        dt.items.add(f);
                        var isImage = $isImageFile;
                        function pickInput(root) {
                          var ins = (root || document).querySelectorAll('input[type="file"]');
                          if (!ins || ins.length === 0) return null;
                          if (!isImage) {
                            for (var k = ins.length - 1; k >= 0; k--) {
                              var acc = (ins[k].getAttribute('accept') || '').toLowerCase();
                              if (acc.indexOf('image/') === 0 && acc.indexOf('*') < 0 && acc.indexOf('json') < 0 && acc.indexOf('text') < 0) continue;
                              return ins[k];
                            }
                          }
                          return ins[ins.length - 1];
                        }
                        var composer = document.querySelector('input-area-v2, .input-area-container, .input-area, rich-textarea, form');
                        var inp = (composer ? pickInput(composer) : null) || pickInput(document);
                        if (inp) {
                          inp.files = dt.files;
                          inp.dispatchEvent(new Event('input', { bubbles: true }));
                          inp.dispatchEvent(new Event('change', { bubbles: true }));
                          AndroidAiBridge.onStatus('[FILE] Đã bơm file trực tiếp qua DataTransfer -> input[type=file].');
                          AndroidAiBridge.onJsUploadDone(true);
                          return;
                        }
                        var editor = document.querySelector('rich-textarea .ql-editor, #prompt-textarea, div[contenteditable="true"]');
                        if (editor) {
                          var pasteEvt = new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: dt });
                          editor.dispatchEvent(pasteEvt);
                          AndroidAiBridge.onStatus('[FILE] Đã bơm file trực tiếp qua ClipboardEvent(paste).');
                          AndroidAiBridge.onJsUploadDone(true);
                          return;
                        }
                        AndroidAiBridge.onJsUploadDone(false);
                      } catch (e) {
                        AndroidAiBridge.onJsUploadDone(false);
                      }
                    })();
                """.trimIndent()
                mainHandler.post {
                    try {
                        wv.onResume()
                        wv.resumeTimers()
                        wv.evaluateJavascript(dtJs, null)
                    } catch (_: Exception) {}
                }
                val dtOk = withTimeoutOrNull(1800L) { dtDeferred.await() } ?: false
                pendingUploadResult.remove(slot)
                if (dtOk) return true
            } catch (_: Exception) {
                pendingUploadResult.remove(slot)
            }
        }

        // Layer 2: Native onShowFileChooser fallback
        val deferred = CompletableDeferred<Boolean>()
        pendingUploadFile[slot] = file
        pendingUploadResult[slot]?.cancel()
        pendingUploadResult[slot] = deferred
        val js = """
            (function() {
              try {
                var isImage = $isImageFile;
                function isVis(el) {
                  if (!el) return false;
                  var r = el.getBoundingClientRect();
                  return r.width > 0 && r.height > 0 && el.offsetParent !== null;
                }
                function pickBestInput(root) {
                  var ins = (root || document).querySelectorAll('input[type="file"]');
                  if (!ins || ins.length === 0) return null;
                  if (!isImage) {
                    for (var k = ins.length - 1; k >= 0; k--) {
                      var acc = (ins[k].getAttribute('accept') || '').toLowerCase();
                      if (acc.indexOf('image/') === 0 && acc.indexOf('*') < 0 && acc.indexOf('json') < 0 && acc.indexOf('text') < 0) continue;
                      return ins[k];
                    }
                  }
                  return ins[ins.length - 1];
                }
                var composer = document.querySelector('input-area-v2, .input-area-container, .input-area, rich-textarea, form');
                var scopedInput = composer ? pickBestInput(composer) : null;
                if (scopedInput) {
                  scopedInput.click();
                  AndroidAiBridge.onStatus('[FILE] Đã kích hoạt input[type=file] trong khung nhập chat.');
                  return;
                }
                var btns = document.querySelectorAll('button, [role="button"]');
                for (var i = 0; i < btns.length; i++) {
                  var b = btns[i];
                  if (!isVis(b)) continue;
                  var txt = ((b.innerText || b.getAttribute('aria-label') || b.getAttribute('title') || '')).toLowerCase();
                  if (txt.indexOf('upload') >= 0 || txt.indexOf('tải tệp') >= 0 || txt.indexOf('đính kèm') >= 0 || txt.indexOf('add file') >= 0 || txt.indexOf('thêm tệp') >= 0 || txt.indexOf('open upload') >= 0) {
                    b.click();
                    AndroidAiBridge.onStatus('[FILE] Đã bấm nút đính kèm trên web: ' + txt.slice(0, 40));
                    setTimeout(function() {
                      var menuItems = document.querySelectorAll('[role="menuitem"], button');
                      for (var m = 0; m < menuItems.length; m++) {
                        var mi = menuItems[m];
                        if (!isVis(mi) || mi === b) continue;
                        var mtxt = ((mi.innerText || mi.getAttribute('aria-label') || '')).toLowerCase();
                        if (mtxt.indexOf('upload file') >= 0 || mtxt.indexOf('tải tệp') >= 0 || mtxt.indexOf('từ thiết bị') >= 0 || mtxt.indexOf('from device') >= 0) {
                          mi.click();
                          return;
                        }
                      }
                      var ins2 = pickBestInput(document);
                      if (ins2) {
                        ins2.click();
                      } else {
                        AndroidAiBridge.onStatus('[WARN] Đã bấm nút đính kèm nhưng không thấy input[type=file] xuất hiện.');
                      }
                    }, 480);
                    return;
                  }
                }
                var fallbackInput = pickBestInput(document);
                if (fallbackInput) {
                  fallbackInput.click();
                  AndroidAiBridge.onStatus('[FILE] Đã kích hoạt input[type=file] dự phòng.');
                  return;
                }
                AndroidAiBridge.onStatus('[WARN] Không tìm thấy nút đính kèm hoặc input[type=file] trên DOM!');
              } catch (e) {}
            })();
        """.trimIndent()
        mainHandler.post {
            try {
                wv.onResume()
                wv.resumeTimers()
                wv.evaluateJavascript(js, null)
            } catch (_: Exception) {}
        }
        val ok = withTimeoutOrNull(2600L) { deferred.await() } ?: false
        pendingUploadResult.remove(slot)
        if (!ok) {
            pendingUploadFile.remove(slot)
            onLog("[WARN] [${slot.shortLabel}] Không xác nhận được nạp file '${file.name}' (onShowFileChooser không phản hồi sau 2.6s).")
        }
        return ok
    }

    private fun captureBlobUrlInWebView(wv: WebView, blobUrl: String, fileName: String) {
        val qUrl = JSONObject.quote(blobUrl)
        val qName = JSONObject.quote(fileName)
        val js = """
            (function() {
              try {
                fetch($qUrl).then(function(r) { return r.blob(); }).then(function(b) {
                  var fr = new FileReader();
                  fr.onloadend = function() {
                    AndroidAiBridge.onBlobFileCaptured($qName, String(fr.result || ''));
                  };
                  fr.readAsDataURL(b);
                }).catch(function(err) {
                  AndroidAiBridge.onStatus('Lỗi đọc blob tải xuống: ' + err);
                });
              } catch (e) {}
            })();
        """.trimIndent()
        mainHandler.post { wv.evaluateJavascript(js, null) }
    }

    private fun getCookieForUrl(wv: WebView, url: String): String? {
        return try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                WebViewCompat.getProfile(wv).cookieManager.getCookie(url)
            } else {
                CookieManager.getInstance().getCookie(url)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun downloadFileSilently(
        slot: AiSlot,
        wv: WebView,
        initialUrl: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        ioExecutor.execute {
            try {
                val dir = getSessionFilesDir()
                var currentUrl = initialUrl
                var finalConn: HttpURLConnection? = null
                for (hop in 0..5) {
                    val cookieHeader = getCookieForUrl(wv, currentUrl)
                    val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 15000
                        readTimeout = 45000
                        if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                        if (!cookieHeader.isNullOrBlank()) setRequestProperty("Cookie", cookieHeader)
                    }
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location")
                        conn.disconnect()
                        if (loc.isNullOrBlank()) break
                        val nextUrl = URL(URL(currentUrl), loc).toString()
                        val nextHost = try { URL(nextUrl).host } catch (_: Exception) { "?" }
                        onLog("[ZIP] [${slot.shortLabel}] Redirect hop $hop: HTTP $code -> $nextHost | cookie=${!cookieHeader.isNullOrBlank()}")
                        currentUrl = nextUrl
                    } else {
                        finalConn = conn
                        break
                    }
                }
                if (finalConn != null && finalConn.responseCode in 200..299) {
                    val respContentType = finalConn.contentType ?: mimeType ?: "unknown"
                    val disp = finalConn.getHeaderField("Content-Disposition") ?: contentDisposition
                    val rawName = URLUtil.guessFileName(currentUrl, disp, respContentType)
                        .replace(Regex("[^A-Za-z0-9._-]"), "_")
                    if (respContentType.startsWith("text/html", ignoreCase = true)) {
                        onLog("[WARN] [${slot.shortLabel}] Máy chủ trả về text/html thay vì file nhị phân (có thể cần đăng nhập lại hoặc hết phiên cookie). URL host=${try { URL(currentUrl).host } catch (_: Exception) { "?" }}")
                    }
                    val target = File(dir, "${System.currentTimeMillis()}_$rawName")
                    finalConn.inputStream.use { input ->
                        FileOutputStream(target).use { output ->
                            input.copyTo(output)
                        }
                    }
                    if (target.exists() && target.length() > 0) {
                        latestCapturedFile = target
                        lastFileBySlot[slot] = target
                        onLog("[ZIP] [${slot.shortLabel}] Đã tải file ngầm HTTP ${finalConn.responseCode}: ${target.name} (${target.length() / 1024} KB | type=$respContentType)")
                    } else {
                        onLog("[WARN] [${slot.shortLabel}] Tải file ngầm trả về 0 byte (HTTP ${finalConn.responseCode} | type=$respContentType).")
                    }
                } else {
                    onLog("[ERR] [${slot.shortLabel}] Tải file ngầm thất bại (HTTP ${finalConn?.responseCode ?: -1} | host=${try { URL(currentUrl).host } catch (_: Exception) { "?" }}).")
                }
                finalConn?.disconnect()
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
        val runId = runIdGen.incrementAndGet()
        activeRunId[slot] = runId
        val deferred = CompletableDeferred<String>()
        pendingReplies[slot] = deferred

        val jsPayload = buildSendAndWatchJs(prompt, stableSeconds.coerceIn(4, 25) * 1000, (timeoutMs - 10_000L).coerceAtLeast(60_000L), runId)
        mainHandler.post {
            try {
                wv.onResume()
                wv.resumeTimers()
                wv.evaluateJavascript(jsPayload, null)
            } catch (_: Exception) {}
        }

        val result = coroutineScope {
            // Kotlin heartbeat keeps background/invisible WebViews ticking on HyperOS/Android even when screen locks!
            val heartbeatJob = launch {
                while (!deferred.isCompleted) {
                    delay(3500L)
                    if (!deferred.isCompleted && activeRunId[slot] == runId) {
                        mainHandler.post {
                            try {
                                wv.onResume()
                                wv.resumeTimers()
                                wv.evaluateJavascript("if(window.__dntTick){window.__dntTick();}", null)
                            } catch (_: Exception) {}
                        }
                    }
                }
            }
            try {
                withTimeoutOrNull(timeoutMs) {
                    deferred.await()
                }
            } finally {
                heartbeatJob.cancel()
            }
        }
        pendingReplies.remove(slot)
        stopSlotTimers(slot)
        if (result == null) {
            onLog("[${slot.shortLabel}] Hết thời gian chờ tự động (${timeoutMs / 1000}s). Đang kiểm tra phản hồi mới...")
            return captureNewReplyOnlyFallback(slot)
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
        stopSlotTimers(slot)
        val deferred = CompletableDeferred<String>()
        pendingReplies[slot] = deferred
        mainHandler.post {
            wv.evaluateJavascript(buildImmediateCaptureJs(), null)
        }
        val text = withTimeoutOrNull(5000L) { deferred.await() } ?: ""
        pendingReplies.remove(slot)
        return text
    }

    private suspend fun captureNewReplyOnlyFallback(slot: AiSlot): String {
        val wv = webViews[slot] ?: return ""
        stopSlotTimers(slot)
        val deferred = CompletableDeferred<String>()
        pendingReplies[slot] = deferred
        val js = """
            (function() {
              try {
                if (window.__dntHasChanged && window.__dntLastObserved) {
                  AndroidAiBridge.onResponseReady(String(window.__dntLastObserved));
                  return;
                }
              } catch (e) {}
              AndroidAiBridge.onResponseReady('');
            })();
        """.trimIndent()
        mainHandler.post {
            wv.evaluateJavascript(js, null)
        }
        val text = withTimeoutOrNull(4000L) { deferred.await() } ?: ""
        pendingReplies.remove(slot)
        return text
    }

    inner class JsCallback(private val slot: AiSlot) {
        @JavascriptInterface
        fun onStatus(msg: String) {
            onLog("[${slot.shortLabel}] $msg")
        }

        @JavascriptInterface
        fun onStatusWithRun(runId: Long, msg: String) {
            if (activeRunId[slot] != runId) return
            onLog("[${slot.shortLabel}] $msg")
        }

        @JavascriptInterface
        fun onJsUploadDone(ok: Boolean) {
            val d = pendingUploadResult[slot]
            if (d != null && !d.isCompleted) {
                d.complete(ok)
            }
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
        fun onResponseReadyWithRun(runId: Long, text: String) {
            if (activeRunId[slot] != runId) return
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

    private fun buildSendAndWatchJs(prompt: String, stableMs: Int, maxWaitMs: Long, runId: Long): String {
        val escapedPrompt = JSONObject.quote(prompt)
        return """
            (function() {
              try {
                var myRunId = $runId;
                window.__dntRunId = myRunId;
                window.__dntTick = null;
                if (window.__dntActiveTimers && window.__dntActiveTimers.length) {
                  for (var ti = 0; ti < window.__dntActiveTimers.length; ti++) {
                    clearInterval(window.__dntActiveTimers[ti]);
                    clearTimeout(window.__dntActiveTimers[ti]);
                  }
                }
                window.__dntActiveTimers = [];
                if (window.__dntPollTimer) { clearInterval(window.__dntPollTimer); window.__dntPollTimer = null; }
                if (window.__dntIdleWaitTimer) { clearInterval(window.__dntIdleWaitTimer); window.__dntIdleWaitTimer = null; }
                function isStaleRun() { return window.__dntRunId !== myRunId; }
                function cleanupMyTimers() {
                  window.__dntTick = null;
                  if (window.__dntActiveTimers && window.__dntActiveTimers.length) {
                    for (var ci = 0; ci < window.__dntActiveTimers.length; ci++) {
                      clearInterval(window.__dntActiveTimers[ci]);
                      clearTimeout(window.__dntActiveTimers[ci]);
                    }
                    window.__dntActiveTimers = [];
                  }
                  if (window.__dntPollTimer) { clearInterval(window.__dntPollTimer); window.__dntPollTimer = null; }
                  if (window.__dntIdleWaitTimer) { clearInterval(window.__dntIdleWaitTimer); window.__dntIdleWaitTimer = null; }
                }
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

                function hasFinalResponseActions() {
                  var responses = document.querySelectorAll('model-response');
                  if (!responses || responses.length === 0) return false;
                  var lastResp = responses[responses.length - 1];
                  var act = lastResp.querySelector(
                    'message-actions button, button[aria-label*="Copy"], button[aria-label*="Sao chép"], button[aria-label*="Good response"], button[aria-label*="Phản hồi tốt"]'
                  );
                  return !!(act && isVisible(act));
                }

                function findStopButton() {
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
                      if (isVisible(list[i])) return list[i];
                    }
                  }
                  return null;
                }

                function isStillGenerating() {
                  // 1. Explicit visible Stop / Cancel button
                  if (findStopButton()) return true;

                  // 2. Active visible progress spinners / streaming bars on page
                  var spinners = document.querySelectorAll(
                    'mat-progress-spinner, mat-progress-bar, [role="progressbar"], .loading-indicator, .streaming-indicator'
                  );
                  for (var p = 0; p < spinners.length; p++) {
                    if (isVisible(spinners[p])) return true;
                  }

                  // 3. Dedicated thinking indicator ONLY when no final action bar & reply is still short (< 120 chars).
                  // NEVER scan long code/reply body for Vietnamese words like "đang chạy"/"đang phân tích"!
                  if (!hasFinalResponseActions()) {
                    var curTxt = getLatestReplyText();
                    if (curTxt.length < 120) {
                      var thinkNodes = document.querySelectorAll('[data-test-id="thinking-indicator"], .thinking-indicator');
                      for (var t = 0; t < thinkNodes.length; t++) {
                        if (isVisible(thinkNodes[t])) return true;
                      }
                      var low = curTxt.toLowerCase();
                      if (low.indexOf('đang suy nghĩ') >= 0 || low.indexOf('thinking') >= 0) {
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
                    'button[aria-label*="Send message"]',
                    'button[aria-label*="Gửi tin nhắn"]',
                    'button[aria-label*="Send"]',
                    'button[aria-label*="Gửi"]',
                    'button[data-testid="send-button"]',
                    'button[aria-label*="Submit"]',
                    'button[type="submit"]'
                  ];
                  for (var i = 0; i < list.length; i++) {
                    var nodes = document.querySelectorAll(list[i]);
                    for (var j = 0; j < nodes.length; j++) {
                      var btn = nodes[j];
                      if (btn && !btn.disabled && btn.getAttribute('aria-disabled') !== 'true' && isVisible(btn)) {
                        return btn;
                      }
                    }
                  }
                  var icons = document.querySelectorAll('mat-icon[fonticon="send"], mat-icon[data-mat-icon-name="send"]');
                  for (var k = 0; k < icons.length; k++) {
                    var pbtn = icons[k].closest('button, [role="button"]');
                    if (pbtn && !pbtn.disabled && pbtn.getAttribute('aria-disabled') !== 'true' && isVisible(pbtn)) {
                      return pbtn;
                    }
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

                // State machine driven by BOTH JS timers AND Kotlin 3.5s heartbeat (window.__dntTick)
                var phase = 'INIT';
                var baselineText = '';
                var baselineCount = 0;
                var activeInput = null;
                var sendReadyTs = 0;
                var sendAttempts = 0;
                var postSendRetried = false;
                var lastObserved = '';
                var hasChanged = false;
                window.__dntHasChanged = false;
                window.__dntLastObserved = '';
                var lastChangeTs = 0;
                var startTs = 0;
                var idleStreak = 0;
                var preIdleCount = 0;
                var preWaitStart = 0;
                var preBaselineText = '';

                function dispatchQuillInputEvents(el) {
                  if (!el) return;
                  try { el.classList.remove('ql-blank'); } catch (e) {}
                  try {
                    el.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, inputType: 'insertText', data: promptText.slice(0, 120) }));
                  } catch (e) {
                    el.dispatchEvent(new Event('input', { bubbles: true }));
                  }
                  el.dispatchEvent(new Event('change', { bubbles: true }));
                  el.dispatchEvent(new KeyboardEvent('keyup', { key: ' ', code: 'Space', bubbles: true }));
                }

                function fillEditorCleanly(input, text) {
                  input.focus();
                  if (input.tagName === 'TEXTAREA' || input.tagName === 'INPUT') {
                    var setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value');
                    if (setter && setter.set) { setter.set.call(input, text); }
                    else { input.value = text; }
                    input.dispatchEvent(new Event('input', { bubbles: true }));
                    input.dispatchEvent(new Event('change', { bubbles: true }));
                    return;
                  }
                  // Quill / ProseMirror contenteditable: prefer execCommand('insertText') so Angular/NgZone enables Send button!
                  var inserted = false;
                  try {
                    var sel = window.getSelection();
                    var range = document.createRange();
                    range.selectNodeContents(input);
                    sel.removeAllRanges();
                    sel.addRange(range);
                    inserted = document.execCommand('insertText', false, text);
                  } catch (e) {
                    inserted = false;
                  }
                  var curLen = (input.innerText || input.textContent || '').trim().length;
                  if (!inserted || curLen < Math.min(text.trim().length, 16)) {
                    input.innerHTML = '';
                    var lines = text.split('\n');
                    for (var li = 0; li < lines.length; li++) {
                      var pNode = document.createElement('p');
                      if (lines[li].length > 0) {
                        pNode.textContent = lines[li];
                      } else {
                        pNode.appendChild(document.createElement('br'));
                      }
                      input.appendChild(pNode);
                    }
                  }
                  dispatchQuillInputEvents(input);
                }

                function fireEnterKey(el) {
                  if (!el) return;
                  el.focus();
                  var opts = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
                  el.dispatchEvent(new KeyboardEvent('keydown', opts));
                  el.dispatchEvent(new KeyboardEvent('keypress', opts));
                  el.dispatchEvent(new KeyboardEvent('keyup', opts));
                }

                function doPollTick() {
                  if (isStaleRun() || phase !== 'POLLING') return;
                  var current = getLatestReplyText();
                  var generating = isStillGenerating();
                  var curCount = getReplyCount();
                  var elapsedSinceSend = Date.now() - startTs;

                  // Post-click safety net: if after 3.2s the prompt is still sitting unsent in input box, retry Send once!
                  if (!postSendRetried && !hasChanged && !generating && curCount <= baselineCount && elapsedSinceSend >= 3200 && activeInput) {
                    var stillInBox = (activeInput.value || activeInput.innerText || '').trim();
                    if (stillInBox.length >= Math.min(promptText.trim().length, 20)) {
                      postSendRetried = true;
                      dispatchQuillInputEvents(activeInput);
                      var retryBtn = findSendButton();
                      if (retryBtn) {
                        retryBtn.click();
                        AndroidAiBridge.onStatusWithRun(myRunId, '[DOM] Ô nhập chưa gửi đi — đã tự bấm lại nút Gửi.');
                      } else {
                        fireEnterKey(activeInput);
                        AndroidAiBridge.onStatusWithRun(myRunId, '[DOM] Ô nhập chưa gửi đi — đã tự thử gửi lại bằng Enter.');
                      }
                    }
                  }

                  var isNewTurn = (curCount > baselineCount) || (elapsedSinceSend >= 3500 && current !== baselineText);
                  if (current.length > 0 && isNewTurn) {
                    if (current !== lastObserved || !hasChanged) {
                      lastObserved = current;
                      hasChanged = true;
                      window.__dntHasChanged = true;
                      window.__dntLastObserved = current;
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
                  var hasActions = hasFinalResponseActions();
                  var requiredStableMs = stableMs;
                  if (!hasActions) {
                    requiredStableMs = (lastObserved.length < 220)
                      ? Math.max(stableMs, 18000)
                      : Math.max(stableMs, 14000);
                  }
                  if (hasChanged && !generating && idleStreak >= 2 && elapsedStable >= requiredStableMs) {
                    phase = 'DONE';
                    cleanupMyTimers();
                    AndroidAiBridge.onStatusWithRun(myRunId, 'Đã nhận xong phản hồi (' + lastObserved.length + ' ký tự).');
                    AndroidAiBridge.onResponseReadyWithRun(myRunId, lastObserved);
                  } else if (Date.now() - startTs > maxWaitMs) {
                    phase = 'DONE';
                    cleanupMyTimers();
                    var finalOut = hasChanged ? lastObserved : '';
                    AndroidAiBridge.onStatusWithRun(
                      myRunId,
                      'Chạm trần chờ (' + Math.round(maxWaitMs / 1000) + 's), ' +
                        (hasChanged ? ('thu kết quả mới (' + finalOut.length + ' ký tự).') : 'chưa có phản hồi mới nào (trả rỗng để tự thử lại).')
                    );
                    AndroidAiBridge.onResponseReadyWithRun(myRunId, finalOut);
                  }
                }

                function startPollingPhase() {
                  phase = 'POLLING';
                  lastObserved = baselineText;
                  hasChanged = false;
                  window.__dntHasChanged = false;
                  window.__dntLastObserved = '';
                  lastChangeTs = Date.now();
                  startTs = Date.now();
                  idleStreak = 0;

                  var myPollTimer = setInterval(doPollTick, 1200);
                  window.__dntPollTimer = myPollTimer;
                  window.__dntActiveTimers.push(myPollTimer);
                }

                function doSendClick() {
                  if (isStaleRun() || phase !== 'WAIT_SEND') return;
                  sendAttempts++;
                  var sendBtn = findSendButton();
                  if (sendBtn) {
                    sendBtn.click();
                    AndroidAiBridge.onStatusWithRun(myRunId, '[DOM] Bơm lệnh vào <' + (activeInput ? activeInput.tagName : 'INPUT') + '> & bấm Gửi (lần ' + sendAttempts + ', baselineReplies=' + baselineCount + ').');
                    startPollingPhase();
                    return;
                  }
                  if (sendAttempts < 3 && activeInput) {
                    // Nudge Quill/Angular to enable the Send button and retry in 1.2s
                    dispatchQuillInputEvents(activeInput);
                    sendReadyTs = Date.now() + 1150;
                    var retryTimer = setTimeout(doSendClick, 1200);
                    window.__dntActiveTimers.push(retryTimer);
                    return;
                  }
                  if (activeInput) {
                    fireEnterKey(activeInput);
                    AndroidAiBridge.onStatusWithRun(myRunId, '[DOM] Bơm lệnh vào <' + activeInput.tagName + '> & gửi bằng Enter sau ' + sendAttempts + ' lần tìm nút (baselineReplies=' + baselineCount + ').');
                  }
                  startPollingPhase();
                }

                function injectAndWatch() {
                  if (isStaleRun() || phase === 'DONE') return;
                  baselineText = getLatestReplyText();
                  baselineCount = getReplyCount();
                  var input = findInputBox();
                  if (!input) {
                    phase = 'DONE';
                    cleanupMyTimers();
                    AndroidAiBridge.onStatusWithRun(myRunId, 'Không tìm thấy ô nhập liệu (kiểm tra lại đăng nhập AI này).');
                    AndroidAiBridge.onResponseReadyWithRun(myRunId, '');
                    return;
                  }
                  activeInput = input;
                  sendAttempts = 0;
                  postSendRetried = false;
                  fillEditorCleanly(input, promptText);
                  phase = 'WAIT_SEND';
                  sendReadyTs = Date.now() + 750;
                  var mySendTimer = setTimeout(doSendClick, 800);
                  window.__dntActiveTimers.push(mySendTimer);
                }

                function doPreWaitTick() {
                  if (isStaleRun() || phase !== 'PRE_WAIT') return;
                  var curPreText = getLatestReplyText();
                  if (!isStillGenerating()) {
                    preIdleCount++;
                    if (preIdleCount >= 2) {
                      if (window.__dntIdleWaitTimer) { clearInterval(window.__dntIdleWaitTimer); window.__dntIdleWaitTimer = null; }
                      AndroidAiBridge.onStatusWithRun(myRunId, '[DOM] AI đã rảnh sau ' + Math.round((Date.now() - preWaitStart) / 1000) + 's chờ — bắt đầu bơm lệnh mới.');
                      injectAndWatch();
                    }
                  } else {
                    preIdleCount = 0;
                    var waitedMs = Date.now() - preWaitStart;
                    // Cap stuck pre-wait to 45s (if reply unchanged) or 120s max, so a stuck DOM indicator never locks out a slot for 600s!
                    if ((waitedMs >= 45000 && curPreText === preBaselineText) || waitedMs >= 120000) {
                      if (window.__dntIdleWaitTimer) { clearInterval(window.__dntIdleWaitTimer); window.__dntIdleWaitTimer = null; }
                      var stopBtn = findStopButton();
                      if (stopBtn) { try { stopBtn.click(); } catch (e) {} }
                      AndroidAiBridge.onStatusWithRun(myRunId, '[DOM] Quá trần chờ rảnh (' + Math.round(waitedMs / 1000) + 's) — tự giải phóng khóa & bơm lệnh mới.');
                      injectAndWatch();
                    }
                  }
                }

                window.__dntTick = function() {
                  if (isStaleRun() || phase === 'DONE') return;
                  if (phase === 'PRE_WAIT') {
                    doPreWaitTick();
                  } else if (phase === 'WAIT_SEND' && Date.now() >= sendReadyTs) {
                    doSendClick();
                  } else if (phase === 'POLLING') {
                    doPollTick();
                  }
                };

                // Pre-send lock: avoid stacking a new prompt while AI is genuinely streaming
                if (isStillGenerating()) {
                  phase = 'PRE_WAIT';
                  preIdleCount = 0;
                  preWaitStart = Date.now();
                  preBaselineText = getLatestReplyText();
                  AndroidAiBridge.onStatusWithRun(myRunId, 'AI đang chạy dở lệnh trước — tạm giữ lệnh mới tối đa 45s, chờ xong mới gửi...');
                  var myIdleTimer = setInterval(doPreWaitTick, 2000);
                  window.__dntIdleWaitTimer = myIdleTimer;
                  window.__dntActiveTimers.push(myIdleTimer);
                } else {
                  injectAndWatch();
                }
              } catch (err) {
                AndroidAiBridge.onStatusWithRun(myRunId, 'Lỗi JS Bridge: ' + err.message);
                AndroidAiBridge.onResponseReadyWithRun(myRunId, '');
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
