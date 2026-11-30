package app.ft.aa

import android.content.Context
import app.ft.FTApp
import app.ft.R
import app.ft.core.DiagLog
import app.ft.core.Prefs
import kotlinx.coroutines.CancellationException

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
    suspend fun prepare(context: Context, prefs: Prefs, report: (Status) -> Unit) {
        fun checkProfile() {
            if (FTApp.instance.prefs.profileId != prefs.profileId) throw CancellationException("Vehicle changed")
        }
        checkProfile()
        AaKeep.preparing()
        report(Status.CHECKING)
        val result = try {
            AaServerLifecycle.start(context, prefs.aaSelfPort, profileId = prefs.profileId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagLog.w("AA", "Pre-connection Android Auto preparation failed, continuing with FAILED status | error=${e.javaClass.simpleName}")
            AaSwitch.Result.FAILED
        }
        checkProfile()
        AaKeep.prepared(prefs.profileId, result)
        val status = when (result) {
            AaSwitch.Result.ON -> Status.READY
            AaSwitch.Result.LOCKED -> Status.LOCKED
            AaSwitch.Result.NO_HELPER -> Status.NO_HELPER
            AaSwitch.Result.NOT_INSTALLED -> Status.NOT_INSTALLED
            else -> Status.FAILED
        }
        DiagLog.i("AA", "${preparationSummary(result)}, continuing vehicle connection | result=$result status=$status")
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
