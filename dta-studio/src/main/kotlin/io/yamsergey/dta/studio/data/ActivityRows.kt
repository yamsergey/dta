package io.yamsergey.dta.studio.data

import io.yamsergey.dta.protocol.data.FragmentInfo
import io.yamsergey.dta.protocol.data.RuntimeActivities

/** Feature 075: the Runtime › Activities section as table rows (activities, their fragments below them), instead of a text dump. */
object ActivityRows {
    val columns = listOf("Name", "State", "Task", "Details")

    data class Row(val name: String, val state: String, val task: String, val details: String, val depth: Int)

    fun of(a: RuntimeActivities): List<Row> = a.activities.flatMap { x ->
        val details = listOfNotNull("focused".takeIf { x.focused }, x.intent?.takeIf { it.isNotBlank() }).joinToString(" · ")
        listOf(Row(x.className.substringAfterLast('.'), x.state, x.task.toString(), details, 0)) + x.fragments.flatMap { fragment(it, 1) }
    }

    private fun fragment(f: FragmentInfo, depth: Int): List<Row> {
        val details = listOfNotNull(f.tag?.let { "#$it" }, "visible".takeIf { f.visible }).joinToString(" · ")
        return listOf(Row(f.className.substringAfterLast('.'), f.state, "", details, depth)) + f.children.flatMap { fragment(it, depth + 1) }
    }
}
