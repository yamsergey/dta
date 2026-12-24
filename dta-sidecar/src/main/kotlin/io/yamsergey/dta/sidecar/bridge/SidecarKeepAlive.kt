package io.yamsergey.dta.sidecar.bridge

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder

/**
 * An empty service in the app's main process (feature 081, FR-002). It does nothing: no work, no notification, never
 * started, never in the foreground. A visible sidecar screen binds to it so Android does not freeze the app while the
 * person looks at it, and unbinds when the screen stops, so the app is frozen and closed as without the sidecar.
 */
class SidecarKeepAlive : Service() {
    private val binder = Binder()

    override fun onBind(intent: Intent?): IBinder = binder
}
