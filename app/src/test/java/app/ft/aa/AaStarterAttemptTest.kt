package app.ft.aa

import app.ft.aa.AaStarterAttempt.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class AaStarterAttemptTest {
    @Test fun drivingWindowCanHideOpenMenuUntilAaReturns() {
        val attempt = AaStarterAttempt(8000)
        assertEquals(Action.OPEN_MENU, attempt.next(0, false, true, overflow = true))
        assertEquals(Action.WAIT, attempt.next(1, false, false, start = true, drivingWindow = true))
        assertEquals(Action.OPEN_MENU, attempt.next(2, false, true, overflow = true))
        assertEquals(Action.WAIT, attempt.next(3, false, true, overflow = true))
        assertEquals(Action.START, attempt.next(4, false, true, start = true))
        assertEquals(Action.ON, attempt.next(5, false, false, serverOn = true, drivingWindow = true))
    }

    @Test fun drivingWindowAppearingDuringClickAllowsARealClickOnReturn() {
        val attempt = AaStarterAttempt(8000)
        assertEquals(Action.START, attempt.next(0, false, true, start = true))
        attempt.pauseForDrivingWindow()
        assertEquals(Action.START, attempt.next(200, false, true, start = true, overflow = true))
    }

    @Test fun drivingWindowNeverExtendsDeadlineOrMasksAnotherApp() {
        val attempt = AaStarterAttempt(8000)
        attempt.next(0, false, true)
        assertEquals(Action.WAIT, attempt.next(7999, false, false, drivingWindow = true))
        assertEquals(Action.FAILED, attempt.next(7999, false, false))
        assertEquals(Action.FAILED, attempt.next(8000, false, true, start = true))
        assertEquals(AaSwitch.Result.FOCUS_LOST, attempt.timeoutResult())
    }

    @Test fun timeoutIdentifiesTheLastReachedStage() {
        val attempt = AaStarterAttempt(8000)
        assertEquals(AaSwitch.Result.NO_AA_WINDOW, attempt.timeoutResult())
        attempt.next(1, false, true)
        assertEquals(AaSwitch.Result.MENU_UNAVAILABLE, attempt.timeoutResult())
        attempt.next(2, false, true, overflow = true)
        assertEquals(AaSwitch.Result.START_UNAVAILABLE, attempt.timeoutResult())
        attempt.next(3, false, true, start = true)
        assertEquals(AaSwitch.Result.NOT_CONFIRMED, attempt.timeoutResult())
    }
    @Test fun repeatedEventsDoNotToggleOverflowOrStartTwice() {
        val attempt = AaStarterAttempt(8000)
        assertEquals(Action.OPEN_MENU, attempt.next(0, false, true, overflow = true))
        assertEquals(Action.WAIT, attempt.next(1300, false, true, overflow = true))
        assertEquals(Action.START, attempt.next(1500, false, true, start = true))
        assertEquals(Action.WAIT, attempt.next(1600, false, true, start = true, overflow = true))
        assertEquals(Action.ON, attempt.next(1800, false, true, serverOn = true))
    }

    @Test fun startClickNeedsConfirmation() {
        val attempt = AaStarterAttempt(8000)
        assertEquals(Action.START, attempt.next(0, false, true, start = true))
        assertEquals(Action.WAIT, attempt.next(1, false, true, stop = true))
        assertEquals(Action.WAIT, attempt.next(7999, false, true))
        assertEquals(Action.FAILED, attempt.next(8000, false, true))
    }

    @Test fun stopClicksOnlyStopAndWaitsForPortToClose() {
        val attempt = AaStarterAttempt(8000, stopping = true)
        assertEquals(Action.OPEN_MENU, attempt.next(0, false, true, serverOn = true, overflow = true))
        assertEquals(Action.WAIT, attempt.next(1, false, true, start = true))
        assertEquals(AaSwitch.Result.STOP_UNAVAILABLE, attempt.timeoutResult())
        assertEquals(Action.STOP, attempt.next(2, false, true, stop = true))
        assertEquals(Action.WAIT, attempt.next(3, false, true, stop = true))
        assertEquals(Action.WAIT, attempt.next(4, false, false, serverOn = true))
        assertEquals(Action.OFF, attempt.next(5, false, false, serverOn = false))
    }

    @Test fun observingAlreadyClosedPortStopsWithoutClicking() {
        val attempt = AaStarterAttempt(8000, stopping = true)
        assertEquals(Action.OFF, attempt.next(0, false, true, serverOn = false, stop = true))
    }

    @Test fun stopItemIsNeverToggledEvenIfStartAlsoExists() {
        assertEquals(Action.ON, AaStarterAttempt(8000).next(0, false, true, start = true, stop = true))
    }

    @Test fun startupMayWaitForAaButNeverClicksAnotherPackage() {
        val attempt = AaStarterAttempt(8000)
        assertEquals(Action.WAIT, attempt.next(0, false, false, start = true, overflow = true))
        assertEquals(Action.START, attempt.next(100, false, true, start = true))
    }

    @Test fun leavingAaAbortsEvenIfServerIsNowOn() {
        val attempt = AaStarterAttempt(8000)
        attempt.next(0, false, true)
        assertEquals(Action.FAILED, attempt.next(100, false, false, serverOn = true, start = true))
    }

    @Test fun transientMissingRootDoesNotCauseClicksOrFalseFailure() {
        val attempt = AaStarterAttempt(8000)
        attempt.next(0, false, true)
        assertEquals(Action.WAIT, attempt.next(100, false, null, start = true))
        assertEquals(Action.START, attempt.next(200, false, true, start = true))
    }

    @Test fun lockedPhoneCannotClickOrReportSuccess() {
        assertEquals(Action.LOCKED, AaStarterAttempt(8000).next(0, true, true, serverOn = true, start = true))
    }

    @Test fun noEventsOrAaWindowStillEndsAtDeadline() {
        val attempt = AaStarterAttempt(8000)
        assertEquals(Action.WAIT, attempt.next(7999, false, null))
        assertEquals(Action.FAILED, attempt.next(8000, false, null))
    }

    @Test fun expiredRequestCannotClickOrAcceptLateSuccess() {
        assertEquals(Action.FAILED, AaStarterAttempt(8000).next(8001, false, true, serverOn = true, start = true, stop = true))
    }
}
