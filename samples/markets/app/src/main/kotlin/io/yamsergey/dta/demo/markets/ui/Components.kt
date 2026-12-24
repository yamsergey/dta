package io.yamsergey.dta.demo.markets.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.yamsergey.dta.demo.markets.core.NetLine
import kotlinx.coroutines.delay

/** The clock the screens tick on, so elapsed times and ages move without data changing. */
@Composable
fun rememberNow(everyMs: Long = 250): State<Long> {
  val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
  LaunchedEffect(everyMs) {
    while (true) {
      now.longValue = System.currentTimeMillis()
      delay(everyMs)
    }
  }
  return now
}

val Mono = FontFamily.Monospace

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
  Column(modifier.padding(horizontal = 14.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(pal.card).padding(horizontal = 14.dp, vertical = 12.dp)) {
    content()
  }
}

@Composable
fun CardTitle(title: String, right: @Composable () -> Unit = {}) {
  Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
    Text(title.uppercase(), color = pal.mut, fontSize = 12.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.6.sp)
    right()
  }
}

@Composable
fun Pill(text: String, tone: NetLine.Tone = NetLine.Tone.NORMAL, dot: Boolean = false) {
  val p = pal
  val (bg, fg) = when (tone) {
    NetLine.Tone.NORMAL -> p.card2 to p.mut
    NetLine.Tone.WARN -> p.warn.copy(alpha = .15f) to p.warn
    NetLine.Tone.BAD -> p.dn.copy(alpha = .15f) to p.dn
  }
  Row(Modifier.clip(RoundedCornerShape(13.dp)).background(bg).padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
    if (dot) Box(Modifier.padding(end = 6.dp).size(7.dp).clip(CircleShape).background(fg))
    Text(text, color = fg, fontSize = 12.sp)
  }
}

@Composable
fun LivePill(text: String, on: Boolean) {
  val p = pal
  val fg = if (on) p.up else p.mut
  Row(Modifier.clip(RoundedCornerShape(12.dp)).background(if (on) p.up.copy(alpha = .12f) else p.card2).padding(horizontal = 10.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.padding(end = 6.dp).size(7.dp).clip(CircleShape).background(fg))
    Text(text, color = fg, fontSize = 12.sp)
  }
}

/** The line under a card: what came, how, and how fast (on by default; Settings turns it off). */
@Composable
fun NetFoot(line: NetLine?, show: Boolean, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
  if (!show || line == null) return
  val p = pal
  val color = when (line.tone) {
    NetLine.Tone.NORMAL -> p.mut
    NetLine.Tone.WARN -> p.warn
    NetLine.Tone.BAD -> p.dn
  }
  Column(modifier.padding(top = 8.dp)) {
    line.progress?.let { f ->
      Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(p.card2)) {
        Box(Modifier.fillMaxWidth(f).height(6.dp).clip(RoundedCornerShape(3.dp)).background(p.acc))
      }
      Box(Modifier.height(6.dp))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
      Text(line.text, color = color, fontFamily = Mono, fontSize = 11.5.sp, lineHeight = 16.sp, modifier = Modifier.weight(1f, fill = false))
      if (action != null) action() else line.trailing?.let { Text(it, color = p.mut, fontFamily = Mono, fontSize = 11.5.sp) }
    }
  }
}

/** A thin bar across the top while a call waits (a delay shows here). */
@Composable
fun TopBar(visible: Boolean, fraction: Float?) {
  if (!visible) return
  val p = pal
  Box(Modifier.fillMaxWidth().height(3.dp).background(p.card2)) {
    Box(Modifier.fillMaxWidth(fraction ?: 0.35f).height(3.dp).background(p.acc))
  }
}

