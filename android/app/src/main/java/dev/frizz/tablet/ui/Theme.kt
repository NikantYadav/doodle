package dev.frizz.tablet.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object FrizzColors {
    val Bg = Color(0xFF05060A)
    val Surface = Color(0xFF12141C)
    val Violet = Color(0xFF7C5CFF)
    val Cyan = Color(0xFF3DDCFF)
    val Green = Color(0xFF45E3A0)
    val Amber = Color(0xFFFFB454)
    val Red = Color(0xFFFF5C6C)
    val TextDim = Color(0xFF8D93A8)
}

@Composable
fun FrizzTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = FrizzColors.Violet, secondary = FrizzColors.Cyan,
            background = FrizzColors.Bg, surface = FrizzColors.Surface,
            onBackground = Color.White, onSurface = Color.White,
        ),
        content = content,
    )
}
