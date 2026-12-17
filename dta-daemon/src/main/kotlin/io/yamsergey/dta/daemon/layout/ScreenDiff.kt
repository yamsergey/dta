package io.yamsergey.dta.daemon.layout

import io.yamsergey.dta.protocol.layout.Rect
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

/**
 * Feature 014 (research R3): compares the images taken before and after the tree, inside the
 * app's windows only — the status bar clock and other apps do not make the tree stale.
 */
object ScreenDiff {
    sealed interface Result {
        data object Same : Result
        /** Pixels changed inside the app's windows; [box] bounds them, in image pixels. */
        data class Changed(val box: Rect) : Result
        data class Resized(val widthA: Int, val heightA: Int, val widthB: Int, val heightB: Int) : Result
    }

    /**
     * [ignore]: regions whose pixels never count, per pixel (the system bars on screen: an edge-to-edge window's status bar shows a clock that
     * ticks). A change that straddles an edge reports only its part outside. An app that draws edge to edge and changes only behind a bar is
     * no longer seen here; its own signal (layout, windows, Compose) reports it, on the device's clock (spec 057 FR-004b).
     */
    fun compare(a: ByteArray, b: ByteArray, appWindows: List<Rect>, ignore: List<Rect> = emptyList()): Result {
        val imageA = ImageIO.read(ByteArrayInputStream(a)) ?: error("image A is not a PNG")
        val imageB = ImageIO.read(ByteArrayInputStream(b)) ?: error("image B is not a PNG")
        if (imageA.width != imageB.width || imageA.height != imageB.height) {
            return Result.Resized(imageA.width, imageA.height, imageB.width, imageB.height)
        }
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = Int.MIN_VALUE
        var bottom = Int.MIN_VALUE
        for (window in appWindows) {
            val l = window.left.coerceIn(0, imageA.width)
            val t = window.top.coerceIn(0, imageA.height)
            val r = window.right.coerceIn(0, imageA.width)
            val btm = window.bottom.coerceIn(0, imageA.height)
            if (l >= r || t >= btm) continue
            val rowA = IntArray(r - l)
            val rowB = IntArray(r - l)
            for (y in t until btm) {
                imageA.getRGB(l, y, r - l, 1, rowA, 0, r - l)
                imageB.getRGB(l, y, r - l, 1, rowB, 0, r - l)
                val bars = ignore.filter { y >= it.top && y < it.bottom }
                for (i in rowA.indices) {
                    if (rowA[i] != rowB[i]) {
                        val x = l + i
                        if (bars.any { x >= it.left && x < it.right }) continue
                        if (x < left) left = x
                        if (x + 1 > right) right = x + 1
                        if (y < top) top = y
                        if (y + 1 > bottom) bottom = y + 1
                    }
                }
            }
        }
        return if (right == Int.MIN_VALUE) Result.Same else Result.Changed(Rect(left, top, right, bottom))
    }

    private val SIGNATURE = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0d, 0x0a, 0x1a, 0x0a)

    /**
     * The PNG in what `screencap -p` printed. Some devices print a line before the image on the same
     * output (several displays: "[Warning] Multiple displays were found…"); that text is cut off.
     * Throws with what was printed when there is no image at all.
     */
    fun png(bytes: ByteArray): ByteArray {
        val at = (0..bytes.size - SIGNATURE.size).firstOrNull { i -> SIGNATURE.indices.all { bytes[i + it] == SIGNATURE[it] } }
        if (at == 0) return bytes
        if (at != null) return bytes.copyOfRange(at, bytes.size)
        val text = String(bytes, 0, minOf(bytes.size, 200), Charsets.UTF_8).replace(Regex("[^\\p{Print}]+"), " ").trim()
        error("screencap returned no PNG image (${bytes.size} bytes)" + if (text.isNotEmpty()) ": $text" else "")
    }

    /** Width and height from the PNG header, or null when [png] is not a PNG. */
    fun size(png: ByteArray): Pair<Int, Int>? {
        val signature = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
        if (png.size < 24 || !png.copyOfRange(0, 4).contentEquals(signature)) return null
        fun int(at: Int) = (png[at].toInt() and 0xff shl 24) or (png[at + 1].toInt() and 0xff shl 16) or
            (png[at + 2].toInt() and 0xff shl 8) or (png[at + 3].toInt() and 0xff)
        return int(16) to int(20)
    }
}