@Composable
fun Banner(text: String, tone: NetLine.Tone = NetLine.Tone.WARN, action: String? = null, onAction: () -> Unit = {}) {
  val p = pal
  val fg = if (tone == NetLine.Tone.BAD) p.dn else p.warn
  Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(fg.copy(alpha = .13f)).padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(text, color = fg, fontSize = 13.sp, modifier = Modifier.weight(1f))
    if (action != null) Text(action, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline, modifier = Modifier.padding(start = 10.dp).clickable(onClick = onAction))
  }
}

@Composable
fun SmallButton(text: String, primary: Boolean = false, onClick: () -> Unit) {
  val p = pal
  Box(
    Modifier.padding(horizontal = 4.dp, vertical = 10.dp).height(36.dp).clip(RoundedCornerShape(18.dp)).background(if (primary) p.acc else p.card2).clickable(onClick = onClick).padding(horizontal = 16.dp),
    contentAlignment = Alignment.Center,
  ) { Text(text, color = if (primary) p.onAcc else p.txt, fontWeight = FontWeight.Medium) }
}

@Composable
fun CoinBadge(base: String, size: Dp = 38.dp) {
  val (color, glyph, dark) = coin(base)
  Box(Modifier.size(size).clip(CircleShape).background(color), contentAlignment = Alignment.Center) {
    Text(glyph, color = if (dark) Color(0xFF0B0E13) else Color.White, fontWeight = FontWeight.Bold, fontSize = (size.value * 0.34f).sp)
  }
}

private fun coin(base: String): Triple<Color, String, Boolean> = when (base) {
  "BTC" -> Triple(Color(0xFFF7931A), "₿", false)
  "ETH" -> Triple(Color(0xFF627EEA), "Ξ", false)
  "SOL" -> Triple(Color(0xFF14F195), "S", true)
  "XRP" -> Triple(Color(0xFF23292F), "X", false)
  "DOGE" -> Triple(Color(0xFFC2A633), "Ð", false)
  else -> Triple(Color.hsv((base.hashCode().and(0xff) * 360f / 255f), 0.45f, 0.55f), base.take(1), false)
}

@Composable
fun Spark(values: List<Double>, color: Color, modifier: Modifier = Modifier) {
  Canvas(modifier.size(70.dp, 28.dp)) {
    if (values.size < 2) return@Canvas
    val lo = values.min(); val hi = values.max(); val span = (hi - lo).takeIf { it > 0 } ?: 1.0
    val path = Path()
    values.forEachIndexed { i, v ->
      val x = size.width * i / (values.size - 1)
      val y = (size.height - ((v - lo) / span * size.height)).toFloat()
      if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(path, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
  }
}

@Composable
fun LineChart(values: List<Double>, color: Color, modifier: Modifier = Modifier) {
  Canvas(modifier) {
    if (values.size < 2) return@Canvas
    val lo = values.min(); val hi = values.max(); val span = (hi - lo).takeIf { it > 0 } ?: 1.0
    val pad = 8.dp.toPx()
    fun pt(i: Int, v: Double) = Offset(size.width * i / (values.size - 1), (pad + (size.height - 2 * pad) * (1 - (v - lo) / span)).toFloat())
    val line = Path()
    values.forEachIndexed { i, v -> pt(i, v).let { if (i == 0) line.moveTo(it.x, it.y) else line.lineTo(it.x, it.y) } }
    val fill = Path().apply { addPath(line); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
    drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = .35f), color.copy(alpha = 0f))))
    drawPath(line, color, style = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round))
    drawCircle(color, 4.dp.toPx(), pt(values.lastIndex, values.last()))
  }
}

@Composable
fun ErrorCard(icon: String, title: String, detail: String, code: String?, actions: @Composable () -> Unit) {
  val p = pal
  Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(p.card).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    Text(icon, fontSize = 30.sp)
    Text(title, color = p.txt, fontSize = 16.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
    Text(detail, color = p.mut, textAlign = TextAlign.Center, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
    if (code != null) Text(code, color = p.mut, fontFamily = Mono, fontSize = 12.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
    Row { actions() }
  }
}
