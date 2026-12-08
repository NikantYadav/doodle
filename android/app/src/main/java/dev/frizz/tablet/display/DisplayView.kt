package dev.frizz.tablet.display

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList

/** Pure rules for the `display` card (CONTRACT.md "Display"). */
object DisplayLogic {
    /** The hub wraps a fragment of at most 40 KB into a complete page with its house stylesheet; this is the tablet's own ceiling. */
    const val MAX_HTML = 256 * 1024
    const val DOC_URL = "https://frizz-display.invalid/display.html"

    /** The contract's policy (default-src 'none'; style-src 'unsafe-inline'; img-src data:) plus everything else explicitly off. */
    const val CSP = "default-src 'none'; style-src 'unsafe-inline'; img-src data:; script-src 'none'; font-src 'none'; connect-src 'none'; " +
        "frame-src 'none'; child-src 'none'; worker-src 'none'; object-src 'none'; media-src 'none'; base-uri 'none'; form-action 'none'; sandbox"

    /** Empty or oversized html falls back to a text card with the title. */
    fun usable(html: String?): Boolean = !html.isNullOrBlank() && html.toByteArray(Charsets.UTF_8).size <= MAX_HTML

    private val ROOT = Regex("<html\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val THEME_ATTR = Regex("""\bdata-theme\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)""", RegexOption.IGNORE_CASE)

    /** The root is `<html data-theme="auto">`; `auto` becomes [theme] (light or dark). A document without the attribute gets it. */
    fun applyTheme(html: String, theme: String): String {
        val t = if (theme == "light") "light" else "dark"
        val m = ROOT.find(html) ?: return html
        val tag = m.value
        val fixed = if (THEME_ATTR.containsMatchIn(tag)) tag.replace(THEME_ATTR, "data-theme=\"$t\"") else tag.dropLast(1) + " data-theme=\"$t\">"
        return html.substring(0, m.range.first) + fixed + html.substring(m.range.last + 1)
    }

    /** Tags that could resolve or prefetch a host without a request the interceptor sees, and meta refresh. */
    private val HINTS = Regex("<link\\b[^>]*\\brel\\s*=\\s*[\"']?(?:dns-prefetch|preconnect|prefetch|prerender|preload|modulepreload)[^>]*>", RegexOption.IGNORE_CASE)
    private val BASE = Regex("<base\\b[^>]*>", RegexOption.IGNORE_CASE)
    private val REFRESH = Regex("<meta\\b[^>]*http-equiv\\s*=\\s*[\"']?refresh[^>]*>", RegexOption.IGNORE_CASE)

    fun sanitize(html: String): String = html.replace(HINTS, "").replace(BASE, "").replace(REFRESH, "")

    fun document(html: String, theme: String): String = sanitize(applyTheme(html, theme))
}

interface DisplayHost {
    fun onUnresponsive()
    fun onRendererGone(crashed: Boolean)
}

/**
 * The WebView that shows one `display` document. Layers:
 *  1. JavaScript is OFF, there is no JS interface and no message listener at all.
 *  2. The page is served from memory by shouldInterceptRequest under a fake host; every other request gets 403 and is recorded in [blocked];
 *     blockNetworkLoads is on as well.
 *  3. The response carries the CSP header ([DisplayLogic.CSP]) and X-DNS-Prefetch-Control: off; file and content access are off.
 *  4. All navigation (links, redirects, form posts, window.open) is refused; windows, permissions, dialogs, downloads and file choosers are denied.
 * The close button lives outside this view (ScreenChrome), so the page can neither cover nor imitate it.
 */
class DisplayView(context: Context, private val host: DisplayHost) {
    /** URLs that were refused (requests, navigations); for tests and the log. */
    val blocked = CopyOnWriteArrayList<String>()
    @Volatile var documentServed = 0; private set
    @Volatile var navigationAttempts = 0; private set
    @Volatile private var html = ""
    @Volatile private var theme = "dark"
    private var destroyed = false

    @SuppressLint("SetJavaScriptEnabled")
    val webView: WebView = WebView(context).also { wv ->
        wv.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        wv.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        wv.settings.apply {
            javaScriptEnabled = false
            domStorageEnabled = false; databaseEnabled = false
            allowFileAccess = false; allowContentAccess = false
            @Suppress("DEPRECATION") run { allowFileAccessFromFileURLs = false; allowUniversalAccessFromFileURLs = false }
            blockNetworkLoads = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportMultipleWindows(false); javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
            setSupportZoom(false); builtInZoomControls = false
            safeBrowsingEnabled = false
            textZoom = 100
        }
        wv.setDownloadListener(null)
        wv.isHapticFeedbackEnabled = false
        wv.overScrollMode = android.view.View.OVER_SCROLL_NEVER
        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false)
        wv.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: android.webkit.PermissionRequest) { request.deny() }
            override fun onGeolocationPermissionsShowPrompt(origin: String, cb: android.webkit.GeolocationPermissions.Callback) { cb.invoke(origin, false, false) }
            override fun onCreateWindow(view: WebView, d: Boolean, g: Boolean, m: android.os.Message?) = false
            override fun onJsAlert(view: WebView, url: String?, message: String?, result: android.webkit.JsResult): Boolean { result.cancel(); return true }
            override fun onJsConfirm(view: WebView, url: String?, message: String?, result: android.webkit.JsResult): Boolean { result.cancel(); return true }
            override fun onJsPrompt(view: WebView, url: String?, message: String?, defaultValue: String?, result: android.webkit.JsPromptResult): Boolean { result.cancel(); return true }
            override fun onShowFileChooser(w: WebView, cb: android.webkit.ValueCallback<Array<android.net.Uri>>?, p: FileChooserParams?): Boolean { cb?.onReceiveValue(null); return true }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, r: WebResourceRequest): WebResourceResponse? {
                val url = r.url.toString()
                if (r.isForMainFrame && url == DisplayLogic.DOC_URL && r.method == "GET") {
                    documentServed++
                    val body = DisplayLogic.document(html, theme).toByteArray(Charsets.UTF_8)
                    return WebResourceResponse(
                        "text/html", "utf-8", 200, "OK",
                        mapOf(
                            "Content-Security-Policy" to DisplayLogic.CSP, "X-DNS-Prefetch-Control" to "off", "Cache-Control" to "no-store",
                            "Referrer-Policy" to "no-referrer", "X-Content-Type-Options" to "nosniff",
                        ),
                        ByteArrayInputStream(body),
                    )
                }
                blocked += url
                return WebResourceResponse("text/plain", "utf-8", 403, "Blocked", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))
            }

            override fun shouldOverrideUrlLoading(view: WebView, r: WebResourceRequest): Boolean {
                navigationAttempts++; blocked += "nav:" + r.url
                return true                                    // no navigation, ever
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (url != DisplayLogic.DOC_URL && url != "about:blank") { navigationAttempts++; blocked += "page:$url"; view.stopLoading(); view.loadUrl("about:blank") }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                host.onRendererGone(detail.didCrash()); return true
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_CLIENT_BASIC_USAGE)) {
            WebViewCompat.setWebViewRenderProcessClient(wv, object : androidx.webkit.WebViewRenderProcessClient() {
                override fun onRenderProcessUnresponsive(view: WebView, renderer: androidx.webkit.WebViewRenderProcess?) { host.onUnresponsive() }
                override fun onRenderProcessResponsive(view: WebView, renderer: androidx.webkit.WebViewRenderProcess?) {}
            })
        }
    }

    /** Shows [doc] (a complete document with `data-theme="auto"`); also used to replace the content in place and on a theme change. */
    fun load(doc: String, theme: String) {
        if (destroyed) return
        html = doc; this.theme = theme
        webView.loadUrl(DisplayLogic.DOC_URL)
    }

    fun terminateRenderer(): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_VIEW_RENDERER_TERMINATE)) return false
        return try { WebViewCompat.getWebViewRenderProcess(webView)?.terminate() == true } catch (_: Exception) { false }
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        try {
            webView.stopLoading(); webView.loadUrl("about:blank"); webView.onPause()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.removeAllViews(); webView.destroy()
        } catch (_: Exception) {}
        html = ""
    }
}
