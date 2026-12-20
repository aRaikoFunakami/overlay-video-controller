package dev.overlaycontroller

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// The app's own screens (devlog 33): white, with the overlays' blue-to-cyan as the accent. System fonts only.
val UiBlue = Color(0xFF2962FF)
val UiCyan = Color(ACCENT_TO)
val UiInk = Color(0xFF0F172A)
val UiMuted = Color(0xFF64748B)
val UiLine = Color(0xFFE2E8F0)
val UiPage = Color(0xFFF5F7FB)
val UiAccent = Brush.linearGradient(listOf(UiBlue, UiCyan))

@Composable
fun AppTheme(content: @Composable () -> Unit) = MaterialTheme(
    lightColorScheme(
        primary = UiBlue, onPrimary = Color.White, background = UiPage, surface = Color.White,
        onSurface = UiInk, onSurfaceVariant = UiMuted, outline = UiLine,
    ),
    content = content,
)

/** The app mark: a gradient circle with the screen icon. */
@Composable
fun Logo(size: Dp) = Box(Modifier.size(size).clip(CircleShape).background(UiAccent), Alignment.Center) {
    Icon(painterResource(R.drawable.ic_tv), null, Modifier.size(size * 0.5f), tint = Color.White)
}

/** A white card with a small heading. */
@Composable
fun Section(title: String, content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Color.White)
        .border(1.dp, UiLine, RoundedCornerShape(20.dp)).padding(20.dp),
    Arrangement.spacedBy(12.dp),
) {
    Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = UiMuted, letterSpacing = 0.5.sp)
    content()
}

@Composable
fun AccentButton(text: String, @DrawableRes icon: Int, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(16.dp)).background(UiAccent).clickable(onClick = onClick),
    Arrangement.Center, Alignment.CenterVertically,
) {
    Icon(painterResource(icon), null, Modifier.size(22.dp), tint = Color.White)
    Spacer(Modifier.width(10.dp))
    Text(text, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
}

/** A tappable row: blue icon, title, muted subtitle, and something on the right. */
@Composable
fun ItemRow(@DrawableRes icon: Int?, title: String, sub: String, onClick: () -> Unit, end: @Composable () -> Unit) = Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(vertical = 10.dp, horizontal = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    if (icon != null) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(UiBlue.copy(alpha = 0.08f)), Alignment.Center) {
            Icon(painterResource(icon), null, Modifier.size(20.dp), tint = UiBlue)
        }
        Spacer(Modifier.width(14.dp))
    }
    Column(Modifier.weight(1f)) {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = UiInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(sub, fontSize = 13.sp, color = UiMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    Spacer(Modifier.width(12.dp))
    end()
}

@Composable
fun StatusChip(on: Boolean, onText: String, offText: String) = Text(
    if (on) onText else offText,
    Modifier.clip(CircleShape).background(if (on) UiBlue.copy(alpha = 0.1f) else Color(0xFFFFF4E5)).padding(horizontal = 12.dp, vertical = 6.dp),
    color = if (on) UiBlue else Color(0xFFB45309), fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
)
