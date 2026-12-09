package jp.espresso3389.methings.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object MethingsColors {
    val Bg = Color(0xFF090B0F)
    val Surface = Color(0xFF11151D)
    val SurfaceAlt = Color(0xFF161B26)
    val TerminalBg = Color(0xFF06080C)
    val Border = Color(0xFF222A38)
    val BorderStrong = Color(0xFF303C50)

    val Cyan = Color(0xFF38BDF8)
    val CyanDim = Color(0xFF102A3A)
    val CyanBorder = Color(0xFF1D4D68)

    val Emerald = Color(0xFF34D399)
    val EmeraldDim = Color(0xFF0D2A22)

    val Amber = Color(0xFFFBBF24)
    val AmberDim = Color(0xFF2B210B)

    val Coral = Color(0xFFF87171)
    val CoralDim = Color(0xFF2E1216)

    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF64748B)
}

private val MethingsDarkScheme = darkColorScheme(
    primary = MethingsColors.Cyan,
    onPrimary = Color(0xFF04131D),
    primaryContainer = MethingsColors.CyanDim,
    onPrimaryContainer = MethingsColors.TextPrimary,
    secondary = MethingsColors.Emerald,
    onSecondary = Color(0xFF041A13),
    secondaryContainer = MethingsColors.SurfaceAlt,
    onSecondaryContainer = MethingsColors.TextPrimary,
    tertiary = MethingsColors.Amber,
    onTertiary = Color(0xFF1F1503),
    tertiaryContainer = MethingsColors.AmberDim,
    onTertiaryContainer = MethingsColors.Amber,
    background = MethingsColors.Bg,
    onBackground = MethingsColors.TextPrimary,
    surface = MethingsColors.Surface,
    onSurface = MethingsColors.TextPrimary,
    surfaceVariant = MethingsColors.SurfaceAlt,
    onSurfaceVariant = MethingsColors.TextSecondary,
    outline = MethingsColors.Border,
    outlineVariant = MethingsColors.BorderStrong,
    error = MethingsColors.Coral,
    onError = Color(0xFF26080A),
    errorContainer = MethingsColors.CoralDim,
    onErrorContainer = MethingsColors.Coral,
)

@Composable
fun MethingsTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = MethingsDarkScheme,
        content = content,
    )
}

@Composable
fun PanelCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MethingsColors.Surface,
    borderColor: Color = MethingsColors.Border,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall.copy(
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.2.sp,
            fontFamily = FontFamily.Monospace,
        ),
        color = MethingsColors.TextMuted,
        modifier = modifier,
    )
}

@Composable
fun StatusPill(
    label: String,
    dotColor: Color,
    containerColor: Color = MethingsColors.SurfaceAlt,
    textColor: Color = MethingsColors.TextPrimary,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(containerColor)
            .border(1.dp, dotColor.copy(alpha = 0.35f), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                fontSize = 11.sp,
            ),
            color = textColor,
        )
    }
}

@Composable
fun TerminalBox(
    text: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MethingsColors.TerminalBg)
            .border(1.dp, MethingsColors.Border, RoundedCornerShape(10.dp))
            .padding(10.dp)
    ) {
        Text(
            text = text,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            lineHeight = 16.sp,
            color = Color(0xFFCBD5E1),
        )
    }
}
