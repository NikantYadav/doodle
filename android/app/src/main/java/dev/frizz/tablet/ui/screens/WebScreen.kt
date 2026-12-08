package dev.frizz.tablet.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.frizz.tablet.service.Screen
import dev.frizz.tablet.service.UiHandler
import dev.frizz.tablet.service.UiState
import dev.frizz.tablet.tools.UrlPolicy
import dev.frizz.tablet.ui.LocalPalette

/** The decision the in-app browser takes for every navigation: https only (intent:, file:, http:, javascript:, ... are blocked). */
fun allowWebNavigation(url: String?): Boolean = UrlPolicy.isAllowed(url)

/**
 * open_url: an https-only in-app browser. No JavaScript bridge, no file / content access, no mixed content, no popups, no downloads.
 * The host name is always visible in the bar; the close button is the shared chrome's.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebScreen(w: Screen.Web, ui: UiState, handler: UiHandler?) {
    val pal = LocalPalette.current
    var host by remember(w.url) { mutableStateOf(UrlPolicy.host(w.url)) }
    var progress by remember(w.url) { mutableFloatStateOf(0f) }
    var canBack by remember(w.url) { mutableStateOf(false) }
    val ref = remember { arrayOfNulls<WebView>(1) }
    BackHandler(enabled = canBack) { ref[0]?.goBack() }
    ScreenChrome(
        title = host.ifBlank { "Web" }, ui = ui, onClose = { handler?.dismissScreen() },
        actions = { if (w.title.isNotBlank()) androidx.compose.material3.Text(w.title.take(60), color = pal.textDim, fontSize = 16.sp, maxLines = 1) },
    ) {
        Box(Modifier.fillMaxSize().background(pal.bg)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { c ->
                    WebView(c).also { wv ->
                        ref[0] = wv
                        wv.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        wv.settings.apply {
                            javaScriptEnabled = true       // pages need it; there is NO addJavascriptInterface / bridge
                            domStorageEnabled = true
                            allowFileAccess = false; allowContentAccess = false
                            @Suppress("DEPRECATION") run { allowFileAccessFromFileURLs = false; allowUniversalAccessFromFileURLs = false }
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            setSupportMultipleWindows(false)
                            javaScriptCanOpenWindowsAutomatically = false
                            setGeolocationEnabled(false)
                            builtInZoomControls = true; displayZoomControls = false
                        }
                        wv.setDownloadListener(null)
                        wv.webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView, p: Int) { progress = p / 100f }
                            override fun onPermissionRequest(request: android.webkit.PermissionRequest) { request.deny() }
                            override fun onGeolocationPermissionsShowPrompt(origin: String, cb: android.webkit.GeolocationPermissions.Callback) { cb.invoke(origin, false, false) }
                            override fun onCreateWindow(view: WebView, d: Boolean, g: Boolean, m: android.os.Message?) = false
                        }
                        wv.webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, r: WebResourceRequest): Boolean = !allowWebNavigation(r.url.toString())
                            override fun onPageStarted(view: WebView, url: String?, f: Bitmap?) {
                                host = UrlPolicy.host(url).ifBlank { host }; canBack = view.canGoBack()
                            }
                            override fun onPageFinished(view: WebView, url: String?) { canBack = view.canGoBack() }
                        }
                        wv.loadUrl(w.url)
                    }
                },
                onRelease = { wv -> ref[0] = null; destroyWebView(wv) },
            )
            if (progress in 0.01f..0.99f) Box(Modifier.align(Alignment.TopStart).fillMaxWidth(progress).height(3.dp).background(pal.accent))
        }
    }
}

