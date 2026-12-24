package io.yamsergey.dta.demo.markets.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** The colours of the approved look, dark and light. */
class Pal(
  val bg: Color, val card: Color, val card2: Color, val txt: Color, val mut: Color,
  val up: Color, val dn: Color, val acc: Color, val line: Color, val warn: Color, val onAcc: Color,
)

private val Dark = Pal(
  bg = Color(0xFF0B0E13), card = Color(0xFF141922), card2 = Color(0xFF1C2330), txt = Color(0xFFEEF1F6), mut = Color(0xFF8F9AAB),
  up = Color(0xFF2FD18B), dn = Color(0xFFFF5C6C), acc = Color(0xFF7AA7FF), line = Color(0xFF202838), warn = Color(0xFFF0C060), onAcc = Color(0xFF0B0E13),
)
private val Light = Pal(
  bg = Color(0xFFF5F7FB), card = Color(0xFFFFFFFF), card2 = Color(0xFFEEF1F7), txt = Color(0xFF121722), mut = Color(0xFF5F6A7D),
  up = Color(0xFF0F9D63), dn = Color(0xFFD93848), acc = Color(0xFF2F63D6), line = Color(0xFFE3E8F0), warn = Color(0xFF9A6A00), onAcc = Color(0xFFFFFFFF),
)

val LocalPal = staticCompositionLocalOf { Dark }

@Composable
fun MarketsTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
  val p = if (dark) Dark else Light
  val scheme = (if (dark) darkColorScheme() else lightColorScheme()).copy(
    primary = p.acc, onPrimary = p.onAcc, background = p.bg, onBackground = p.txt, surface = p.bg, onSurface = p.txt,
    surfaceVariant = p.card2, onSurfaceVariant = p.mut, surfaceContainer = p.bg, surfaceContainerHigh = p.card,
    secondaryContainer = p.card2, onSecondaryContainer = p.txt, outlineVariant = p.line,
  )
  CompositionLocalProvider(LocalPal provides p) { MaterialTheme(colorScheme = scheme, content = content) }
}

val pal: Pal @Composable get() = LocalPal.current
