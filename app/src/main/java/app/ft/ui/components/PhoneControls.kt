package app.ft.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
fun DisclosureArrow(expanded: Boolean) {
    Icon(
        Icons.Filled.KeyboardArrowDown,
        contentDescription = null,
        modifier = Modifier.size(24.dp).rotate(if (expanded) 180f else 0f),
        tint = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

fun Modifier.disclosure(expanded: Boolean, toggle: () -> Unit) =
    clickable(role = Role.Button, onClick = toggle).semantics {
        if (expanded) collapse { toggle(); true }
        else expand { toggle(); true }
    }

/** Equal widths and one shared height, even when a translated label wraps. */
@Composable
fun ChoiceStrip(
    labels: List<String>,
    selectedIndex: Int,
    icons: List<ImageVector> = emptyList(),
    onSelect: (Int) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min).clip(shape)
            .border(1.dp, colors.outline, shape).selectableGroup()
    ) {
        labels.forEachIndexed { index, label ->
            if (index > 0) VerticalDivider(color = colors.outline)
            val selected = selectedIndex == index
            val tint = if (selected) colors.onPrimary else colors.onSurface
            Row(
                Modifier.weight(1f).fillMaxHeight().heightIn(min = 48.dp)
                    .background(if (selected) colors.primary else colors.surface)
                    .selectable(selected, role = Role.RadioButton) { onSelect(index) }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                icons.getOrNull(index)?.let {
                    Icon(it, contentDescription = null, modifier = Modifier.size(18.dp), tint = tint)
                    Spacer(Modifier.width(6.dp))
                }
                Text(label, style = MaterialTheme.typography.labelLarge, color = tint, textAlign = TextAlign.Center)
            }
        }
    }
}
