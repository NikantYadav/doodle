package dev.frizz.tablet.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.frizz.tablet.media.MediaAction
import dev.frizz.tablet.service.MediaBus
import dev.frizz.tablet.service.Screen
import dev.frizz.tablet.service.UiHandler
import dev.frizz.tablet.service.UiState
import dev.frizz.tablet.ui.LocalPalette
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.Color

/** The identifier we give YouTube as the embedding "app": https://<application id>. Used as the Referer (baseUrl) AND as `origin`. */
const val EMBED_ORIGIN = "https://dev.frizz.tablet"

/** Pure: the host page for the official IFrame Player API. [videoId] must already be validated (11 chars [A-Za-z0-9_-]). */
fun youtubeEmbedHtml(videoId: String): String = """<!doctype html><html><head>
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="strict-origin-when-cross-origin">
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}iframe,#p{position:absolute;left:0;top:0;width:100%;height:100%;border:0}</style>
</head><body><div id="p"></div><script>
function log(m){console.log('FRIZZ:'+m)}
var player=null;
var t=document.createElement('script');t.src='https://www.youtube.com/iframe_api';t.onerror=function(){log('error:-1')};document.head.appendChild(t);
function onYouTubeIframeAPIReady(){
  player=new YT.Player('p',{width:'100%',height:'100%',videoId:'$videoId',
    playerVars:{autoplay:1,playsinline:1,rel:0,fs:0,enablejsapi:1,origin:'$EMBED_ORIGIN'},
    events:{onReady:function(e){log('ready');e.target.playVideo()},
            onStateChange:function(e){log('state:'+e.data)},
            onError:function(e){log('error:'+e.data)},
            onAutoplayBlocked:function(){log('blocked')}}});
}
function fz(c,a){ if(!player||!player.playVideo)return;
  if(c==='play')player.playVideo(); else if(c==='pause')player.pauseVideo();
  else if(c==='stop'){player.pauseVideo();player.seekTo(0,true)}
  else if(c==='seek'){player.seekTo(Math.max(0,player.getCurrentTime()+a),true)} }
</script></body></html>"""

