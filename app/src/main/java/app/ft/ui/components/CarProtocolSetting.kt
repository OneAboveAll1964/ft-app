package app.ft.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.ft.R
import app.ft.core.CarConnection
import app.ft.core.CarProtocol
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text

@Composable
internal fun CarProtocol.example(): String = stringResource(
    when (this) {
        CarProtocol.CARLIFE -> R.string.ft_carlife_example
        CarProtocol.ICCOA -> R.string.ft_iccoa_example
    }
)

/**
 * Renders the car projection protocol selector (Baidu CarLife vs. ICCOA) using [PickSetting]
 * and delegates protocol switches to [CarConnection.selectProtocol].
 *
 * @return The currently active [CarProtocol].
 */
@Composable
internal fun CarProtocolSetting(): CarProtocol {
    val context = LocalContext.current
    val protocol = rememberCarProtocol()
    Text(
        stringResource(R.string.ft_protocol_hint),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    PickSetting(
        title = stringResource(R.string.car_protocol),
        options = listOf(
            Option("Baidu CarLife", CarProtocol.CARLIFE.example()),
            Option(stringResource(R.string.iccoa_title), CarProtocol.ICCOA.example())
        ),
        chosen = CarProtocol.entries.indexOf(protocol),
        about = stringResource(R.string.car_protocol_about),
        onPick = { CarConnection.selectProtocol(context, CarProtocol.entries[it]) }
    )
    return protocol
}
