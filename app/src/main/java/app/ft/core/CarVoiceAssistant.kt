package app.ft.core

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import app.ft.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Launches the phone's assistant without changing AA video focus or ending its session. */
class CarVoiceAssistant(
    private val context: Context,
    prefs: () -> Prefs,
    aaVisible: () -> Boolean,
    private val showAlice: (() -> Unit)? = null,
    sendAa: () -> Unit
) {
    companion object {
        private val receivedAt = MutableStateFlow<Long?>(null)
        val lastWheelPress = receivedAt.asStateFlow()
    }

    private val main = Handler(Looper.getMainLooper())
    private val button = VoiceButton(
        // In AA-only mode, always route to the standard assistant behavior rather than custom phone assistants.
        selected = { if (prefs().aaOnly) VoiceAssistant.DEFAULT else prefs().voiceAssistant },
        aaVisible = aaVisible,
        sendAa = {
            DiagLog.i("VoiceButton", "Forwarding voice button press to Android Auto | target=aa")
            sendAa()
        },
        openPhone = { assistant -> main.post { if (!prefs().aaOnly) openPhone(assistant) } },
        now = SystemClock::elapsedRealtime
    )

    /** Handles a steering-wheel or UI voice button press via [VoiceButton] double-tap/routing rules. */
    fun press() = button.press()

    fun wheelPress() {
        receivedAt.value = SystemClock.elapsedRealtime()
        DiagLog.i("VoiceButton", "Received steering wheel voice request")
        press()
    }

    private fun openPhone(assistant: VoiceAssistant) {
        if (assistant == VoiceAssistant.ALICE || assistant == VoiceAssistant.ALICE_PHONE) {
            if (assistant == VoiceAssistant.ALICE && showAlice != null) {
                showAlice.invoke()
                return
            }
            // Explicit packages leave the user's default assistant unchanged. Do not open
            // Yandex's ordinary launcher: that does not necessarily start listening.
            for (pkg in listOf("com.yandex.searchapp", "ru.yandex.searchplugin")) {
                if (launch(Intent(Intent.ACTION_ASSIST).setPackage(pkg))) return
            }
            DiagLog.w("VoiceButton", "Could not launch Alice assistant and will not fall back to Google | assistant=ALICE")
            Toast.makeText(context, R.string.voice_alice_unavailable, Toast.LENGTH_LONG).show()
        } else if (assistant == VoiceAssistant.GOOGLE) {
            val pkg = "com.google.android.googlequicksearchbox"
            for (action in listOf(Intent.ACTION_VOICE_COMMAND, Intent.ACTION_ASSIST,
                android.speech.RecognizerIntent.ACTION_WEB_SEARCH)) {
                if (launch(Intent(action).setPackage(pkg))) return
            }
            Toast.makeText(context, R.string.voice_google_unavailable, Toast.LENGTH_LONG).show()
        } else if (!launch(Intent(Intent.ACTION_VOICE_COMMAND))) {
            Toast.makeText(context, R.string.voice_default_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun launch(intent: Intent): Boolean {
        val targetPkg = intent.`package` ?: "system"
        return try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            DiagLog.i("VoiceButton", "Requested phone voice assistant | action=${intent.action} package=$targetPkg")
            true
        } catch (e: ActivityNotFoundException) {
            DiagLog.w("VoiceButton", "No activity found to handle phone voice assistant intent | action=${intent.action} package=$targetPkg error=ActivityNotFoundException")
            false
        } catch (e: SecurityException) {
            val detail = e.message?.takeIf { it.isNotBlank() }?.let { " detail=$it" } ?: ""
            DiagLog.w("VoiceButton", "System denied launching phone voice assistant | action=${intent.action} package=$targetPkg error=SecurityException$detail")
            false
        }
    }
}
