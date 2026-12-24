package io.yamsergey.dta.sidecar.bridge

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import io.yamsergey.dta.sidecar.R

/**
 * The four shortcuts on the app's launcher icon: Network, Data, Capture screen, Rules. Static XML shortcuts cannot name the
 * app's package from a library and Android dropped them (found on the device), so the bridge publishes them as dynamic
 * shortcuts when the app starts. A launcher shows them on a long press.
 */
object SidecarShortcuts {
    class Spec(val id: String, val screen: String, val label: Int, val icon: Int)

    val all = listOf(
        Spec("network", "network", R.string.dta_sidecar_shortcut_network, R.drawable.dta_sidecar_ic_network),
        Spec("data", "data", R.string.dta_sidecar_shortcut_data, R.drawable.dta_sidecar_ic_data),
        Spec("capture", "capture", R.string.dta_sidecar_shortcut_capture, R.drawable.dta_sidecar_ic_layout),
        Spec("rules", "rules", R.string.dta_sidecar_shortcut_rules, R.drawable.dta_sidecar_ic_network),
    )

    const val ACTION = "io.yamsergey.dta.sidecar.OPEN"

    /** What a tap on the shortcut starts: the launcher alias answers this action in the app's own package. */
    class Target(val action: String, val packageName: String, val screen: String)

    fun target(packageName: String, spec: Spec) = Target(ACTION, packageName, spec.screen)

    fun intent(packageName: String, spec: Spec): Intent {
        val t = target(packageName, spec)
        val intent = Intent(t.action)
        intent.setPackage(t.packageName)
        intent.putExtra("screen", t.screen)
        return intent
    }

    /** Publishes them; a failure (rate limit, no launcher) is ignored: the shortcuts are a convenience. Android 9 and later only, as the sidecar itself. */
    fun publish(context: Context) {
        if (Build.VERSION.SDK_INT < 28) return
        runCatching {
            val manager = context.getSystemService(ShortcutManager::class.java) ?: return
            val infos = all.map { spec ->
                ShortcutInfo.Builder(context, spec.id)
                    .setShortLabel(context.getString(spec.label))
                    .setIcon(Icon.createWithResource(context, spec.icon))
                    .setIntent(intent(context.packageName, spec))
                    .build()
            }
            manager.dynamicShortcuts = infos
        }
    }
}
