package io.yamsergey.dta.studio.inject

import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.layout.selected

/** Settings › Tools › DTA: the injection switches (009 FR-021, 010 FR-015) and the optional features (056). */
class InjectionConfigurable : BoundConfigurable("DTA") {
    override fun createPanel(): DialogPanel = panel {
        lateinit var inject: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
        row {
            inject = checkBox("Add DTA to debug builds run from Android Studio")
                .bindSelected(InjectionSettings.get()::enabled)
                .comment("No project files change. Release builds never get DTA; a build where DTA cannot be added runs without it, and the DTA tool window says why.")
        }
        // Feature 081 (FR-015): an opt-in under the injection switch, disabled while that is off.
        indent {
            row {
                checkBox("Also add the on-device screen (sidecar)")
                    .bindSelected(InjectionSettings.get()::sidecar)
                    .enabledIf(inject.component.selected)
                    .comment("The app gets a second icon, \"DTA\": Network, Data, ViewModels and Layout on the phone, without a computer. Debug builds only, like the rest. A project that declares dta-sidecar itself is left as it is.")
            }
        }
        row {
            checkBox("Add Compose tooling data where a Compose app lacks it")
                .bindSelected(InjectionSettings.get()::tooling)
                .comment("Layout then shows composable names and source lines. Added in the app's own Compose version, to debug builds only.")
        }
        group("Features") {
            row {
                // Two lines: in one it is wider than the Settings dialog as it opens, which cut it.
                checkBox("<html>Timeline: record what happens in the app<br>(taps, screens, network, ViewModel changes)</html>")
                    .bindSelected(InjectionSettings.get()::timeline)
                    .comment(io.yamsergey.dta.studio.timeline.TimelineOffText.SETTINGS_COMMENT)
            }
        }
        // Feature 060: costly, so off unless needed.
        group("Browsers") {
            row {
                checkBox("WebView pages: record their network traffic (requests, bodies, sockets)")
                    .bindSelected(InjectionSettings.get()::webview)
                    .comment("The app makes its WebViews debuggable from its start, and DTA reads them over DevTools. Shown in Network next to the app's traffic, as webview. A page opened before DTA attached is marked partial.")
            }
            row {
                checkBox("Custom Tabs the app opens: record their network traffic")
                    .bindSelected(InjectionSettings.get()::customTabs)
                    .comment("DTA attaches to the browser (Chrome-based) and keeps only the tabs this app opened; any other tab is let go at once and never recorded. Shown in Network as custom-tab.")
            }
        }
    }
}
