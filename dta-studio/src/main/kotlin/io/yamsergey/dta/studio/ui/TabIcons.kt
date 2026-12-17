package io.yamsergey.dta.studio.ui

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

/**
 * Feature 075: the icons the round 1 boards draw for the Data and Runtime tabs (16x16, 1.2 px stroke), as
 * `icons/tab/<name>.svg` with a `_dark` twin; the platform picks the one that fits the theme.
 */
object TabIcons {
    val names = listOf(
        "refresh", "run", "plus", "minus", "export", "copy", "db", "table", "prefs", "store", "folder", "file",
        "activities", "navigation", "viewmodels", "functions", "memory", "threads", "graph",
    )

    private fun icon(name: String): Icon = IconLoader.getIcon("/icons/tab/$name.svg", TabIcons::class.java.classLoader)

    val refresh by lazy { icon("refresh") }
    val run by lazy { icon("run") }
    val plus by lazy { icon("plus") }
    val minus by lazy { icon("minus") }
    val export by lazy { icon("export") }
    val copy by lazy { icon("copy") }
    val db by lazy { icon("db") }
    val table by lazy { icon("table") }
    val prefs by lazy { icon("prefs") }
    val store by lazy { icon("store") }
    val folder by lazy { icon("folder") }
    val file by lazy { icon("file") }
    val activities by lazy { icon("activities") }
    val navigation by lazy { icon("navigation") }
    val viewmodels by lazy { icon("viewmodels") }
    val functions by lazy { icon("functions") }
    val memory by lazy { icon("memory") }
    val threads by lazy { icon("threads") }
    val graph by lazy { icon("graph") }
}
