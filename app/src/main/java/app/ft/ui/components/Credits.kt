package app.ft.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import app.ft.BuildConfig
import app.ft.R
import app.ft.core.Links
import app.ft.core.Updater

/**
 * Compact centred footer: who made FT, who helped, and the version. On the GitHub build the
 * version opens the releases page and "Check for updates" sits beside it.
 */
@Composable
fun MadeByLine(modifier: Modifier = Modifier, showVersion: Boolean = true) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val link = TextLinkStyles(SpanStyle(color = scheme.primary, fontWeight = FontWeight.Medium))
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
    }
    val update by Updater.state.collectAsState()
    val checking = update is Updater.State.Checking
    val madeBy = credit(stringResource(R.string.made_by), "OneAboveAll1964", link) { Links.openOnPhone(context, Links.GITHUB) }
    val helpBy = credit(stringResource(R.string.dev_help_by), "Nikolay Kulikov", link) { Links.openOnPhone(context, Links.CONTRIBUTOR) }
    val checkLabel = stringResource(if (checking) R.string.update_checking else R.string.update_check)
    val versionLine = buildAnnotatedString {
        if (BuildConfig.PLAY) append("FT $version")
        else {
            withLink(LinkAnnotation.Clickable("releases", link) { Links.openOnPhone(context, Links.RELEASES) }) { append("FT $version") }
            append("  ·  ")
            if (checking) append(checkLabel)
            else withLink(LinkAnnotation.Clickable("update", link) { Updater.check(context) }) { append(checkLabel) }
        }
    }
    Column(
        modifier.fillMaxWidth().padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(madeBy, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        Text(helpBy, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        if (showVersion && version.isNotBlank()) Text(
            versionLine,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp)
        )
    }
}

private fun credit(template: String, name: String, style: TextLinkStyles, onClick: () -> Unit): AnnotatedString {
    val marker = "\u0000"
    val parts = String.format(template.replace("%1\$s", marker)).split(marker)
    return buildAnnotatedString {
        append(parts.first())
        withLink(LinkAnnotation.Clickable(name, style) { onClick() }) { append(name) }
        if (parts.size > 1) append(parts.last())
    }
}
