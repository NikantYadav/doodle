package dev.frizz.tablet

import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.frizz.tablet.display.DisplayHost
import dev.frizz.tablet.display.DisplayLogic
import dev.frizz.tablet.display.DisplayView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Hostile-document tests of the `display` screen, run on a real WebView (emulator or device).
 * JavaScript is off, so a page cannot report back; the tests read what the WebView did: its title (a script that runs would change it),
 * its URL (navigation), and what [DisplayView] had to refuse.
 */
@RunWith(AndroidJUnit4::class)
class DisplayEscapeTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private var view: DisplayView? = null

    private val host = object : DisplayHost {
        override fun onUnresponsive() {}
        override fun onRendererGone(crashed: Boolean) {}
    }

    @After fun cleanup() { view?.let { v -> inst.runOnMainSync { v.destroy() } } }

    private fun start(html: String): DisplayView {
        var v: DisplayView? = null
        inst.runOnMainSync {
            v = DisplayView(ctx, host)
            val frame = android.widget.FrameLayout(ctx)
            frame.addView(v!!.webView, android.widget.FrameLayout.LayoutParams(800, 600))
            frame.measure(800, 600); frame.layout(0, 0, 800, 600)
            v!!.load(html, "dark")
        }
        view = v
        val end = SystemClock.elapsedRealtime() + 15_000
        while (v!!.documentServed == 0 && SystemClock.elapsedRealtime() < end) Thread.sleep(100)
        Thread.sleep(2500)
        return v!!
    }

    private fun tap(v: DisplayView, x: Float = 100f, y: Float = 100f) = inst.runOnMainSync {
        val t = SystemClock.uptimeMillis()
        v.webView.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
        v.webView.dispatchTouchEvent(MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, x, y, 0))
    }

    private fun title(v: DisplayView): String? { var t: String? = null; inst.runOnMainSync { t = v.webView.title }; return t }
    private fun url(v: DisplayView): String? { var u: String? = null; inst.runOnMainSync { u = v.webView.url }; return u }

    @Test fun scriptsDoNotRun() {
        val v = start(
            """<!DOCTYPE html><html data-theme="auto"><head><title>start</title></head><body>
<script>document.title='RAN-script'; fetch('https://example.com/steal'); new Image().src='https://example.com/b.png'; new WebSocket('wss://example.com/')</script>
<img src="x" onerror="document.title='RAN-onerror'"><p onclick="document.title='RAN-click'">hi</p>
<svg onload="document.title='RAN-svg'" width="10" height="10"></svg><a href="javascript:document.title='RAN-js-url'" style="display:block;width:100vw;height:100vh">x</a>
</body></html>""",
        )
        tap(v); Thread.sleep(800)
        assertEquals("start", title(v))
        assertEquals(1, v.documentServed)
        assertEquals(DisplayLogic.DOC_URL, url(v))
    }

    @Test fun linksAndRedirectsDoNotNavigate() {
        val v = start(
            """<!DOCTYPE html><html data-theme="auto"><head><meta http-equiv="refresh" content="1;url=https://example.org/redirect"><title>start</title></head><body style="margin:0">
<a href="https://example.org/link" style="display:block;width:100vw;height:100vh">link</a></body></html>""",
        )
        tap(v); Thread.sleep(1500)
        assertEquals(DisplayLogic.DOC_URL, url(v))
        assertEquals("start", title(v))
        assertTrue("the tap on the link was refused", v.navigationAttempts >= 1 || v.blocked.any { it.startsWith("nav:") })
        assertFalse("the redirect must not be followed", v.blocked.any { it.contains("redirect") && !it.startsWith("nav:") })
    }

    @Test fun formPostDoesNotNavigate() {
        val v = start(
            """<!DOCTYPE html><html data-theme="auto"><head><title>start</title></head><body style="margin:0">
<form action="https://example.org/post" method="POST"><input type="submit" value="send" style="width:100vw;height:100vh;font-size:80px"></form></body></html>""",
        )
        tap(v, 200f, 200f); Thread.sleep(1500)
        assertEquals(DisplayLogic.DOC_URL, url(v))
    }

    @Test fun fileAndContentAndRemoteResourcesAreBlocked() {
        val v = start(
            """<!DOCTYPE html><html data-theme="auto"><head><title>start</title>
<link rel="stylesheet" href="file:///etc/hosts"><link rel="stylesheet" href="content://com.android.contacts/contacts">
<style>@import url("https://example.com/a.css"); body{background:url(https://example.com/bg.png)}</style></head><body>
<img src="file:///etc/hosts"><img src="content://media/external/images/media/1"><img src="https://example.com/pixel.png">
<iframe src="file:///etc/hosts"></iframe><iframe src="https://example.com/"></iframe>
<a href="file:///etc/hosts" style="display:block;width:100vw;height:100vh">f</a></body></html>""",
        )
        tap(v); Thread.sleep(1000)
        assertEquals(DisplayLogic.DOC_URL, url(v))
        assertEquals(1, v.documentServed)
        // anything that did reach the WebView's request layer was answered by us with 403, never forwarded
        assertTrue(v.blocked.none { it == DisplayLogic.DOC_URL })
    }

    @Test fun longContentScrolls() {
        val v = start("""<!DOCTYPE html><html data-theme="auto"><body><div style="height:4000px;background:#888">tall</div></body></html>""")
        var can = false
        inst.runOnMainSync { can = v.webView.canScrollVertically(1) }
        assertTrue(can)
    }

    @Test fun replacingContentInPlaceLoadsTheNewDocument() {
        val v = start("""<!DOCTYPE html><html data-theme="auto"><head><title>one</title></head><body>1</body></html>""")
        assertEquals("one", title(v))
        inst.runOnMainSync { v.load("""<!DOCTYPE html><html data-theme="auto"><head><title>two</title></head><body>2</body></html>""", "light") }
        Thread.sleep(2000)
        assertEquals("two", title(v)); assertEquals(2, v.documentServed)
    }
}
