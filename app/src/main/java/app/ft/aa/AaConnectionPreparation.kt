package app.ft.aa

import android.content.Context
import app.ft.FTApp
import app.ft.R
import app.ft.core.DiagLog
import app.ft.core.Prefs
import app.ft.core.Root
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pre-connection helper that ensures Android Auto's local server/bridge is ready before
 * bringing up the vehicle link, reporting user-facing status transitions along the way.
 */
object AaConnectionPreparation {
    /** UI-facing preparation states mapped to localized string resources. */
    enum class Status(val message: Int) {
        CHECKING(R.string.aa_prepare_checking),
        READY(R.string.aa_prepare_ready),
        LOCKED(R.string.aa_prepare_locked),
        NO_HELPER(R.string.aa_prepare_no_helper),
        NOT_INSTALLED(R.string.aa_prepare_not_installed),
        FAILED(R.string.aa_prepare_failed)
    }

    /**
     * Verifies AA installation and starts the local AA head-unit server if needed, invoking
     * [report] with [Status] updates and aborting with [CancellationException] if the active
     * vehicle profile changes mid-preparation.
     */
    suspend fun prepare(context: Context, prefs: Prefs, attempt: CoroutineScope, report: (Status) -> Unit) {
        fun checkProfile() {
            if (FTApp.instance.prefs.profileId != prefs.profileId) throw CancellationException("Vehicle changed")
        }
        checkProfile()
        AaKeep.preparing()
        val installed = AaInstaller.installed(context) && !AaInstaller.stub(context)
        if (!installed || (!Root.granted && !AaSwitch.isStarterServiceEnabled(context))) {
            DiagLog.i("AA", "Skipping Android Auto preparation, nothing can start it | installed=$installed root=${Root.granted}")
            return
        }
        report(Status.CHECKING)
        val generation = AaServerLifecycle.startGeneration
        val port = prefs.aaSelfPort
        suspend fun start() = try {
            AaServerLifecycle.start(context, port, profileId = prefs.profileId, requestedGeneration = generation)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagLog.w("AA", "Pre-connection Android Auto preparation failed, continuing with FAILED status | error=${e.javaClass.simpleName}")
            AaSwitch.Result.FAILED
        }
        val result = start()
        checkProfile()
        reportResult(prefs, result, report)
        if (result == AaSwitch.Result.NO_HELPER && AaSwitch.isStarterServiceEnabled(context)) {
            attempt.launch {
                DiagLog.i("AA", "Waiting up to 10s for accessibility helper while vehicle connection continues")
                if (!awaitHelper(AaStarterAccessibilityService.connected)) {
                    DiagLog.i("AA", "Accessibility helper did not connect within 10s")
                    return@launch
                }
                checkProfile()
                if (!prefs.aaPrepareBeforeConnect || prefs.aaSelfPort != port ||
                    generation != AaServerLifecycle.startGeneration) return@launch
                // start() checks the port under the command mutex, including manual starts.
                DiagLog.i("AA", "Accessibility helper connected; rechecking Android Auto server | port=$port")
                val retry = start()
                checkProfile()
                reportResult(prefs, retry, report)
            }
        }
    }

    internal suspend fun awaitHelper(connected: StateFlow<Boolean>): Boolean =
        withTimeoutOrNull(10_000L) { connected.first { it } } == true

    private fun reportResult(prefs: Prefs, result: AaSwitch.Result, report: (Status) -> Unit) {
        AaKeep.prepared(prefs.profileId, result)
        val status = when (result) {
            AaSwitch.Result.ON -> Status.READY
            AaSwitch.Result.LOCKED -> Status.LOCKED
            AaSwitch.Result.NO_HELPER -> Status.NO_HELPER
            AaSwitch.Result.NOT_INSTALLED -> Status.NOT_INSTALLED
            else -> Status.FAILED
        }
        DiagLog.i("AA", "${preparationSummary(result)} | result=$result status=$status")
        report(status)
    }

    private fun preparationSummary(result: AaSwitch.Result): String = when (result) {
        AaSwitch.Result.ON -> "Android Auto head-unit server is ready"
        AaSwitch.Result.LOCKED -> "Phone is locked, deferring Android Auto server start"
        AaSwitch.Result.NO_HELPER -> "Accessibility starter helper is unavailable"
        AaSwitch.Result.NOT_INSTALLED -> "Android Auto is not installed or is a stub"
        AaSwitch.Result.NO_AA_WINDOW -> "Android Auto settings window did not appear"
        AaSwitch.Result.MENU_UNAVAILABLE -> "Android Auto overflow menu was unavailable"
        AaSwitch.Result.START_UNAVAILABLE -> "Android Auto head-unit server toggle was unavailable"
        AaSwitch.Result.ACTION_REJECTED -> "Accessibility action was rejected while starting Android Auto"
        AaSwitch.Result.NOT_CONFIRMED -> "Android Auto head-unit server did not start within timeout"
        AaSwitch.Result.FOCUS_LOST -> "Android Auto window lost focus during preparation"
        AaSwitch.Result.FAILED -> "Android Auto head-unit server preparation failed"
        AaSwitch.Result.OFF, AaSwitch.Result.STOP_UNAVAILABLE -> "Unexpected shutdown result during Android Auto preparation"
    }
}
