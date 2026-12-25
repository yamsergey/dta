package io.yamsergey.dta.sidecar.bridge

import android.content.Context
import io.yamsergey.dta.protocol.layout.DetailLevel
import io.yamsergey.dta.protocol.layout.LayoutTreeParams
import io.yamsergey.dta.protocol.rpc.RpcClient
import io.yamsergey.dta.sidecar.link.LocalSocketOpener
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * One capture of the app's screen from inside the app (feature 081): the sidekick's own `layout_tree` with the picture, asked over
 * its local socket like any client (one way to capture). Runs off the main thread: the sidekick reads the views on the main
 * thread and answers. The tree is stored as the sidekick wrote it; the picture is the PNG that follows.
 */
class LayoutCapturer(private val context: Context) {
    fun capture(): Captured {
        val opener = LocalSocketOpener(context.packageName)
        val deadline = System.currentTimeMillis() + CONNECT_MS
        var failure: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            var socket: io.yamsergey.dta.sidecar.link.LinkSocket? = null
            try {
                socket = opener.open()
                val client = RpcClient.start(socket.input, socket.output, "dta-sidecar-bridge", io.yamsergey.dta.sidekick.BuildConfig.BUILD, helloTimeoutMs = 3_000)
                try {
                    val reply = client.call("layout_tree", LayoutTreeParams(detail = DetailLevel.LAYOUT, screenshot = true).toJson(), CALL_MS)
                    val tree = reply.result as? JsonObject ?: return Captured(null, null, null, "The app answered the capture with something that is not a layout.")
                    val activity = (tree["screen"]?.jsonObject?.get("activity") as? JsonPrimitive)?.content
                    return Captured(tree.toString(), reply.binaries.firstOrNull(), activity, null)
                } finally {
                    runCatching { client.close() }
                }
            } catch (e: Throwable) {
                failure = e
                runCatching { socket?.close?.invoke() }
                try { Thread.sleep(300) } catch (_: InterruptedException) { break }
            }
        }
        return Captured(null, null, null, "The app's screen could not be read: ${failure?.message ?: failure?.javaClass?.simpleName ?: "no answer"}")
    }

    private companion object {
        const val CONNECT_MS = 6_000L
        const val CALL_MS = 15_000L
    }
}
