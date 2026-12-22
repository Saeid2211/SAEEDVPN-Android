package app.kalan

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** SAEEDVPN_BLACK_GOLD_THEME_V2 — restrained black, champagne gold and warm ivory. */
object K {
    val Bg0 = Color(0xFF070706)
    val Bg1 = Color(0xFF11100D)
    val Glass = Color(0xFF181611)
    val Stroke = Color(0xFF49391F)
    val Violet = Color(0xFFB88938)
    val Cyan = Color(0xFFE8C477)
    val Mint = Color(0xFF55B995)
    val Amber = Color(0xFFE1AD55)
    val Red = Color(0xFFE16A62)
    val TextHi = Color(0xFFF6F0E4)
    val TextLo = Color(0xFFB6AA91)
    val Brand = Brush.linearGradient(
        listOf(Color(0xFF8C6224), Color(0xFFE8C477), Color(0xFFFFE6A5), Color(0xFFB88938))
    )
}

private val KalanTypography = Typography(
    titleLarge = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.4.sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.2.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 21.sp),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.25.sp)
)

@Composable
fun KalanTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = K.Cyan,
            onPrimary = Color(0xFF211706),
            primaryContainer = Color(0xFF3A2A12),
            onPrimaryContainer = K.TextHi,
            secondary = K.Violet,
            onSecondary = Color(0xFF1B1408),
            tertiary = K.Mint,
            background = K.Bg0,
            onBackground = K.TextHi,
            surface = K.Glass,
            onSurface = K.TextHi,
            surfaceVariant = K.Bg1,
            onSurfaceVariant = K.TextLo,
            outline = K.Stroke,
            error = K.Red
        ),
        typography = KalanTypography,
        content = content
    )
}
