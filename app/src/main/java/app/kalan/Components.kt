package app.kalan

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun AuroraBackground(accent: Color, content: @Composable BoxScope.() -> Unit) {
    val t by rememberInfiniteTransition(label = "aurora").animateFloat(
        0f, 1f, infiniteRepeatable(tween(14000, easing = LinearEasing), RepeatMode.Reverse), label = "t")
    Box(
        Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(K.Bg0, K.Bg1))).drawBehind {
            val c1 = Offset(size.width * (0.15f + 0.3f * t), size.height * 0.12f)
            val c2 = Offset(size.width * (0.9f - 0.3f * t), size.height * 0.55f)
            drawCircle(Brush.radialGradient(colors = listOf(accent.copy(alpha = .30f), Color.Transparent), center = c1, radius = size.width * 0.8f),
                radius = size.width * 0.8f, center = c1)
            drawCircle(Brush.radialGradient(colors = listOf(K.Cyan.copy(alpha = .14f), Color.Transparent), center = c2, radius = size.width * 0.7f),
                radius = size.width * 0.7f, center = c2)
        },
        content = content
    )
}

@Composable
fun Glass(
    modifier: Modifier = Modifier, selected: Boolean = false, glow: Color = K.Violet,
    onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(20.dp)
    val border = if (selected) Brush.linearGradient(listOf(glow, K.Cyan)) else Brush.linearGradient(listOf(K.Stroke, Color(0xFF211B10)))
    val m = modifier.clip(shape).background(if (selected) glow.copy(alpha = .16f) else K.Glass).border(1.dp, border, shape)
    Column(if (onClick != null) m.clickable(onClick = onClick) else m, content = content)
}

@Composable
fun PowerIcon(color: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val d = this.size.minDimension; val sw = d * 0.11f; val side = d * 0.78f
        drawArc(color, -55f, 290f, false, Offset((d - side) / 2, d - side - sw / 2), Size(side, side),
            style = Stroke(width = sw, cap = StrokeCap.Round))
        drawLine(color, Offset(d / 2, sw / 2), Offset(d / 2, d * 0.5f), strokeWidth = sw, cap = StrokeCap.Round)
    }
}

