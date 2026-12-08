package dev.frizz.tablet.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import dev.frizz.tablet.service.Screen
import dev.frizz.tablet.service.UiHandler
import dev.frizz.tablet.service.UiState
import dev.frizz.tablet.tools.UrlPolicy
import dev.frizz.tablet.ui.LocalPalette
import dev.frizz.tablet.ui.Manrope

/** Splits plain article text into paragraphs (blank-line separated); never throws, never returns blanks. */
fun articleParagraphs(text: String): List<String> =
    text.replace("\r\n", "\n").split(Regex("\n\\s*\n")).map { it.replace(Regex("\\s*\n\\s*"), " ").trim() }.filter { it.isNotEmpty() }

/**
 * Native reader: a ~66 character measure, serif body at 1.6 line height, Manrope headings, adjustable size
 * ([textSp], 16..40) and an "Open original" button that opens the article's own page in the in-app web view.
 */
@Composable
fun ReaderScreen(a: Screen.Article, ui: UiState, textSp: Int, onTextSp: (Int) -> Unit, handler: UiHandler?) {
    val pal = LocalPalette.current
    val paras = remember(a.text) { articleParagraphs(a.text) }
    val list = rememberLazyListState()
    val progress by remember { derivedStateOf { val n = list.layoutInfo.totalItemsCount; if (n <= 1) 0f else (list.firstVisibleItemIndex.toFloat() / (n - 1)).coerceIn(0f, 1f) } }
    val body = TextStyle(
        fontFamily = FontFamily.Serif, fontSize = textSp.sp, lineHeight = (textSp * 1.62f).sp, color = pal.text,
        hyphens = Hyphens.Auto, lineBreak = LineBreak.Paragraph,
    )
    ScreenChrome(
        title = UrlPolicy.host(a.url).ifBlank { "Reader" }, ui = ui, onClose = { handler?.dismissScreen() },
        actions = {
            ChromeButton("A−", { onTextSp((textSp - 2).coerceAtLeast(16)) })
            ChromeButton("A+", { onTextSp((textSp + 2).coerceAtMost(40)) })
            if (a.url != null) ChromeButton("Open original", { handler?.openUrl(a.url, a.title) }, emphasised = true)
        },
    ) {
        Box(Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val wide = maxWidth > 900.dp
                LazyColumn(
                    state = list, modifier = Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = if (wide) 48.dp else 28.dp, vertical = 28.dp),
                    verticalArrangement = Arrangement.spacedBy((textSp * 0.8f).dp),
                ) {
                    item {
                        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            if (!a.image.isNullOrBlank()) AsyncImage(
                                a.image, null, contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxWidth().aspectRatio(if (wide) 2.2f else 1.9f).clip(RoundedCornerShape(20.dp)).background(pal.glass),
                            )
                            Text(a.title, fontFamily = Manrope, fontSize = (textSp * 1.75f).sp, lineHeight = (textSp * 2.1f).sp, fontWeight = FontWeight.Bold, color = pal.text)
                            if (a.subtitle.isNotBlank()) Text(a.subtitle, fontFamily = Manrope, fontSize = (textSp * 0.8f).sp, color = pal.textDim, fontWeight = FontWeight.Medium)
                            Box(Modifier.fillMaxWidth().height(1.dp).background(pal.line))
                        }
                    }
                    itemsIndexed(paras) { _, p -> Text(p, style = body, modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth()) }
                    item {
                        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(top = 12.dp, bottom = 40.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (paras.isEmpty()) Text("There is no readable text for this article.", style = body.copy(color = pal.textDim))
                            if (a.url != null) Row { ChromeButton("Open original on ${UrlPolicy.host(a.url)}", { handler?.openUrl(a.url, a.title) }, emphasised = paras.isEmpty()) }
                        }
                    }
                }
            }
            // reading progress, a hairline at the top
            Box(Modifier.fillMaxWidth().height(3.dp).background(pal.control).align(Alignment.TopStart)) {
                Box(Modifier.fillMaxWidth(progress).height(3.dp).background(pal.accent))
            }
        }
    }
}
