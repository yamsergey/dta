package io.yamsergey.dta.sidecar.bridge

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.sidecar.R

/**
 * The four shortcuts on the app's launcher icon: Network, Data, Capture screen, Rules. Static XML shortcuts cannot name the
 * app's package from a library and Android dropped them (found on the device), so the bridge publishes them as dynamic
 * shortcuts when the app starts and again when the number of rules on changes ("DTA · Rules (2 on)"). A launcher shows them
 * on a long press. They name the sidecar's activity itself, so an app that hides the launcher icon keeps them (FR-070).
 */
object SidecarShortcuts {
    class Spec(val id: String, val screen: String, val label: Int, val icon: Int)

    val all = listOf(
        Spec("network", "network", R.string.dta_sidecar_shortcut_network, R.drawable.dta_sidecar_ic_network),
        Spec("data", "data", R.string.dta_sidecar_shortcut_data, R.drawable.dta_sidecar_ic_data),
        Spec("capture", "capture", R.string.dta_sidecar_shortcut_capture, R.drawable.dta_sidecar_ic_layout),
        Spec("rules", "rules", R.string.dta_sidecar_shortcut_rules, R.drawable.dta_sidecar_ic_schedule),
    )

    const val ACTION = "io.yamsergey.dta.sidecar.OPEN"

    private const val ACTIVITY = "io.yamsergey.dta.sidecar.ui.MainActivity"

    /** What a tap on the shortcut starts: the sidecar's activity in the app's own package. */
    class Target(val action: String, val packageName: String, val className: String, val screen: String)

    fun target(packageName: String, spec: Spec) = Target(ACTION, packageName, ACTIVITY, spec.screen)

    /** The rules that are on: what "Rules" says beside its name. */
    fun rulesOn(scripts: List<ScriptInfo>): Int = scripts.count { it.origin == ScriptOrigin.RULE && it.enabled }

    /** The shortcut's words; [string] answers a string resource, with the number for the one that takes it. */
    fun label(spec: Spec, rulesOn: Int, string: (Int, Int?) -> String): String =
        if (spec.id == "rules" && rulesOn > 0) string(R.string.dta_sidecar_shortcut_rules_on, rulesOn) else string(spec.label, null)

    fun intent(packageName: String, spec: Spec): Intent {
        val t = target(packageName, spec)
        val intent = Intent(t.action)
        intent.setClassName(t.packageName, t.className)
        intent.putExtra("screen", t.screen)
        return intent
    }

    /** Publishes them; a failure (rate limit, no launcher) is ignored: the shortcuts are a convenience. Android 9 and later only, as the sidecar itself. */
    fun publish(context: Context, rulesOn: Int) {
        if (Build.VERSION.SDK_INT < 28) return
        runCatching {
            val manager = context.getSystemService(ShortcutManager::class.java) ?: return
            val infos = all.map { spec ->
                val label = label(spec, rulesOn) { id, n -> if (n == null) context.getString(id) else context.getString(id, n) }
                ShortcutInfo.Builder(context, spec.id)
                    .setShortLabel(label)
                    .setLongLabel(label)
                    .setIcon(Icon.createWithResource(context, spec.icon))
                    .setIntent(intent(context.packageName, spec))
                    .build()
            }
            manager.dynamicShortcuts = infos
        }
    }
}
