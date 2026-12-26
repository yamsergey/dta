package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.present.Units
import java.io.File

/**
 * What the share menu and the clipboard can be handed. Both are binder calls with about 1 MB for the whole process, and the
 * system's chooser holds the intent more than once: a 300 KB body shared as text ended the sidecar (TransactionTooLargeException).
 */
object OutgoingText {
    /** Longer text is shared as a file (UTF-16 in a parcel: 200 KB). */
    const val MAX_INLINE_CHARS = 100_000

    /** Longer text is not put on the clipboard (400 KB in a parcel). */
    const val MAX_COPY_CHARS = 200_000

    /** The whole [text] in a new file under [dir] when it is too large for the intent; null when it fits. */
    fun fileFor(dir: File, text: String, now: Long = System.currentTimeMillis()): File? {
        if (text.length <= MAX_INLINE_CHARS) return null
        dir.mkdirs()
        return File(dir, "dta-$now.txt").apply { writeText(text) }
    }

    /** Why [text] is not copied, or null when it can be. */
    fun copyRefusal(text: String, shareable: Boolean = false): String? {
        if (text.length <= MAX_COPY_CHARS) return null
        return "Too large to copy (${Units.bytes(text.toByteArray().size.toLong())})" + if (shareable) ": use Share, which sends it as a file." else "."
    }
}