private fun openInYouTubeApp(ctx: android.content.Context, id: String) {
    val uri = Uri.parse("https://www.youtube.com/watch?v=$id")
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.youtube").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {
        try { ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun VideoScreen(v: Screen.Video, ui: UiState, handler: UiHandler?) {
    val pal = LocalPalette.current
    val ctx = LocalContext.current
    var error by remember(v.videoId, v.nonce) { mutableIntStateOf(0) }
    val webRef = remember { arrayOfNulls<WebView>(1) }

    LaunchedEffect(v.videoId, v.nonce) {
        MediaBus.commands.collect { c ->
            val js = when (c.action) {
                MediaAction.PLAY -> "fz('play')"
                MediaAction.PAUSE -> "fz('pause')"
                MediaAction.STOP -> "fz('stop')"
                MediaAction.FORWARD -> "fz('seek',${c.seconds})"
                MediaAction.BACK -> "fz('seek',-${c.seconds})"
                MediaAction.FULLSCREEN -> null
            }
            if (js != null) webRef[0]?.evaluateJavascript(js, null)
        }
    }

    ScreenChrome(
        title = v.title.ifBlank { "Video" }, ui = ui, onClose = { handler?.dismissScreen() }, showBar = !v.fullscreen,
        actions = { if (!v.fullscreen) ChromeButton("Full screen", { handler?.toggleVideoFullscreen() }) else ChromeButton("Exit full screen", { handler?.toggleVideoFullscreen() }) },
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val landscape = maxWidth > maxHeight
            // 16:9 player that fits the space; nothing is ever drawn on top of it (YouTube policy), info goes below / beside.
            val infoH = if (v.fullscreen || landscape) 0.dp else 150.dp
            val availH = maxHeight - infoH
            val byWidth = maxWidth * 9 / 16
            val h = if (byWidth <= availH) byWidth else availH
            val w = h * 16 / 9
            Column(Modifier.fillMaxSize().background(if (v.fullscreen) Color.Black else Color.Transparent), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = if (v.fullscreen) Arrangement.Center else Arrangement.Top) {
                Box(Modifier.width(w).height(h).background(Color.Black), contentAlignment = Alignment.Center) {
                    if (error == 0) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { c ->
                                WebView(c).also { wv ->
                                    webRef[0] = wv
                                    wv.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                                    wv.setBackgroundColor(android.graphics.Color.BLACK)
                                    wv.settings.apply {
                                        javaScriptEnabled = true            // required by the IFrame API; there is NO addJavascriptInterface
                                        domStorageEnabled = true
                                        mediaPlaybackRequiresUserGesture = false
                                        allowFileAccess = false; allowContentAccess = false
                                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                        setSupportMultipleWindows(false)
                                    }
                                    wv.webChromeClient = object : WebChromeClient() {
                                        override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                                            val t = m.message()
                                            if (!t.startsWith("FRIZZ:")) return false
                                            val msg = t.removePrefix("FRIZZ:")
                                            when {
                                                msg.startsWith("state:") -> handler?.videoState(msg.removePrefix("state:").toIntOrNull() == 1 || msg.removePrefix("state:").toIntOrNull() == 3)
                                                msg.startsWith("error:") -> { val code = msg.removePrefix("error:").toIntOrNull() ?: -1; handler?.videoError(code); error = code }
                                            }
                                            return true
                                        }
                                    }
                                    wv.webViewClient = object : WebViewClient() {
                                        // Branding links (logo, title) open in the YouTube app / browser; the player page itself never navigates.
                                        override fun shouldOverrideUrlLoading(view: WebView, r: WebResourceRequest): Boolean {
                                            if (r.isForMainFrame) {
                                                if (r.url.scheme == "https" && dev.frizz.tablet.tools.UrlPolicy.isYouTube(r.url.toString())) {
                                                    try { ctx.startActivity(Intent(Intent.ACTION_VIEW, r.url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                                                }
                                                return true
                                            }
                                            return false
                                        }
                                    }
                                    // baseUrl = the Referer YouTube sees (API client identification; without it the player answers error 153)
                                    wv.loadDataWithBaseURL("$EMBED_ORIGIN/", youtubeEmbedHtml(v.videoId), "text/html", "utf-8", null)
                                }
                            },
                            onRelease = { wv -> webRef[0] = null; destroyWebView(wv) },
                        )
                    } else {
                        Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text(
                                if (error in listOf(101, 150, 153)) "The owner doesn't allow this video to be played in other apps."
                                else "This video can't be played here.",
                                fontSize = 22.sp, color = Color.White, textAlign = TextAlign.Center, fontWeight = FontWeight.Medium,
                            )
                            ChromeButton("Open in YouTube", { openInYouTubeApp(ctx, v.videoId) }, emphasised = true)
                        }
                    }
                }
                if (infoH > 0.dp) Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(v.title, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = pal.text, maxLines = 2)
                    if (v.subtitle.isNotBlank()) Text(v.subtitle, fontSize = 18.sp, color = pal.textDim, maxLines = 1)
                    Text("Say “Hey Jarvis”, then “pause”, “skip 30 seconds” or “close”", fontSize = 15.sp, color = pal.textFaint)
                }
            }
        }
    }
    DisposableEffect(Unit) { onDispose { webRef[0]?.let { destroyWebView(it) }; webRef[0] = null; handlerVideoStopped(handler) } }
}

private fun handlerVideoStopped(h: UiHandler?) { h?.videoState(false) }

/** Frees a WebView for good (RAM is tight on the 2 GB tablet): stop loading, blank it, detach, destroy. */
fun destroyWebView(wv: WebView) {
    try {
        wv.stopLoading(); wv.loadUrl("about:blank"); wv.onPause()
        (wv.parent as? ViewGroup)?.removeView(wv)
        wv.removeAllViews(); wv.destroy()
    } catch (_: Exception) {}
}
