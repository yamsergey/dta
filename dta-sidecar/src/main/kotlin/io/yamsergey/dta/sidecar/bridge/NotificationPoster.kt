package io.yamsergey.dta.sidecar.bridge

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import io.yamsergey.dta.sidecar.R

/**
 * The notification on the phone (feature 081): channel `dta`, low importance, no sound; shown only while the system lets the app
 * notify (the sidecar never asks for the permission). Content intents start the sidecar's activity (another process) by name;
 * "Capture screen" is a broadcast the app's own process answers. Never ongoing, never a foreground service.
 */
class NotificationPoster(private val app: Application) {
    private val manager = app.getSystemService(NotificationManager::class.java)

    val systemEnabled: Boolean get() = manager?.areNotificationsEnabled() == true

    fun post(content: Notifier.Content) {
        val m = manager ?: return
        if (Build.VERSION.SDK_INT >= 26) m.createNotificationChannel(NotificationChannel(CHANNEL, "DTA", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(app, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(app).setPriority(Notification.PRIORITY_LOW)
        builder.setSmallIcon(R.drawable.dta_sidecar_ic_network)
            .setContentTitle(content.title)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        content.text?.let { builder.setContentText(it) }
        val open = if (content.captureId != null) screen("layout", content.captureId, 4) else screen("network", null, 1)
        builder.setContentIntent(open)
        content.actions.forEach { a ->
            when (a) {
                Notifier.Action.OPEN -> builder.addAction(action("Open", open))
                Notifier.Action.CAPTURE_SCREEN -> builder.addAction(action("Capture screen", PendingIntent.getBroadcast(app, 2, Intent(app, SidecarBridgeReceiver::class.java).setAction(ACTION_CAPTURE), FLAGS)))
                Notifier.Action.RULES -> builder.addAction(action("Rules", screen("rules", null, 3)))
            }
        }
        m.notify(ID, builder.build())
    }

    fun cancel() { manager?.cancel(ID) }

    private fun action(label: String, intent: PendingIntent) = Notification.Action.Builder(Icon.createWithResource(app, R.drawable.dta_sidecar_ic_network), label, intent).build()

    private fun screen(screen: String, captureId: String?, code: Int): PendingIntent {
        val intent = Intent().setClassName(app.packageName, "io.yamsergey.dta.sidecar.ui.MainActivity")
            .putExtra("screen", screen)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        captureId?.let { intent.putExtra("captureId", it) }
        return PendingIntent.getActivity(app, code, intent, FLAGS)
    }

    companion object {
        const val CHANNEL = "dta"
        const val ID = 0x0D7A
        const val ACTION_CAPTURE = "io.yamsergey.dta.sidecar.CAPTURE"
        private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    }
}
