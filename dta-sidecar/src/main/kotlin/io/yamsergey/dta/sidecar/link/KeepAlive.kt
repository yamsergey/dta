package io.yamsergey.dta.sidecar.link

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder

/** What binds and unbinds the app's keep-alive service; fake in tests. */
interface Binding {
    fun bind(): Boolean
    fun unbind()
}

/**
 * Keeps the app's main process from being frozen while a sidecar screen is visible (FR-002, decided 2026-12-24): bound
 * in onStart, unbound in onStop, and only while the main process is alive, so a closed app is never started by the
 * sidecar. [refresh] is called when the link's state changes: an app that starts later is bound at its next hello, one
 * that died is let go. The one place of the sidecar that binds a service.
 */
class KeepAlive(
    private val packageName: String,
    private val processes: ProcessList,
    private val binding: Binding,
) {
    private var started = false
    private var bound = false

    @Synchronized
    fun onStart() {
        started = true
        refresh()
    }

    @Synchronized
    fun onStop() {
        started = false
        if (bound) { binding.unbind(); bound = false }
    }

    @Synchronized
    fun refresh() {
        if (!started) return
        val alive = packageName in processes.running()
        if (alive && !bound) bound = binding.bind()
        else if (!alive && bound) { binding.unbind(); bound = false }
    }
}

/** The real binding: `bindService` on the empty service with `BIND_AUTO_CREATE`. */
class KeepAliveBinding(private val context: Context) : Binding {
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {}
        override fun onServiceDisconnected(name: ComponentName?) {}
    }

    override fun bind(): Boolean {
        val intent = Intent().setComponent(ComponentName(context.packageName, SERVICE))
        return runCatching { context.bindService(intent, connection, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
    }

    override fun unbind() {
        runCatching { context.unbindService(connection) }
    }

    companion object {
        const val SERVICE = "io.yamsergey.dta.sidecar.bridge.SidecarKeepAlive"
    }
}
