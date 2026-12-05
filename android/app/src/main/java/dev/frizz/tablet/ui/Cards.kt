package dev.frizz.tablet.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import dev.frizz.tablet.net.UiCard

@Composable
fun UiCardView(card: UiCard, modifier: Modifier = Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(24.dp))
            .background(FrizzColors.Surface)
            .padding(20.dp),
    ) {
        when (card.type) {
            "now_playing" -> Row(verticalAlignment = Alignment.CenterVertically) {
                if (!card.image.isNullOrBlank()) {
                    AsyncImage(
                        model = card.image, contentDescription = null, contentScale = ContentScale.Crop,
                        modifier = Modifier.size(140.dp).clip(RoundedCornerShape(16.dp)),
                    )
                    Spacer(Modifier.width(20.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text("NOW PLAYING", fontSize = 12.sp, color = FrizzColors.Green, letterSpacing = 2.sp)
                    Text(card.title.orEmpty(), fontSize = 28.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (!card.subtitle.isNullOrBlank())
                        Text(card.subtitle, fontSize = 18.sp, color = FrizzColors.TextDim, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            "list" -> {
                if (!card.title.isNullOrBlank()) Text(card.title, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                if (!card.subtitle.isNullOrBlank()) Text(card.subtitle, fontSize = 16.sp, color = FrizzColors.TextDim)
                Spacer(Modifier.size(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    card.items.take(8).forEach { Text("•  $it", fontSize = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
            }
            else -> {
                if (!card.title.isNullOrBlank()) Text(card.title, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                if (!card.subtitle.isNullOrBlank())
                    Text(card.subtitle, fontSize = 20.sp, color = FrizzColors.TextDim, modifier = Modifier.fillMaxWidth())
                card.items.take(6).forEach { Text(it, fontSize = 18.sp) }
            }
        }
    }
}
