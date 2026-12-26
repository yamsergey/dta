package io.yamsergey.dta.sidecar.ui

/** What is said above a section besides the link's state (feature 081, edge cases). */
object Notices {
    /**
     * The app's processes besides the main one and the sidecar's own, by the name the manifest gives them (":sync").
     * DTA starts in the main process only, so nothing is recorded in these.
     */
    fun otherProcesses(packageName: String, running: Set<String>): List<String> =
        running.filter { it != packageName && it != "$packageName:dta" }.map { it.removePrefix(packageName) }.sorted()

    /** The sections that answer from the main process; Data reads the app's files, which all processes share. */
    fun fromMainProcess(section: Section): Boolean = section != Section.DATA
}
