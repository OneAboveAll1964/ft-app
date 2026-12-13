package app.ft.supercast

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import app.ft.core.DiagLog

/**
 * ContentProvider rendezvous point used by the privileged SuperCast helper process to retrieve
 * [SuperCast.client] Binder over a validated UID and token handshake.
 */
class SuperCastProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    /**
     * Authenticates the caller's UID (ADB/Shizuku shell or root) and current [SuperCast.token],
     * returning the [SuperCast.client] Binder so the helper can register its [IFtServer], or
     * writing a [NOTE] from the helper into FT's diagnostic log.
     */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val uid = Binder.getCallingUid()
        if (uid != SHELL_UID && uid != Process.ROOT_UID) {
            DiagLog.w(TAG, "Refused SuperCast provider request from unauthorized caller UID | uid=$uid")
            return null
        }
        if (method != GET_CLIENT && method != NOTE) return null
        val token = extras?.getString("token")
        if (token.isNullOrEmpty() || token != SuperCast.token) {
            DiagLog.w(TAG, "Refused SuperCast provider handshake due to invalid or missing token | uid=$uid")
            return null
        }
        if (method == NOTE) {
            // The helper's own log stays on the phone; this is how its findings reach Diagnostics.
            extras?.getString("text")?.take(NOTE_LIMIT)?.let { DiagLog.i(TAG, it) }
            return Bundle()
        }
        SuperCast.helperUid = uid
        val role = if (uid == Process.ROOT_UID) "root" else "shell"
        DiagLog.i(TAG, "Authenticated SuperCast helper and returned client Binder | uid=$uid role=$role")
        return Bundle().apply { putBinder("client", SuperCast.client.asBinder()) }
    }

    companion object {
        private const val TAG = "SuperCast"
        /** Provider authority matching the app's manifest registration. */
        val AUTHORITY: String get() = app.ft.BuildConfig.APPLICATION_ID + ".supercast"
        /** `call()` method name requested by the helper to obtain the client Binder. */
        const val GET_CLIENT = "getClient"
        /** `call()` method name the helper uses to add one line (`text`) to FT's diagnostic log. */
        const val NOTE = "note"
        private const val NOTE_LIMIT = 300
        private const val SHELL_UID = 2000
    }
}