@Composable
fun ConnectButton(status: Status, accent: Color, onClick: () -> Unit) {
    val inf = rememberInfiniteTransition(label = "btn")
    val breathe by inf.animateFloat(0.92f, 1.08f, infiniteRepeatable(tween(1800, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "b")
    val spin by inf.animateFloat(0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "s")
    val c by animateColorAsState(accent, tween(500), label = "c")
    Box(Modifier.size(230.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2
            val k = if (status == Status.Disconnected) 0.95f else breathe
            drawCircle(Brush.radialGradient(colors = listOf(c.copy(alpha = .42f), Color.Transparent), center = center, radius = r), radius = r * k)
            drawCircle(c.copy(alpha = .22f), radius = r * 0.74f, style = Stroke(1.5.dp.toPx()))
            val ringR = r * 0.62f
            val tl = Offset(center.x - ringR, center.y - ringR)
            val sz = Size(ringR * 2, ringR * 2)
            val w = 6.dp.toPx()
            if (status == Status.Connecting) {
                rotate(spin, center) {
                    drawArc(Brush.sweepGradient(listOf(Color.Transparent, c), center), 0f, 300f, false, tl, sz,
                        style = Stroke(w, cap = StrokeCap.Round))
                }
            } else {
                drawArc(Brush.linearGradient(listOf(c, K.Cyan)), 0f, 360f, false, tl, sz, style = Stroke(w))
            }
            drawCircle(Brush.radialGradient(colors = listOf(Color(0xFF211B10), Color(0xFF090807)), center = center, radius = ringR),
                radius = ringR - w / 2)
        }
        Box(
            Modifier.size(150.dp).clip(CircleShape).clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) { PowerIcon(c, 56.dp) }
    }
}

@Composable
fun StatusPill(status: Status, accent: Color) {
    val label = when (status) { Status.Connected -> "محافظت فعال"; Status.Connecting -> "در حال اتصال"; else -> "غیرفعال" }
    val shape = RoundedCornerShape(50)
    Row(
        Modifier.clip(shape).background(accent.copy(alpha = .14f)).border(1.dp, accent.copy(alpha = .4f), shape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
        Spacer(Modifier.width(8.dp))
        Text(label, color = accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun PingBadge(p: Int, real: Boolean = true) {
    // Green/amber/red ONLY for latencies measured through a real proxy; a bare TCP ping is shown in grey with "~".
    val col = if (p <= 0 || !real) K.TextLo else if (p < 120) K.Mint else if (p < 300) K.Amber else K.Red
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(col.copy(alpha = .14f)).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(col))
        Spacer(Modifier.width(6.dp))
        Text(if (p <= 0) "—" else if (real) "$p ms" else "~$p ms", color = col, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun Tag(text: String, color: Color = K.Cyan) {
    Text(text, color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(color.copy(alpha = .12f)).padding(horizontal = 8.dp, vertical = 2.dp))
}

@Composable
fun CountryPill(emoji: String, label: String, selected: Boolean, modifier: Modifier, glow: Color = K.Violet, onClick: () -> Unit) {
    Glass(modifier, selected, glow, onClick) {
        Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(emoji, fontSize = 22.sp)
            Text(label, color = if (selected) K.TextHi else K.TextLo, fontSize = 11.sp)
        }
    }
}

@Composable
// SAEEDVPN_OPERATOR_RELATIVE_REAL_SPEED_V2
fun ServerRow(s: Server, ping: Int, selected: Boolean, backup: Boolean, real: Boolean, score: Int?, local: Boolean, displayName: String, speedMbps: Double? = null, fasterThanOperator: Boolean = false, onClick: () -> Unit) {
    Glass(Modifier.fillMaxWidth(), selected, K.Violet, onClick) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(18.dp).clip(CircleShape).border(2.dp, if (selected) K.Cyan else K.Stroke, CircleShape)
                    .padding(4.dp).background(if (selected) K.Cyan else Color.Transparent, CircleShape)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(displayName, color = K.TextHi, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Tag(s.protocol)
                    if (backup) { Spacer(Modifier.width(6.dp)); Tag("پشتیبان", K.Amber) }
                    if (local) { Spacer(Modifier.width(6.dp)); Tag("دسترسی TCP/TLS", K.TextLo) }
                    if (!real) { Spacer(Modifier.width(6.dp)); Tag("در انتظار تست تونل", K.Amber) }
                    else if (ping > 0) { Spacer(Modifier.width(6.dp)); Tag(if (score != null && score > 0) "فعال · تست واقعی · $score" else "فعال · تست واقعی", K.Mint) }
                    else { Spacer(Modifier.width(6.dp)); Tag("غیرفعال", K.Red) }
                    if (speedMbps != null) { Spacer(Modifier.width(6.dp)); Tag("%.1f Mbps دانلود واقعی".format(speedMbps), if (fasterThanOperator) K.Mint else K.Amber) }
                }
            }
            PingBadge(ping, real)
        }
    }
}

@Composable
fun AutoRow(selected: Boolean, onClick: () -> Unit) {
    Glass(Modifier.fillMaxWidth(), selected, K.Cyan, onClick) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(18.dp).clip(CircleShape).border(2.dp, if (selected) K.Cyan else K.Stroke, CircleShape)
                    .padding(4.dp).background(if (selected) K.Cyan else Color.Transparent, CircleShape)
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("خودکار · سریع‌ترین سرور", color = K.TextHi, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(2.dp))
                Text("۶ سرور اصلی + ۶ سرور پشتیبان؛ تست واقعی داخل تونل", color = K.TextLo, fontSize = 11.sp)
            }
            Text("⚡", fontSize = 20.sp)
        }
    }
}

@Composable
fun Banner(text: String, actionLabel: String? = null, onAction: () -> Unit = {}) {
    Glass(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, color = K.TextHi, fontSize = 12.sp, modifier = Modifier.weight(1f))
            if (actionLabel != null) androidx.compose.material3.TextButton(onClick = onAction) { Text(actionLabel, color = K.Cyan, fontSize = 12.sp) }
        }
    }
}

@Composable
fun ServerGroupHeader(title: String, count: Int, color: Color) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = K.TextHi, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(8.dp))
        Tag("$count", color)
        Spacer(Modifier.weight(1f))
        Box(Modifier.width(42.dp).height(2.dp).background(color.copy(alpha = .45f), RoundedCornerShape(2.dp)))
    }
}
