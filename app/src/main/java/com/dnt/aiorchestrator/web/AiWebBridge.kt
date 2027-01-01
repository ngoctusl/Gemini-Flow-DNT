package com.dnt.aiorchestrator.web

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.dnt.aiorchestrator.model.AiSlot
import com.dnt.aiorchestrator.model.PreferredWebMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

class AiWebBridge(
    private val context: Context,
    private val onLog: (String) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val webViews = LinkedHashMap<AiSlot, WebView>()
    private val pendingReplies = LinkedHashMap<AiSlot, CompletableDeferred<String>>()
    private val pendingReadyChecks = LinkedHashMap<AiSlot, CompletableDeferred<Boolean>>()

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
            }
            webChromeClient = WebChromeClient()
            addJavascriptInterface(JsCallback(slot), "AndroidAiBridge")
            loadUrl(initialUrl)
        }

        webViews[slot] = wv
        return wv
    }

    suspend fun openFreshNewChat(
        slot: AiSlot,
        baseUrl: String,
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

        if (ready && preferredWebMode != PreferredWebMode.DEFAULT) {
            trySelectPreferredWebMode(slot, preferredWebMode)
            delay(800L)
        }
        onLog("[${slot.shortLabel}] ${if (ready) "Đã sẵn sàng!" else "Tải hơi chậm, tiếp tục thử gửi lệnh."}")
        return ready
    }

    private fun trySelectPreferredWebMode(slot: AiSlot, mode: PreferredWebMode) {
        val wv = webViews[slot] ?: return
        val kw = JSONObject.quote(mode.jsKeyword)
        val js = """
            (function() {
              try {
                var kw = ($kw).toLowerCase();
                if (!kw) return;
                var buttons = document.querySelectorAll('button, [role="button"], [role="menuitem"]');
                for (var i = 0; i < buttons.length; i++) {
                  var b = buttons[i];
                  var txt = ((b.innerText || b.getAttribute('aria-label') || '')).toLowerCase();
                  if (txt.indexOf(kw) >= 0 && b.offsetParent !== null) {
                    b.click();
                    AndroidAiBridge.onStatus('Đã tự chọn chế độ web ưu tiên: ' + kw);
                    return;
                  }
                }
              } catch (e) {}
            })();
        """.trimIndent()
        mainHandler.post { wv.evaluateJavascript(js, null) }
    }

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

    suspend fun sendPromptAndWait(
        slot: AiSlot,
        prompt: String,
        stableSeconds: Int,
        timeoutMs: Long = 240_000L
    ): String {
        val wv = webViews[slot] ?: throw IllegalStateException("Chưa khởi tạo WebView cho ${slot.shortLabel}")
        val deferred = CompletableDeferred<String>()
        pendingReplies[slot] = deferred

        val jsPayload = buildSendAndWatchJs(prompt, stableSeconds.coerceIn(3, 20) * 1000)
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

    private fun buildSendAndWatchJs(prompt: String, stableMs: Int): String {
        val escapedPrompt = JSONObject.quote(prompt)
        return """
            (function() {
              try {
                if (window.__dntPollTimer) { clearInterval(window.__dntPollTimer); }
                var promptText = $escapedPrompt;
                var stableMs = $stableMs;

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

                function isStillGenerating() {
                  var stopBtns = document.querySelectorAll(
                    'button[aria-label*="Stop"], button[aria-label*="Dừng"], button[data-testid="stop-button"], button[aria-label*="Cancel"]'
                  );
                  for (var i = 0; i < stopBtns.length; i++) {
                    if (stopBtns[i].offsetParent !== null) return true;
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

                var baselineText = getLatestReplyText();
                var input = findInputBox();
                if (!input) {
                  AndroidAiBridge.onStatus('Không tìm thấy ô nhập liệu (kiểm tra lại đăng nhập AI này).');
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

                  window.__dntPollTimer = setInterval(function() {
                    var current = getLatestReplyText();
                    var generating = isStillGenerating();
                    if (current.length > 0 && current !== baselineText) {
                      if (current !== lastObserved) {
                        lastObserved = current;
                        hasChanged = true;
                        lastChangeTs = Date.now();
                      }
                    }
                    var elapsedStable = Date.now() - lastChangeTs;
                    if (hasChanged && !generating && elapsedStable >= stableMs) {
                      clearInterval(window.__dntPollTimer);
                      AndroidAiBridge.onStatus('Đã nhận xong phản hồi (' + lastObserved.length + ' ký tự).');
                      AndroidAiBridge.onResponseReady(lastObserved);
                    } else if (Date.now() - startTs > 230000) {
                      clearInterval(window.__dntPollTimer);
                      AndroidAiBridge.onResponseReady(lastObserved || '');
                    }
                  }, 1200);
                }, 700);
              } catch (err) {
                AndroidAiBridge.onStatus('Lỗi JS Bridge: ' + err.message);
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
