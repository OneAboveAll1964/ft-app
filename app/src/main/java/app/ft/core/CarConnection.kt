package app.ft.core

import android.content.Context
import android.widget.Toast
import app.ft.FTApp
import app.ft.R
import app.ft.aa.AaHeadUnitService
import app.ft.aa.AaServerLifecycle
import app.ft.carlife.CarLifeService
import app.ft.iccoa.IccoaService
import app.ft.supercast.SuperCast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** App entry points select a backend here. Each backend owns its own connection lifecycle. */
object CarConnection {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableBusy = MutableStateFlow(false)
    /** Observable busy state aggregated across all projection and mirroring backends. */
    val busy: StateFlow<Boolean> = mutableBusy.asStateFlow()
    /** True if any car protocol, Android Auto bridge, or SuperCast session is active or connecting. */
    val isBusy: Boolean get() = CarLifeService.isBusy || IccoaService.isBusy ||
        AaHeadUnitService.isBusy || SuperCast.isBusy

    private var previouslyBusy = false

    /** Called at dispatch, creation and after teardown, including failed starts. */
    internal fun lifecycleChanged() {
        val nowBusy = isBusy
        // Detect busy -> idle transitions to trigger post-drive auto-backup once per session.
        val driveEnded = previouslyBusy && !nowBusy
        previouslyBusy = nowBusy
        mutableBusy.value = nowBusy
        if (driveEnded) {
            runCatching {
                AutoBackup.trigger(FTApp.instance, AutoBackup.Trigger.DRIVE_ENDED)
            }
        }
    }

    /** Starts the configured car protocol backend if auto-connect is enabled. */
    fun startAuto(context: Context, startLocalHotspot: Boolean = false) {
        val prefs = FTApp.instance.prefs
        if (!prefs.autoConnect) return
        when (prefs.carProtocol) {
            CarProtocol.CARLIFE -> {
                IccoaService.stop(context)
                CarLifeService.startAuto(context, startLocalHotspot)
            }
            CarProtocol.ICCOA -> {
                if (CarLifeService.state.value.running) CarLifeService.stop(context)
                IccoaService.start(context)
            }
        }
    }

    /** Enables auto-connect and immediately starts the selected protocol backend. */
    fun switchOn(context: Context, startLocalHotspot: Boolean = false) {
        FTApp.instance.prefs.autoConnect = true
        startAuto(context, startLocalHotspot)
    }

    /** Disables auto-connect and stops every active projection, AA, and SuperCast service. */
    fun switchOff(context: Context) {
        FTApp.instance.prefs.autoConnect = false
        AaServerLifecycle.invalidatePendingStarts()
        if (CarLifeService.isBusy) CarLifeService.stop(context)
        IccoaService.stop(context)
        if (AaHeadUnitService.isBusy) AaHeadUnitService.stop(context)
        SuperCast.stopAll()
    }

    fun switchOffFromHome(context: Context) {
        switchOff(context)
        if (!FTApp.instance.prefs.aaStopServerOnDisconnect) return
        val shutdown = stopAaServer(context)
        val app = context.applicationContext
        val failureMessage = context.getText(R.string.aa_server_stop_failed)
        uiScope.launch {
            if (!shutdown.await()) Toast.makeText(app, failureMessage, Toast.LENGTH_LONG).show()
        }
    }

    /** Explicit exit includes developer server cleanup even when the disconnect option is off. */
    fun shutDownForExit(context: Context): Deferred<Boolean> {
        switchOff(context)
        return stopAaServer(context)
    }

    private fun stopAaServer(context: Context) = AaServerLifecycle.stopOwned(context) {
        withTimeoutOrNull(2_500L) { busy.first { !it } }
    }

    /** Switches the active car [protocol], stopping any running backend and restarting if previously active. */
    fun selectProtocol(context: Context, protocol: CarProtocol) {
        val prefs = FTApp.instance.prefs
        if (prefs.carProtocol == protocol) return
        val wasOn = prefs.autoConnect || CarLifeService.state.value.running || IccoaService.state.value.running
        prefs.carProtocol = protocol
        if (CarLifeService.state.value.running) CarLifeService.stop(context)
        IccoaService.stop(context)
        if (AaHeadUnitService.running) AaHeadUnitService.stop(context)
        DiagLog.i(
            "Connection",
            if (wasOn) "Switched car protocol to ${protocol.name}; restarting active connection | protocol=${protocol.id} restart=true"
            else "Switched car protocol to ${protocol.name}; staying idle until started | protocol=${protocol.id} restart=false"
        )
        if (wasOn) switchOn(context)
    }

    /** Apply a restored protocol/auto-connect preference without keeping the old backend alive. */
    fun restart(context: Context) {
        if (CarLifeService.state.value.running) CarLifeService.stop(context)
        IccoaService.stop(context)
        if (AaHeadUnitService.running) AaHeadUnitService.stop(context)
        startAuto(context)
    }
}
