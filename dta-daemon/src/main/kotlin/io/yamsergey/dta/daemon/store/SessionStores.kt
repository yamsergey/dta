package io.yamsergey.dta.daemon.store

import java.io.File

/** Feature 076: the session store of one DTA run, `<home>/session/`. */
object SessionStores {
    const val FOLDER = "session"

    /**
     * Removes what an earlier run left in `<home>/session/` (and finishes removals it began). Its
     * files cannot be read without that run's key; they are removed so they do not stay on disk.
     */
    fun removeLeftover(home: File, remover: DirRemover = DirRemover()) {
        remover.resume(home)
        remover.removeLater(File(home, FOLDER))
    }

    /** Opens a new session store under [home] with [key], after removing any leftover. */
    fun open(home: File, key: SessionKey, remover: DirRemover = DirRemover()): HostStore {
        removeLeftover(home, remover)
        return HostStore(SessionMedium(File(home, FOLDER), key), remover, home = home)
    }
}
