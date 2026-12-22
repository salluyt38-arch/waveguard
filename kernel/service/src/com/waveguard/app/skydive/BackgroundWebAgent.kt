package com.waveguard.app.skydive

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Off-screen WebView runner for background web tasks ("Sallu background me ..."). */
internal class BackgroundWebAgent(private val context: Context) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var pageDone: CompletableDeferred<String>? = null

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureView(): WebView {
        webView?.let { return it }
        return WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            android.webkit.CookieManager.getInstance().setAcceptCookie(true)
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    pageDone?.let { d -> if (!d.isCompleted) d.complete(url) }
                }
            }
            webView = this
        }
    }

    suspend fun openUrl(url: String): String {
        val full = if (url.startsWith("http")) url else "https://$url"
        val loaded = CompletableDeferred<String>()
        main.post {
            pageDone = loaded
            ensureView().loadUrl(full)
        }
        return withTimeoutOrNull(12_000) { loaded.await() } ?: full
    }

    suspend fun openAndRead(url: String): String {
        val finalUrl = openUrl(url)
        val summary = CompletableDeferred<String>()
        main.post {
            val wv = webView
            if (wv == null) {
                summary.complete("WebView closed")
                return@post
            }
            wv.evaluateJavascript("(function(){return document.title + ' - ' + (document.body?document.body.innerText:'').slice(0,220);})()") { raw ->
                summary.complete(raw?.trim('"')?.replace("\\n", " ")?.ifBlank { finalUrl } ?: finalUrl)
            }
        }
        return withTimeoutOrNull(4_000) { summary.await() } ?: finalUrl
    }

    suspend fun extractDom(): String {
        val res = CompletableDeferred<String>()
        val js = """
            (function(){
              var els = document.querySelectorAll('input,textarea,select,button,a,[role=button]');
              var out = ['URL: ' + location.href, 'Title: ' + document.title];
              var idx = 0;
              window.__wgEls = [];
              for (var i = 0; i < els.length && idx < 35; i++) {
                var e = els[i];
                var r = e.getBoundingClientRect();
                if (r.width <= 0 || r.height <= 0) continue;
                window.__wgEls.push(e);
                var tag = e.tagName.toLowerCase();
                var lbl = (e.innerText || e.placeholder || e.getAttribute('aria-label') || e.name || e.type || '').trim().replace(/\s+/g,' ').slice(0,50);
                out.push('[' + idx + '] <' + tag + '> ' + lbl);
                idx++;
              }
              return out.join('\n');
            })()
        """.trimIndent()
        main.post {
            val wv = webView
            if (wv == null) {
                res.complete("")
                return@post
            }
            wv.evaluateJavascript(js) { raw ->
                val clean = raw?.trim('"')?.replace("\\n", "\n")?.replace("\\\"", "\"").orEmpty()
                res.complete(clean)
            }
        }
        return withTimeoutOrNull(4_000) { res.await() }.orEmpty()
    }

    suspend fun actDom(action: String, idx: Int, text: String = ""): Boolean {
        val res = CompletableDeferred<Boolean>()
        val safeText = JSONObject.quote(text)
        val js = if (action == "js_type") {
            """
            (function(){
              var e = (window.__wgEls || [])[$idx];
              if (!e) return false;
              e.focus();
              e.value = $safeText;
              e.dispatchEvent(new Event('input', {bubbles:true}));
              e.dispatchEvent(new Event('change', {bubbles:true}));
              return true;
            })()
            """.trimIndent()
        } else {
            """
            (function(){
              var e = (window.__wgEls || [])[$idx];
              if (!e) return false;
              e.click();
              return true;
            })()
            """.trimIndent()
        }
        main.post {
            val wv = webView
            if (wv == null) {
                res.complete(false)
                return@post
            }
            wv.evaluateJavascript(js) { raw -> res.complete(raw == "true") }
        }
        return withTimeoutOrNull(4_000) { res.await() } ?: false
    }

    override fun close() {
        main.post {
            webView?.stopLoading()
            webView?.destroy()
            webView = null
        }
    }
}
