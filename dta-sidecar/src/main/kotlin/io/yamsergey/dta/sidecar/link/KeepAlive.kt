package io.yamsergey.dta.sidecar.link

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException

/** What binds and unbinds the app's keep-alive service; fake in tests. */
interface Binding {
    /** Binds; [onDead] is told when the process of this binding dies, on any thread. */
    fun bind(onDead: () -> Unit): Boolean
    fun unbind()
}

/**
 * Keeps the app's main process from being frozen while a sidecar screen is visible (FR-002, decided 2026-12-24): bound
 * in onStart, unbound in onStop, and only while the main process is alive, so a closed app is never started by the
 * sidecar. The binding creates the service, so Android would also restart a process that dies while it is held: it is
 * let go the moment the process dies, and that process is not bound again while the system still lists it (FR-004).
 *
 * A bind is work for the app's main thread: one it cannot serve in time is an ANR, and Android kills the app for it
 * (DELTA17). So a process is bound only once the link has heard it answer since the screen started, or while Android has
 * it frozen (the bind thaws it), and never while the link says it did not answer. A binding already made stays through
 * a stall: unbinding is work for that thread too. [refresh] is called when the link's state changes. The one place of
 * the sidecar that binds a service.
 */
class KeepAlive(
    private val binding: Binding,
    /** Told the id of a bound process that died, on any thread. */
    private val onDied: (Int) -> Unit = {},
    /** Whether Android froze the main process, looked at now. */
    private val frozen: () -> Boolean = { false },
    /** The id of the app's main process; null when it is not running. */
    private val mainPid: () -> Int?,
) {
    private var started = false
    private var bound: Int? = null
    private var dead: Int? = null
    /** The process heard to answer since the screen started. */
    private var heard: Int? = null
    /** The process that did not answer, until it does. */
    private var quiet: Int? = null

    @Synchronized
    fun onStart() {
        started = true
        heard = null
        refresh()
    }

    @Synchronized
    fun onStop() {
        started = false
        letGo()
    }

    /** The link heard the app answer: a hello, or a reply. */
    @Synchronized
    fun answered() {
        heard = mainPid()
        quiet = null
        refresh()
    }

    /** The link says the app did not answer: it may be stalled. */
    @Synchronized
    fun silent() {
        heard = null
        quiet = mainPid()
    }

    @Synchronized
    fun refresh() {
        if (!started) return
        val pid = mainPid()
        if (bound != null && bound != pid) letGo()
        if (bound == null && pid != null && pid != dead && (pid == heard || (pid != quiet && frozen())) && binding.bind { died(pid) }) bound = pid
    }

    private fun died(pid: Int) {
        synchronized(this) {
            dead = pid
            if (bound == pid) letGo()
        }
        onDied(pid)
    }

    private fun letGo() {
        if (bound == null) return
        binding.unbind()
        bound = null
    }
}

/**
 * The real binding: `bindService` on the empty service with `BIND_AUTO_CREATE` (without it a frozen app is not woken and
 * the service never made). The death of its process is heard from the binder itself, on a binder thread that a busy main
 * thread does not hold up, and from the connection's callbacks.
 */
class KeepAliveBinding(private val context: Context) : Binding {
    private var connection: ServiceConnection? = null

    @Synchronized
    override fun bind(onDead: () -> Unit): Boolean {
        val made = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                try { service?.linkToDeath({ onDead() }, 0) } catch (e: RemoteException) { onDead() }
            }
            override fun onServiceDisconnected(name: ComponentName?) = onDead()
            override fun onBindingDied(name: ComponentName?) = onDead()
        }
        val intent = Intent().setComponent(ComponentName(context.packageName, SERVICE))
        val ok = runCatching { context.bindService(intent, made, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        if (ok) connection = made
        return ok
    }

    @Synchronized
    override fun unbind() {
        connection?.let { c -> runCatching { context.unbindService(c) } }
        connection = null
    }

    companion object {
        const val SERVICE = "io.yamsergey.dta.sidecar.bridge.SidecarKeepAlive"
    }
}
