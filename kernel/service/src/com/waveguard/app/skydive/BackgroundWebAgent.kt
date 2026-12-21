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

/** Lightweight off-screen WebView runner for background web tasks ("Sallu background me ..."). */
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
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    pageDone?.let { d -> if (!d.isCompleted) d.complete(url) }
                }
            }
            webView = this
        }
    }

    suspend fun openAndRead(url: String): String {
        val full = if (url.startsWith("http")) url else "https://$url"
        val loaded = CompletableDeferred<String>()
        main.post {
            pageDone = loaded
            ensureView().loadUrl(full)
        }
        val finalUrl = withTimeoutOrNull(12_000) { loaded.await() } ?: return "Background page load timed out"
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

    suspend fun runJs(js: String): String {
        val res = CompletableDeferred<String>()
        main.post {
            val wv = webView
            if (wv == null) {
                res.complete("No background page open")
                return@post
            }
            wv.evaluateJavascript(js) { out -> res.complete(out?.trim('"') ?: "ok") }
        }
        return withTimeoutOrNull(4_000) { res.await() } ?: "ok"
    }

    override fun close() {
        main.post {
            webView?.stopLoading()
            webView?.destroy()
            webView = null
        }
    }
}
