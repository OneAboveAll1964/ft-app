package app.ft.aa

import android.content.Context
import app.ft.FTApp
import app.ft.core.DiagLog
import app.ft.core.Root
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Serializes FT's developer server commands across preparation, projection, and settings. */
internal object AaServerLifecycle {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = Mutex()
    private val generation = AtomicLong()
    @Volatile private var stopping: Deferred<Boolean>? = null
    private var startedPort: Int? = null

    val startGeneration: Long get() = generation.get()

    fun invalidatePendingStarts() {
        generation.incrementAndGet()
    }

    suspend fun start(
        context: Context,
        port: Int,
        requireAutoConnect: Boolean = false,
        profileId: String = FTApp.instance.prefs.profileId,
        requestedGeneration: Long = startGeneration
    ): AaSwitch.Result {
        stopping?.await()
        return withContext(Dispatchers.IO) {
            commands.withLock {
                val app = context.applicationContext
                val prefs = FTApp.instance.prefs
                if (requestedGeneration != generation.get() || stopping?.isCompleted == false ||
                    prefs.profileId != profileId || (requireAutoConnect && !prefs.autoConnect)
                ) return@withLock AaSwitch.Result.FAILED

                if (AaInstaller.serverRunning(port)) return@withLock AaSwitch.Result.ON
                if (startedPort == port) startedPort = null
                if (!AaInstaller.installed(app) || AaInstaller.stub(app)) return@withLock AaSwitch.Result.NOT_INSTALLED

                // Complete an operation that already reached Gearhead even if its car session ends.
                // The disconnect command can then see and stop a confirmed start.
                if (Root.granted && AaServer.start(app, port) { startedPort = port }) {
                    AaSwitch.Result.ON
                } else {
                    AaSwitch.start(app, port) { startedPort = it }
                }
            }
        }
    }

    @Synchronized
    fun stopOwned(context: Context, awaitDisconnect: suspend () -> Unit): Deferred<Boolean> {
        stopping?.takeUnless { it.isCompleted }?.let { return it }
        invalidatePendingStarts()
        val app = context.applicationContext
        return scope.async(start = CoroutineStart.LAZY) {
            commands.withLock {
                val port = startedPort ?: return@withLock true
                try {
                    awaitDisconnect()
                    val stopped = !AaInstaller.serverRunning(port) ||
                        (Root.granted && AaServer.stop(port)) ||
                        AaSwitch.stop(app, port) == AaSwitch.Result.OFF
                    if (stopped) startedPort = null
                    else DiagLog.w("AA", "Could not confirm Android Auto head-unit server shutdown | port=$port")
                    stopped
                } catch (e: Exception) {
                    DiagLog.w("AA", "Android Auto head-unit server shutdown failed | error=${e.javaClass.simpleName}")
                    false
                }
            }
        }.also {
            stopping = it
            it.start()
        }
    }
}
