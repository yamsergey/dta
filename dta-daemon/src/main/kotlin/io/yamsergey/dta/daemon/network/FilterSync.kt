package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.connection.AppConnection
import io.yamsergey.dta.daemon.connection.SidekickRpcException
import io.yamsergey.dta.daemon.discovery.ConnectionKey
import io.yamsergey.dta.protocol.rpc.ErrorCodes
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Collections
import java.util.WeakHashMap

/**
 * Feature 081 (FR-014): copies an app's saved Network filters (043) onto its device, one way, while the daemon is
 * connected to the app, so the sidecar on the phone applies them. The whole set goes at every call
 * (`network_filters_set`), also when it is empty, so a filter removed here is removed there.
 *
 * Called when a connection to an app is made ([connected]) and when its package's saved set changes ([changed],
 * to every connection of that package). An app that is not connected is skipped; one whose sidekick has no such
 * method (an older DTA) is noted once per connection in the log; any other failure is logged and the next call
 * tries again. Nothing the device holds ever comes back.
 */
class FilterSync(
    private val words: (pkg: String) -> List<String>,
    private val openKeys: () -> List<ConnectionKey>,
    private val held: suspend (ConnectionKey) -> AppConnection?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    private val withoutMethod: MutableSet<AppConnection> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    suspend fun connected(key: ConnectionKey) = push(key)

    suspend fun changed(pkg: String) = openKeys().filter { it.packageName == pkg }.forEach { push(it) }

    private suspend fun push(key: ConnectionKey) {
        val app = try {
            held(key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return
        if (app in withoutMethod) return
        try {
            app.request("network_filters_set", buildJsonObject {
                put("words", JsonArray(words(key.packageName).map(::JsonPrimitive)))
                put("syncedAtMs", clock())
            })
        } catch (e: CancellationException) {
            throw e
        } catch (e: SidekickRpcException) {
            if (e.code == ErrorCodes.METHOD_NOT_FOUND) {
                withoutMethod += app
                log("saved filters not copied to ${key.packageName} on ${key.serial}: its DTA is older and has no network_filters_set; the sidecar there shows none")
            } else log("saved filters not copied to ${key.packageName} on ${key.serial}: ${e.message}")
        } catch (e: Exception) {
            log("saved filters not copied to ${key.packageName} on ${key.serial}: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
