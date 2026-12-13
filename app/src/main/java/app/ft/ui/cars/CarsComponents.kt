package app.ft.ui.cars

import androidx.annotation.DrawableRes
import app.ft.ui.components.titleProbe
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.ft.R
import app.ft.ui.components.Option
import app.ft.ui.components.OptionRow
import app.ft.ui.components.OptionSheet

/** Banner container displaying a vehicle model illustration on profile cards and detail headers. */
@Composable
internal fun CarIllustration(@DrawableRes drawable: Int, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center
    ) {
        Image(
            painter = painterResource(drawable),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxWidth().height(156.dp).padding(horizontal = 12.dp, vertical = 4.dp)
        )
    }
}

/** Titled rounded card grouping related settings rows on the Cars screen. */
@Composable
internal fun CarsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            title,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = titleProbe,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, top = 8.dp, bottom = 8.dp)
        )
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = app.ft.ui.theme.sectionCardColor())
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp), content = content)
        }
    }
}

/** Pill badge indicating the currently active car profile. */
@Composable
internal fun SelectedCarLabel() {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp))
            Text(stringResource(R.string.cars_selected), style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** Settings row that opens a modal [OptionSheet] to pick from [options]. */
@Composable
internal fun CarsChoice(
    title: String,
    options: List<Option>,
    chosen: Int,
    enabled: Boolean = true,
    onPick: (Int) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    OptionRow(title, options.getOrNull(chosen)?.label.orEmpty(), enabled = enabled) { open = true }
    if (open && enabled) {
        OptionSheet(title, options, chosen, onDismiss = { open = false }, onPick = onPick)
    }
}

/** Two-line-friendly toggle row for boolean car profile preferences. */
@Composable
internal fun CarsSwitch(title: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}
