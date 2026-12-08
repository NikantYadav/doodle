package dev.frizz.tablet

import dev.frizz.tablet.display.DisplayLogic
import dev.frizz.tablet.net.FrizzJson
import dev.frizz.tablet.net.PanelParsing
import dev.frizz.tablet.ui.listRowSay
import dev.frizz.tablet.ui.screens.allowWebNavigation
import dev.frizz.tablet.ui.screens.articleParagraphs
import dev.frizz.tablet.ui.screens.panelFraction
import dev.frizz.tablet.ui.screens.panelSummary
import dev.frizz.tablet.ui.screens.splitColumns
import dev.frizz.tablet.ui.screens.youtubeEmbedHtml
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenUiLogicTest {
    private fun panel(s: String) = PanelParsing.parse(FrizzJson.parseToJsonElement(s).jsonObject)!!

    @Test fun articleRowsAreTappableOnlyWhenNumbered() {
        assertEquals("open number 2", listRowSay("2. Why bridges fall - Aeon"))
        assertEquals("open number 10", listRowSay("10. Title"))
        assertNull(listRowSay("Oat milk")); assertNull(listRowSay("2024 was a year")); assertNull(listRowSay("3."))
    }

    @Test fun webNavigationRules() {
        assertTrue(allowWebNavigation("https://news.example.com/a"))
        for (u in listOf("http://x.org", "intent://scan/#Intent;scheme=zxing;end", "file:///sdcard/x", "javascript:alert(1)", "market://details?id=x", null, ""))
            assertFalse(u.toString(), allowWebNavigation(u))
    }

    @Test fun paragraphsSplitAndTolerateJunk() {
        assertEquals(listOf("One line wrapped.", "Two."), articleParagraphs("One line\nwrapped.\n\n\n  \nTwo.\n"))
        assertEquals(emptyList<String>(), articleParagraphs("  \n\n "))
        assertEquals(listOf("a", "b"), articleParagraphs("a\r\n\r\nb"))
    }

    @Test fun columnsAreBalancedAndKeepEverySection() {
        val p = panel("""{"title":"T","sections":[
            {"kind":"list","items":[{"title":"1"},{"title":"2"},{"title":"3"},{"title":"4"}]},
            {"kind":"text","text":"x"},{"kind":"text","text":"y"},{"kind":"stats","items":[{"title":"a","value":"1"}]}]}""")
        val cols = splitColumns(p.sections, 2)
        assertEquals(p.sections.size, cols.sumOf { it.size })
        assertTrue(cols[0].size >= 1 && cols[1].size >= 1)
        assertEquals(listOf(p.sections), splitColumns(p.sections, 1))
    }

    @Test fun summaryAndFractionForCompactCards() {
        val c = panel("""{"title":"Packing","sections":[{"kind":"checklist","items":[{"title":"a","done":true},{"title":"b"},{"title":"c","done":true},{"title":"d"}]}]}""")
        assertEquals("2 of 4 done", panelSummary(c)); assertEquals(0.5f, panelFraction(c)!!, 0.001f)
        assertEquals("Sunny", panelSummary(panel("""{"title":"W","subtitle":"Sunny","sections":[]}""")))
        assertEquals("42  Steps", panelSummary(panel("""{"title":"W","sections":[{"kind":"stats","items":[{"title":"Steps","value":"42"}]}]}""")))
        assertNull(panelFraction(panel("""{"title":"W","sections":[{"kind":"text","text":"hi"}]}""")))
    }

    @Test fun youtubeEmbedUsesApiIdentification() {
        val h = youtubeEmbedHtml("dQw4w9WgXcQ")
        assertTrue(h.contains("https://www.youtube.com/iframe_api")); assertTrue(h.contains("origin:'https://dev.frizz.tablet'"))
        assertTrue(h.contains("videoId:'dQw4w9WgXcQ'")); assertTrue(h.contains("autoplay:1")); assertTrue(h.contains("onError"))
    }

    @Test fun displayThemeIsAppliedToTheRoot() {
        val h = "<!DOCTYPE html><html lang=\"en\" data-theme=\"auto\"><head></head><body><p data-theme=\"auto\">x</p></body></html>"
        val light = DisplayLogic.applyTheme(h, "light")
        assertTrue(light.contains("<html lang=\"en\" data-theme=\"light\">")); assertTrue(light.contains("<p data-theme=\"auto\">"))   // only the root
        assertTrue(DisplayLogic.applyTheme(h, "dark").contains("data-theme=\"dark\""))
        assertTrue(DisplayLogic.applyTheme(h, "whatever").contains("data-theme=\"dark\""))
        assertTrue(DisplayLogic.applyTheme("<html data-theme='auto'>", "light").contains("data-theme=\"light\""))
        assertTrue(DisplayLogic.applyTheme("<html>", "light").contains("<html data-theme=\"light\">"))   // a root without the attribute gets it
        assertEquals("<p>fragment</p>", DisplayLogic.applyTheme("<p>fragment</p>", "light"))
    }

    @Test fun displayDocumentIsSanitised() {
        val d = DisplayLogic.document("<!doctype html><html data-theme=\"auto\"><head><link rel=\"dns-prefetch\" href=\"//a.b\"><base href=\"https://x/\">" +
            "<meta http-equiv=\"refresh\" content=\"0;url=https://x\"><link rel=preconnect href=https://y></head><body>hi</body></html>", "light")
        assertFalse(d.contains("dns-prefetch")); assertFalse(d.contains("<base")); assertFalse(d.contains("refresh")); assertFalse(d.contains("preconnect"))
        assertTrue(d.startsWith("<!doctype html>")); assertTrue(d.contains("data-theme=\"light\""))
    }

    @Test fun displayPolicyAndLimits() {
        for (k in listOf("default-src 'none'", "style-src 'unsafe-inline'", "img-src data:", "script-src 'none'", "connect-src 'none'", "frame-src 'none'", "form-action 'none'", "base-uri 'none'"))
            assertTrue(k, DisplayLogic.CSP.contains(k))
        assertFalse(DisplayLogic.CSP.contains("allow-scripts"))
        assertTrue(DisplayLogic.usable("<html></html>")); assertFalse(DisplayLogic.usable("  ")); assertFalse(DisplayLogic.usable(null))
        assertTrue(DisplayLogic.usable("x".repeat(DisplayLogic.MAX_HTML))); assertFalse(DisplayLogic.usable("x".repeat(DisplayLogic.MAX_HTML + 1)))
        assertFalse(DisplayLogic.usable("é".repeat(DisplayLogic.MAX_HTML / 2 + 1)))     // bytes, not characters
    }
}
