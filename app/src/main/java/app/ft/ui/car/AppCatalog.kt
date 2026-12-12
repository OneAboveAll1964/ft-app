package app.ft.ui.car

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import app.ft.core.DiagLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Caches launchable device apps and their scaled bitmap icons for the car app drawer.
 */
object AppCatalog {
    /** Metadata for a launchable activity displayed in the car app drawer. */
    data class App(val pkg: String, val activity: String, val label: String)

    private val _apps = MutableStateFlow<List<App>?>(null)
    val apps: StateFlow<List<App>?> = _apps
    private val loading = Mutex()
    private val icons = LruCache<String, ImageBitmap>(240)
    // Cap concurrent PackageManager icon decodes so scrolling doesn't saturate IO or binder IPC.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val iconWork = Dispatchers.IO.limitedParallelism(3)

    /**
     * Queries [PackageManager] for launcher activities (excluding FT itself) and updates [apps].
     * Concurrent calls are dropped while a scan is already in progress.
     */
    suspend fun refresh(context: Context) {
        if (loading.isLocked) return
        loading.withLock {
            val started = System.nanoTime()
            val list = withContext(Dispatchers.IO) {
                val pm = context.packageManager
                runCatching {
                    pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_ALL)
                        .asSequence()
                        .filter { it.activityInfo.packageName != context.packageName }
                        // Keep one launcher entry per package to avoid duplicate tiles for multi-activity apps.
                        .distinctBy { it.activityInfo.packageName }
                        .map { App(it.activityInfo.packageName, it.activityInfo.name, it.loadLabel(pm).toString()) }
                        .sortedBy { it.label.lowercase() }
                        .toList()
                }.getOrDefault(emptyList())
            }
            val first = _apps.value == null
            _apps.value = list
            if (first) {
                val elapsedMs = (System.nanoTime() - started) / 1_000_000
                DiagLog.i("Car", "Loaded launchable phone app list for car drawer | count=${list.size} elapsedMs=$elapsedMs")
            }
        }
    }

    /** Returns an already-cached icon bitmap of [px] size, or null if not yet loaded. */
    fun cachedIcon(app: App, px: Int): ImageBitmap? = icons.get(key(app, px))

    /** Loads, scales to [px]x[px], and caches the activity icon on a bounded IO dispatcher. */
    suspend fun icon(context: Context, app: App, px: Int): ImageBitmap? {
        icons.get(key(app, px))?.let { return it }
        return withContext(iconWork) {
            // Re-check cache inside the worker in case another coroutine decoded the same key.
            icons.get(key(app, px)) ?: runCatching {
                context.packageManager.getActivityIcon(ComponentName(app.pkg, app.activity)).toBitmap(px, px).asImageBitmap()
            }.getOrNull()?.also { icons.put(key(app, px), it) }
        }
    }

    /** Returns an already-cached package icon bitmap of [px] size, or null if not yet loaded. */
    fun cachedPackageIcon(pkg: String, px: Int): ImageBitmap? = icons.get("pkg:$pkg@$px")

    /** Loads, scales to [px]x[px], and caches a package launcher icon on a bounded IO dispatcher. */
    suspend fun packageIcon(context: Context, pkg: String, px: Int): ImageBitmap? {
        val k = "pkg:$pkg@$px"
        icons.get(k)?.let { return it }
        return withContext(iconWork) {
            icons.get(k) ?: runCatching {
                context.packageManager.getApplicationIcon(pkg).toBitmap(px, px).asImageBitmap()
            }.getOrNull()?.also { icons.put(k, it) }
        }
    }

    /** Preloads icons for [list] into the LRU cache at [px] resolution. */
    suspend fun warm(context: Context, list: List<App>, px: Int) {
        list.forEach { icon(context, it, px) }
    }

    private fun key(app: App, px: Int) = "${app.pkg}/${app.activity}@$px"
}
