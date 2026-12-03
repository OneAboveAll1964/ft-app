package app.ft

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import app.ft.carlife.CarLifeService
import app.ft.core.CarConnection
import app.ft.core.CarProtocol
import app.ft.iccoa.IccoaService
import app.ft.carlife.CarLifeSession
import app.ft.core.DiagLog
import app.ft.core.Lang
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Android Quick Settings tile that toggles [CarConnection] auto-connect
 * and reflects the current CarLife / ICCOA session state.
 */
class FtTile : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        super.onStartListening()
        val made = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = made
        made.launch { CarLifeService.state.collect { draw() } }
        made.launch { IccoaService.state.collect { draw() } }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        val on = FTApp.instance.prefs.autoConnect
        if (on) {
            DiagLog.i(TAG, "Auto-connect switched off from Quick Settings, stopping connection service")
            CarConnection.switchOff(applicationContext)
        } else {
            DiagLog.i(TAG, "Auto-connect switched on from Quick Settings, starting connection service")
            CarConnection.switchOn(applicationContext)
        }
        draw()
    }

    /** Updates the Quick Settings tile icon, state, and localized status subtitle. */
    private fun draw() {
        val tile = qsTile ?: return
        val on = FTApp.instance.prefs.autoConnect
        val car = CarLifeService.state.value
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_ft)
        tile.label = Lang.str(R.string.app_name)
        tile.subtitle = Lang.str(
            when {
                !on -> R.string.state_off
                FTApp.instance.prefs.carProtocol == CarProtocol.ICCOA -> R.string.iccoa_experimental
                car.session is CarLifeSession.State.Projecting -> R.string.tile_on_the_car
                car.running -> R.string.tile_looking
                else -> R.string.state_on
            }
        )
        tile.contentDescription = "${tile.label} ${tile.subtitle}"
        runCatching { tile.updateTile() }
    }

    companion object {
        private const val TAG = "Tile"

        /**
         * Prompts the user (on Android 13+) to pin this tile to their Quick Settings shade.
         */
        fun offer(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
            val bar = context.getSystemService(android.app.StatusBarManager::class.java) ?: return
            runCatching {
                bar.requestAddTileService(
                    ComponentName(context, FtTile::class.java),
                    Lang.str(R.string.app_name),
                    Icon.createWithResource(context, R.drawable.ic_tile_ft),
                    { it.run() },
                    { DiagLog.i(TAG, "Quick Settings tile add prompt completed (${tileAddResultText(it)}) | result=$it") }
                )
            }.onFailure { DiagLog.w(TAG, "Failed to request adding Quick Settings tile | error=${it.javaClass.simpleName} message=${it.message ?: "unknown"}") }
        }

        private fun tileAddResultText(result: Int): String = when (result) {
            android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> "not added"
            android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "already added"
            android.app.StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "added"
            android.app.StatusBarManager.TILE_ADD_REQUEST_ERROR_MISMATCHED_PACKAGE -> "mismatched package"
            android.app.StatusBarManager.TILE_ADD_REQUEST_ERROR_REQUEST_IN_PROGRESS -> "request in progress"
            android.app.StatusBarManager.TILE_ADD_REQUEST_ERROR_BAD_COMPONENT -> "bad component"
            android.app.StatusBarManager.TILE_ADD_REQUEST_ERROR_NOT_CURRENT_USER -> "not current user"
            android.app.StatusBarManager.TILE_ADD_REQUEST_ERROR_APP_NOT_IN_FOREGROUND -> "app not in foreground"
            android.app.StatusBarManager.TILE_ADD_REQUEST_ERROR_NO_STATUS_BAR_SERVICE -> "no status bar service"
            else -> "unknown"
        }
    }
}
