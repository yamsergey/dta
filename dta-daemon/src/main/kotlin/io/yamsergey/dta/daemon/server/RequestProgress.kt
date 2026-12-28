package io.yamsergey.dta.daemon.server

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * A long request says it is getting on (D-418): each [made] is a piece done. In the coroutine context of the request, so
 * the work needs no parameter for it; the client waits on as long as pieces arrive and gives up on one that stops.
 */
class RequestProgress(val made: () -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RequestProgress>
}
