package app.ft.core

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import app.ft.BuildConfig
import app.ft.FTApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-updates the GitHub build from GitHub Releases: finds the latest release, downloads its APK
 * and hands it to Android's installer, which asks the user to confirm. Play builds never use this.
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/OneAboveAll1964/ft-app/releases/latest"
    private const val AUTO_CHECK_EVERY_MS = 12 * 60 * 60 * 1000L

    data class Release(val version: String, val notes: String, val apkUrl: String, val size: Long)

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val release: Release, val manual: Boolean) : State
        data class Downloading(val release: Release, val progress: Float) : State
        data class NeedsPermission(val release: Release, val file: File) : State
        data class Installing(val release: Release) : State
        data class Failed(val release: Release?) : State
    }

    val supported: Boolean get() = !BuildConfig.PLAY

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    /** Checks at most every 12 hours on launch, and stays quiet about a version the user skipped. */
    fun autoCheck(context: Context) {
        if (!supported) return
        val prefs = (context.applicationContext as FTApp).prefs
        if (System.currentTimeMillis() - prefs.updateCheckedAt < AUTO_CHECK_EVERY_MS) return
        check(context, manual = false)
    }

    fun check(context: Context, manual: Boolean = true) {
        if (!supported || job?.isActive == true) return
        val app = context.applicationContext
        val prefs = (app as FTApp).prefs
        if (manual) _state.value = State.Checking
        job = scope.launch {
            val release = runCatching { latest() }
                .onFailure { DiagLog.w("Update", "Could not check GitHub Releases | error=${it.message ?: it.javaClass.simpleName}") }
                .getOrNull()
            if (release == null) {
                _state.value = if (manual) State.Failed(null) else State.Idle
                return@launch
            }
            prefs.updateCheckedAt = System.currentTimeMillis()
            val current = BuildConfig.VERSION_NAME
            val newer = isNewer(release.version, current)
            DiagLog.i("Update", "Checked GitHub Releases | latest=${release.version} installed=$current newer=$newer")
            _state.value = when {
                !newer -> if (manual) State.UpToDate else State.Idle
                !manual && prefs.updateSkipped == release.version -> State.Idle
                else -> {
                    Analytics.log("update_available", "version" to release.version)
                    State.Available(release, manual)
                }
            }
        }
    }

    fun skip(context: Context) {
        val current = _state.value
        if (current is State.Available) (context.applicationContext as FTApp).prefs.updateSkipped = current.release.version
        dismiss()
    }

    fun dismiss() {
        job?.cancel()
        _state.value = State.Idle
    }

    /** Downloads the APK, then starts the install, which shows Android's confirmation at once. */
    fun download(context: Context, release: Release) {
        val app = context.applicationContext
        job?.cancel()
        _state.value = State.Downloading(release, 0f)
        job = scope.launch {
            val file = runCatching { fetch(app, release) }
                .onFailure { DiagLog.w("Update", "Download failed | version=${release.version} error=${it.message ?: it.javaClass.simpleName}") }
                .getOrNull()
            if (file == null) {
                _state.value = State.Failed(release)
                return@launch
            }
            Analytics.log("update_downloaded", "version" to release.version)
            withContext(Dispatchers.Main) { install(app, release, file) }
        }
    }

    /** Called again after the user returns from the "install unknown apps" screen. */
    fun resume(context: Context) {
        val current = _state.value
        if (current is State.NeedsPermission && context.packageManager.canRequestPackageInstalls()) {
            install(context.applicationContext, current.release, current.file)
        }
    }

    fun openInstallPermission(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun install(context: Context, release: Release, file: File) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            _state.value = State.NeedsPermission(release, file)
            return
        }
        _state.value = State.Installing(release)
        runCatching {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(file.length())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val id = installer.createSession(params)
            installer.openSession(id).use { session ->
                session.openWrite("ft.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(context, UpdateReceiver::class.java).setPackage(context.packageName)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                session.commit(PendingIntent.getBroadcast(context, id, intent, flags).intentSender)
            }
        }.onFailure {
            DiagLog.w("Update", "Install could not start | error=${it.message ?: it.javaClass.simpleName}")
            _state.value = State.Failed(release)
        }
    }

    internal fun onInstallerStatus(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else intent.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm?.let { runCatching { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
            }
            PackageInstaller.STATUS_SUCCESS -> _state.value = State.Idle
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                DiagLog.w("Update", "Install ended | status=$status message=$message")
                val release = (_state.value as? State.Installing)?.release
                _state.value = if (status == PackageInstaller.STATUS_FAILURE_ABORTED) State.Idle else State.Failed(release)
            }
        }
    }

    private fun latest(): Release {
        val json = JSONObject(get(LATEST).bufferedReader().use { it.readText() })
        val assets = json.getJSONArray("assets")
        val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.getString("name").endsWith(".apk", ignoreCase = true) }
            ?: error("release has no APK")
        return Release(
            version = json.getString("tag_name").removePrefix("v").removePrefix("V"),
            notes = json.optString("body").trim(),
            apkUrl = apk.getString("browser_download_url"),
            size = apk.optLong("size", -1L)
        )
    }

    private suspend fun fetch(context: Context, release: Release): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
        val file = File(dir, "FT-${release.version}.apk")
        val connection = open(release.apkUrl)
        val total = connection.contentLengthLong.takeIf { it > 0 } ?: release.size
        connection.inputStream.use { input ->
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var done = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    done += read
                    if (total > 0) _state.value = State.Downloading(release, (done.toFloat() / total).coerceIn(0f, 1f))
                }
            }
        }
        val info = context.packageManager.getPackageArchiveInfo(file.path, 0) ?: error("downloaded file is not an APK")
        check(info.packageName == context.packageName) { "APK is for ${info.packageName}" }
        file
    }

    private fun get(url: String) = open(url).inputStream

    private fun open(url: String): HttpURLConnection {
        var target = url
        repeat(5) {
            val connection = (URL(target).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", if (target.contains("api.github.com")) "application/vnd.github+json" else "application/octet-stream")
                setRequestProperty("User-Agent", "FT/${BuildConfig.VERSION_NAME}")
            }
            when (connection.responseCode) {
                in 200..299 -> return connection
                301, 302, 303, 307, 308 -> {
                    target = connection.getHeaderField("Location") ?: error("redirect without location")
                    connection.disconnect()
                }
                else -> error("HTTP ${connection.responseCode}")
            }
        }
        error("too many redirects")
    }

    /** Compares dotted versions number by number, so 4.10.0 is newer than 4.9.3. */
    fun isNewer(candidate: String, current: String): Boolean {
        fun parts(v: String) = v.split('.', '-', '+').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Updater.onInstallerStatus(context, intent)
}
