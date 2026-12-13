package app.ft.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import app.ft.R

/** A small "?" button that shows [text] in a tooltip until the user taps anywhere. */
@Composable
fun HelpTip(text: String, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.cd_help)
    val colors = MaterialTheme.colorScheme
    Box(
        modifier
            .layout { measurable, _ ->
                val touch = 40.dp.roundToPx()
                val line = 24.dp.roundToPx()
                val placeable = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(touch, touch))
                layout(touch, line) { placeable.place(0, (line - touch) / 2) }
            }
            .clip(CircleShape)
            .clickable(role = Role.Button) { open = !open }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.size(20.dp).border(1.5.dp, colors.onSurfaceVariant, CircleShape), contentAlignment = Alignment.Center) {
            Text("?", color = colors.onSurfaceVariant, fontSize = 12.sp, fontWeight = FontWeight.Bold, lineHeight = 12.sp)
        }
        if (open) {
            val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
            Popup(
                popupPositionProvider = remember(gap) { TipPosition(gap) },
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true)
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = colors.inverseSurface,
                    contentColor = colors.inverseOnSurface,
                    shadowElevation = 6.dp,
                    modifier = Modifier.padding(horizontal = 12.dp).widthIn(max = 320.dp).clickable { open = false }
                ) {
                    Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp))
                }
            }
        }
    }
}

private class TipPosition(private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val centred = anchorBounds.center.x - popupContentSize.width / 2
        val x = centred.coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        val below = anchorBounds.bottom + gap
        val y = if (below + popupContentSize.height <= windowSize.height) below
            else (anchorBounds.top - gap - popupContentSize.height).coerceAtLeast(0)
        return IntOffset(x, y)
    }
}

/** A title followed by an optional [HelpTip], for headings and rows that explain themselves on request. */
@Composable
fun TitleWithHelp(title: String, help: String?, modifier: Modifier = Modifier, style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyLarge, color: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified, fontWeight: androidx.compose.ui.text.font.FontWeight? = null) {
    androidx.compose.foundation.layout.Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = style, color = color, fontWeight = fontWeight, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, onTextLayout = titleProbe, modifier = Modifier.weight(1f, fill = false))
        if (help != null) HelpTip(help)
    }
}

internal val titleProbe: (androidx.compose.ui.text.TextLayoutResult) -> Unit = { r ->
    if (app.ft.BuildConfig.DEBUG && r.lineCount > 0 && r.isLineEllipsized(0)) android.util.Log.w("FTTitle", r.layoutInput.text.text)
}
